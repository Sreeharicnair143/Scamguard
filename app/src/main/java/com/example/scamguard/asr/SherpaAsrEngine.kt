package com.example.scamguard.asr

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * Multi-language offline Sherpa-ONNX 2.0.4 ASR engine tuned for 6 GB RAM ARM64 phones
 * (specifically Snapdragon 695 SM6375 with 2 big cores -> `numThreads = 2`).
 *
 * Primary path:
 * - **TEN VAD** (`ten-vad.onnx`, 315 KB, 256-sample / 16 ms frames) gates speech cleanly.
 * - **OfflineRecognizer** with **OfflineNemoEncDecCtcModelConfig** (`greedy_search`) runs:
 *   - English: NeMo FastConformer CTC (`en/model.int8.onnx`, ~175 MB)
 *   - Malayalam: AI4Bharat IndicConformer CTC (`ml/model.int8.onnx`, ~197 MB)
 *   - Hindi: AI4Bharat IndicConformer CTC (`hi/model.int8.onnx`, ~197 MB)
 *
 * Fallback path (only if external disk models are missing):
 * - Bundled streaming English Zipformer 20M (`assets/asr-en-20m/`).
 *
 * Holds ONLY `applicationContext` (zero Activity/View references — LeakCanary safe).
 */
class SherpaAsrEngine(
    context: Context,
    private val sampleRate: Int = 16000
) {
    companion object {
        private const val TAG = "SherpaAsrEngine"
        private const val FALLBACK_MODEL_DIR = "asr-en-20m"
        private const val MAX_ROLLING_WORDS = 45
        private const val TEN_VAD_WINDOW = 256 // 16 ms @ 16 kHz
        private const val MAX_SPEECH_BUFFER_SAMPLES = 16000 * 5 // 5.0 s hard cap
        private const val PARTIAL_DECODE_STEP_SAMPLES = 16000 * 2 // decode live preview every ~2.0 s
        private const val MIN_DECODE_SAMPLES = 4800 // 0.30 s minimum to avoid junk blips
        private const val FALLBACK_PARTIAL_THROTTLE_MS = 200L
        private const val NUM_THREADS = 2 // Matches SM6375's 2x Cortex-A78 performance cores
        private val WHITESPACE_REGEX = Regex("\\s+")
    }

    private val appContext = context.applicationContext

    private var offlineRecognizer: OfflineRecognizer? = null
    private var vad: Vad? = null

    private var onlineRecognizer: OnlineRecognizer? = null
    private var onlineStream: OnlineStream? = null

    private var activeLanguage: AsrLanguage = AsrLanguage.ENGLISH
    private var usingOfflineCtc: Boolean = false
    private var activeEngineLabel: String = "Idle"

    private val vadRemainder = FloatArray(TEN_VAD_WINDOW)
    private var vadRemainderLen: Int = 0
    private val pendingSpeech = ArrayList<Float>(MAX_SPEECH_BUFFER_SAMPLES)
    private var lastPartialSampleCount: Int = 0

    private val rollingWords = ArrayDeque<String>(MAX_ROLLING_WORDS)
    private val fullTranscriptBuilder = StringBuilder()
    private var latestFinalizedUtterance: String = ""
    private var lastPartialEmitMs: Long = 0L
    private var lastEmittedPartial: String = ""

    fun getActiveEngineLabel(): String = activeEngineLabel

    fun getActiveLanguage(): AsrLanguage = activeLanguage

    @Synchronized
    fun initialize(overrideLanguage: AsrLanguage? = null) {
        if (offlineRecognizer != null || (onlineRecognizer != null && onlineStream != null)) return

        resetBuffers()
        val chosenLang = overrideLanguage ?: AsrLanguage.getSelected(appContext)
        activeLanguage = chosenLang

        val ctcFiles = AsrLanguage.resolveLanguageFiles(appContext, chosenLang)
        if (ctcFiles != null) {
            val (modelFile, tokensFile) = ctcFiles
            initOfflineCtcWithTenVad(chosenLang, modelFile.absolutePath, tokensFile.absolutePath)
            return
        }

        // If user picked ML/HI but files aren't pushed yet, check EN external model before Zipformer fallback.
        if (chosenLang != AsrLanguage.ENGLISH) {
            AsrLanguage.resolveLanguageFiles(appContext, AsrLanguage.ENGLISH)?.let { (modelFile, tokensFile) ->
                Log.w(TAG, "${chosenLang.displayName} model missing; falling back to external EN FastConformer")
                activeLanguage = AsrLanguage.ENGLISH
                initOfflineCtcWithTenVad(AsrLanguage.ENGLISH, modelFile.absolutePath, tokensFile.absolutePath)
                return
            }
        }

        Log.w(TAG, "External CTC models not found; falling back to bundled Zipformer 20M (EN)")
        initFallbackOnlineZipformer()
    }

    private fun initOfflineCtcWithTenVad(
        language: AsrLanguage,
        modelPath: String,
        tokensPath: String
    ) {
        val startMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "Loading ${language.engineLabel}: model=$modelPath tokens=$tokensPath threads=$NUM_THREADS")

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
            modelConfig = OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(model = modelPath),
                tokens = tokensPath,
                numThreads = NUM_THREADS,
                debug = false,
                provider = "cpu"
            ),
            decodingMethod = "greedy_search"
        )

        val rec = OfflineRecognizer(assetManager = null, config = config)
        offlineRecognizer = rec
        usingOfflineCtc = true

        val vadFile = AsrLanguage.resolveTenVadFile(appContext)
        if (vadFile != null) {
            val vadCfg = VadModelConfig(
                tenVadModelConfig = TenVadModelConfig(
                    model = vadFile.absolutePath,
                    threshold = 0.5f,
                    minSilenceDuration = 0.35f,
                    minSpeechDuration = 0.20f,
                    windowSize = TEN_VAD_WINDOW,
                    maxSpeechDuration = 5.0f
                ),
                sampleRate = sampleRate,
                numThreads = 1,
                provider = "cpu",
                debug = false
            )
            vad = Vad(assetManager = null, config = vadCfg)
            activeEngineLabel = "${language.engineLabel} + TEN VAD"
            Log.i(TAG, "TEN VAD loaded from ${vadFile.absolutePath}")
        } else {
            vad = null
            activeEngineLabel = language.engineLabel
            Log.w(TAG, "ten-vad.onnx not found; using fixed 2.5s window fallback")
        }

        Log.i(TAG, "${activeEngineLabel} initialized in ${SystemClock.elapsedRealtime() - startMs} ms")
    }

    private fun initFallbackOnlineZipformer() {
        val startMs = SystemClock.elapsedRealtime()
        val featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80)
        val transducerConfig = OnlineTransducerModelConfig(
            encoder = "$FALLBACK_MODEL_DIR/encoder-epoch-99-avg-1.int8.onnx",
            decoder = "$FALLBACK_MODEL_DIR/decoder-epoch-99-avg-1.int8.onnx",
            joiner = "$FALLBACK_MODEL_DIR/joiner-epoch-99-avg-1.int8.onnx"
        )
        val modelConfig = OnlineModelConfig(
            transducer = transducerConfig,
            tokens = "$FALLBACK_MODEL_DIR/tokens.txt",
            numThreads = NUM_THREADS,
            debug = false,
            provider = "cpu"
        )
        val endpointConfig = EndpointConfig(
            rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.4f, minUtteranceLength = 0.0f),
            rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.2f, minUtteranceLength = 0.0f),
            rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0.0f, minUtteranceLength = 15.0f)
        )
        val config = OnlineRecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            endpointConfig = endpointConfig,
            enableEndpoint = true,
            decodingMethod = "modified_beam_search",
            maxActivePaths = 8
        )

        val rec = OnlineRecognizer(assetManager = appContext.assets, config = config)
        onlineRecognizer = rec
        onlineStream = rec.createStream("")
        usingOfflineCtc = false
        activeEngineLabel = "Zipformer 20M Fallback (EN)"
        Log.i(TAG, "$activeEngineLabel initialized in ${SystemClock.elapsedRealtime() - startMs} ms")
    }

    @Synchronized
    fun feedAudio(callId: String, samples: FloatArray): TranscriptChunk? {
        if (samples.isEmpty()) return null
        return if (usingOfflineCtc) {
            feedOfflineCtc(callId, samples)
        } else {
            feedOnlineFallback(callId, samples)
        }
    }

    private fun feedOfflineCtc(callId: String, samples: FloatArray): TranscriptChunk? {
        val rec = offlineRecognizer ?: return null
        val vadInst = vad

        if (vadInst == null) {
            // Simple fixed-window fallback if ten-vad.onnx is missing
            appendToPendingSpeech(samples)
            if (pendingSpeech.size >= 40000) { // 2.5s
                val text = decodeFloatArray(rec, pendingSpeech.toFloatArray())
                pendingSpeech.clear()
                lastPartialSampleCount = 0
                if (text.isNotEmpty()) {
                    return commitFinalChunk(callId, text)
                }
            }
            return null
        }

        // Feed exact 256-sample frames (16 ms) to TEN VAD
        var offset = 0
        if (vadRemainderLen > 0) {
            val need = TEN_VAD_WINDOW - vadRemainderLen
            val take = minOf(need, samples.size)
            System.arraycopy(samples, 0, vadRemainder, vadRemainderLen, take)
            vadRemainderLen += take
            offset += take
            if (vadRemainderLen == TEN_VAD_WINDOW) {
                vadInst.acceptWaveform(vadRemainder)
                vadRemainderLen = 0
                if (vadInst.isSpeechDetected()) {
                    appendToPendingSpeech(vadRemainder)
                }
            }
        }

        val frame = FloatArray(TEN_VAD_WINDOW)
        while (offset + TEN_VAD_WINDOW <= samples.size) {
            System.arraycopy(samples, offset, frame, 0, TEN_VAD_WINDOW)
            vadInst.acceptWaveform(frame)
            if (vadInst.isSpeechDetected()) {
                appendToPendingSpeech(frame)
            }
            offset += TEN_VAD_WINDOW
        }

        if (offset < samples.size) {
            val rem = samples.size - offset
            System.arraycopy(samples, offset, vadRemainder, 0, rem)
            vadRemainderLen = rem
        }

        // 1. Drain completed TEN VAD speech segments for accurate final utterances
        var lastChunk: TranscriptChunk? = null
        while (!vadInst.empty()) {
            val segment = vadInst.front()
            vadInst.pop()
            pendingSpeech.clear()
            lastPartialSampleCount = 0

            val segSamples = segment.samples
            if (segSamples.size >= MIN_DECODE_SAMPLES) {
                val text = decodeFloatArray(rec, segSamples)
                if (text.isNotEmpty()) {
                    lastChunk = commitFinalChunk(callId, text)
                }
            }
        }
        if (lastChunk != null) return lastChunk

        // 2. While someone keeps speaking (>2.0s without a pause), emit a live partial preview
        if (pendingSpeech.size >= PARTIAL_DECODE_STEP_SAMPLES &&
            (pendingSpeech.size - lastPartialSampleCount) >= PARTIAL_DECODE_STEP_SAMPLES
        ) {
            lastPartialSampleCount = pendingSpeech.size
            val preview = decodeFloatArray(rec, pendingSpeech.toFloatArray())
            if (preview.isNotEmpty() && preview != lastEmittedPartial) {
                lastEmittedPartial = preview
                Log.d(TAG, "Partial [${activeLanguage.code}][$callId]: \"$preview\"")
                val baseWindow = buildRollingWindow()
                val combined = if (baseWindow.isEmpty()) preview else "$baseWindow $preview"
                return TranscriptChunk(
                    callId = callId,
                    partialText = combined,
                    latestUtterance = latestFinalizedUtterance,
                    rollingWindow = combined,
                    isEndpoint = false
                )
            }
        }

        return null
    }

    private fun decodeFloatArray(rec: OfflineRecognizer, samples: FloatArray): String {
        val st = rec.createStream()
        return try {
            st.acceptWaveform(samples, sampleRate)
            rec.decode(st)
            rec.getResult(st).text.trim()
        } catch (t: Throwable) {
            Log.w(TAG, "Offline CTC decode error: ${t.javaClass.simpleName}: ${t.message}")
            ""
        } finally {
            try {
                st.release()
            } catch (_: Throwable) {}
        }
    }

    private fun appendToPendingSpeech(samples: FloatArray) {
        if (pendingSpeech.size + samples.size > MAX_SPEECH_BUFFER_SAMPLES) {
            val overflow = (pendingSpeech.size + samples.size) - MAX_SPEECH_BUFFER_SAMPLES
            if (overflow < pendingSpeech.size) {
                pendingSpeech.subList(0, overflow).clear()
                lastPartialSampleCount = (lastPartialSampleCount - overflow).coerceAtLeast(0)
            } else {
                pendingSpeech.clear()
                lastPartialSampleCount = 0
            }
        }
        for (s in samples) {
            pendingSpeech.add(s)
        }
    }

    private fun commitFinalChunk(callId: String, text: String): TranscriptChunk {
        Log.d(TAG, "Endpoint [${activeLanguage.code}][$callId]: \"$text\"")
        lastEmittedPartial = ""
        lastPartialEmitMs = 0L
        appendFinalizedText(text)
        latestFinalizedUtterance = text
        val window = buildRollingWindow()
        return TranscriptChunk(
            callId = callId,
            partialText = window,
            latestUtterance = text,
            rollingWindow = window,
            isEndpoint = true
        )
    }

    private fun feedOnlineFallback(callId: String, samples: FloatArray): TranscriptChunk? {
        val rec = onlineRecognizer ?: return null
        val st = onlineStream ?: return null

        st.acceptWaveform(samples, sampleRate)
        while (rec.isReady(st)) {
            rec.decode(st)
        }

        val currentText = rec.getResult(st).text.trim()
        val isEndpoint = rec.isEndpoint(st)

        if (isEndpoint) {
            rec.reset(st)
            lastEmittedPartial = ""
            lastPartialEmitMs = 0L
            return if (currentText.isNotEmpty()) commitFinalChunk(callId, currentText) else null
        }

        if (currentText.isEmpty()) return null
        val nowMs = SystemClock.elapsedRealtime()
        if (currentText != lastEmittedPartial && (nowMs - lastPartialEmitMs) >= FALLBACK_PARTIAL_THROTTLE_MS) {
            lastPartialEmitMs = nowMs
            lastEmittedPartial = currentText
            val baseWindow = buildRollingWindow()
            val combinedPartial = if (baseWindow.isEmpty()) currentText else "$baseWindow $currentText"
            return TranscriptChunk(
                callId = callId,
                partialText = combinedPartial,
                latestUtterance = latestFinalizedUtterance,
                rollingWindow = combinedPartial,
                isEndpoint = false
            )
        }
        return null
    }

    @Synchronized
    fun flushAndGetFullTranscript(): String {
        if (usingOfflineCtc) {
            val rec = offlineRecognizer
            val vadInst = vad
            if (rec != null) {
                if (vadInst != null) {
                    try {
                        vadInst.flush()
                        while (!vadInst.empty()) {
                            val seg = vadInst.front()
                            vadInst.pop()
                            if (seg.samples.size >= MIN_DECODE_SAMPLES) {
                                val tail = decodeFloatArray(rec, seg.samples)
                                if (tail.isNotEmpty()) {
                                    appendFinalizedText(tail)
                                    latestFinalizedUtterance = tail
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "Error flushing TEN VAD: ${e.message}")
                    }
                } else if (pendingSpeech.size >= MIN_DECODE_SAMPLES) {
                    val tail = decodeFloatArray(rec, pendingSpeech.toFloatArray())
                    if (tail.isNotEmpty()) {
                        appendFinalizedText(tail)
                        latestFinalizedUtterance = tail
                    }
                }
            }
            return fullTranscriptBuilder.toString().trim()
        }

        val rec = onlineRecognizer
        val st = onlineStream
        if (rec != null && st != null) {
            try {
                st.inputFinished()
                while (rec.isReady(st)) {
                    rec.decode(st)
                }
                val tailText = rec.getResult(st).text.trim()
                if (tailText.isNotEmpty()) {
                    appendFinalizedText(tailText)
                    latestFinalizedUtterance = tailText
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error flushing ASR tail: ${e.message}")
            }
        }
        return fullTranscriptBuilder.toString().trim()
    }

    @Synchronized
    fun release() {
        try {
            vad?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Error releasing TEN VAD: ${e.message}")
        } finally {
            vad = null
        }

        try {
            offlineRecognizer?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Error releasing OfflineRecognizer: ${e.message}")
        } finally {
            offlineRecognizer = null
        }

        try {
            onlineStream?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Error releasing OnlineStream: ${e.message}")
        } finally {
            onlineStream = null
        }

        try {
            onlineRecognizer?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Error releasing OnlineRecognizer: ${e.message}")
        } finally {
            onlineRecognizer = null
        }

        resetBuffers()
        activeEngineLabel = "Idle"
        usingOfflineCtc = false
        Log.i(TAG, "Sherpa-ONNX native resources released")
    }

    private fun resetBuffers() {
        vadRemainderLen = 0
        pendingSpeech.clear()
        lastPartialSampleCount = 0
        rollingWords.clear()
        fullTranscriptBuilder.clear()
        latestFinalizedUtterance = ""
        lastPartialEmitMs = 0L
        lastEmittedPartial = ""
    }

    private fun appendFinalizedText(text: String) {
        if (fullTranscriptBuilder.isNotEmpty()) {
            fullTranscriptBuilder.append(' ')
        }
        fullTranscriptBuilder.append(text)

        val words = text.split(WHITESPACE_REGEX)
        for (word in words) {
            if (word.isEmpty()) continue
            if (rollingWords.size >= MAX_ROLLING_WORDS) {
                rollingWords.removeFirst()
            }
            rollingWords.addLast(word)
        }
    }

    private fun buildRollingWindow(): String {
        return rollingWords.joinToString(" ")
    }
}
