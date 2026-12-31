package com.example.scamguard.asr

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * Multi-language offline Sherpa-ONNX 2.0.4 ASR engine tuned for 6 GB RAM ARM64 phones
 * (specifically Snapdragon 695 SM6375 with 2 big cores -> `numThreads = 2`).
 *
 * Uses your 3 dedicated high-accuracy models (NO model substitution):
 * - **TEN VAD** (`ten-vad.onnx`, 332 KB, 256-sample / 16 ms frames) — 1 shared instance.
 * - **English:** NeMo FastConformer CTC (`en/model.int8.onnx`, ~167 MB)
 * - **Malayalam:** AI4Bharat IndicConformer CTC (`ml/model.int8.onnx`, ~188 MB)
 * - **Hindi:** AI4Bharat IndicConformer CTC (`hi/model.int8.onnx`, ~188 MB)
 *
 * Supports two modes:
 * - **Single-model mode** (off-call manual Tab 5 self-test): loads strictly 1 recognizer.
 * - **RAM-aware warm LRU cache** (live multi-language calls): caches recently used CTC
 *   recognizers in RAM during the active call so switching EN ↔ ML ↔ HI takes **0 ms**
 *   after first load, automatically evicting LRU entries if free RAM drops below
 *   [LOW_AVAIL_MEM_BYTES]. Released 100% the instant the call disconnects.
 *
 * Holds ONLY `applicationContext` (zero Activity/View references — LeakCanary safe).
 */
class SherpaAsrEngine(
    context: Context,
    private val sampleRate: Int = 16000
) {
    companion object {
        private const val TAG = "SherpaAsrEngine"
        private const val MAX_ROLLING_WORDS = 45
        private const val TEN_VAD_WINDOW = 256 // 16 ms @ 16 kHz
        private const val MAX_SPEECH_BUFFER_SAMPLES = 16000 * 6 + 8000 // 6.5 s cap (matches 6.0 s maxSpeechDuration)
        private const val PARTIAL_DECODE_STEP_SAMPLES = 24000 // 1.5 s — snappier live preview + early LID
        private const val MAX_LID_WINDOW_SAMPLES = 32000 // Cap LID input to most recent 2.0 s (~380 ms)
        private const val MIN_DECODE_SAMPLES = 4000 // 0.25 s minimum so short "Hi"/"Yes"/"Ok" aren't dropped
        private const val NUM_THREADS = 2 // Matches SM6375's 2x Cortex-A78 performance cores
        private const val MAX_WARM_RECOGNIZERS = 2 // Strictly 2-model pair: (EN + ML) OR (EN + HI)
        private const val LOW_AVAIL_MEM_BYTES = 450L * 1024L * 1024L // Evict LRU only below ~450 MB free (keeps EN+ML or EN+Whisper warm on 6 GB phones)
        private val WHITESPACE_REGEX = Regex("\\s+")
    }

    private val appContext = context.applicationContext

    // LRU cache ordered from least-recently-used to most-recently-used.
    private val recognizerCache = LinkedHashMap<AsrLanguage, OfflineRecognizer>(MAX_WARM_RECOGNIZERS, 0.75f, true)
    private var vad: Vad? = null

    private var activeLanguage: AsrLanguage = AsrLanguage.ENGLISH
    private var activeEngineLabel: String = "Idle"

    private val vadRemainder = FloatArray(TEN_VAD_WINDOW)
    private var vadRemainderLen: Int = 0
    private val pendingSpeech = ArrayList<Float>(MAX_SPEECH_BUFFER_SAMPLES)
    private var lastPartialSampleCount: Int = 0
    @Volatile
    private var lastVadSpeechDetected: Boolean = false
    @Volatile
    private var lastVadSegmentCount: Int = 0

    private val rollingWords = ArrayDeque<String>(MAX_ROLLING_WORDS)
    private val fullTranscriptBuilder = StringBuilder()
    private var latestFinalizedUtterance: String = ""
    private var lastEmittedPartial: String = ""

    fun getActiveEngineLabel(): String = activeEngineLabel

    fun getActiveLanguage(): AsrLanguage = activeLanguage

    @Synchronized
    fun isLanguageCached(language: AsrLanguage): Boolean = recognizerCache.containsKey(language)

    @Synchronized
    fun getCachedLanguages(): List<AsrLanguage> = recognizerCache.keys.toList()

    /**
     * Checks device available RAM via [ActivityManager] so caching multiple CTC models
     * never causes low-memory kills on 6 GB phones running other apps.
     */
    fun getAvailableMemoryBytes(): Long {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            if (info.lowMemory) 0L else info.availMem
        } catch (_: Throwable) {
            LOW_AVAIL_MEM_BYTES
        }
    }

    /**
     * Ensures the single shared TEN VAD instance is loaded for per-utterance segmentation.
     */
    @Synchronized
    fun ensureVadInitialized(): Boolean {
        if (vad != null) return true
        val vadFile = AsrLanguage.resolveTenVadFile(appContext) ?: run {
            Log.w(TAG, "ten-vad.onnx not found")
            return false
        }
        return try {
            val startMs = SystemClock.elapsedRealtime()
            val vadCfg = VadModelConfig(
                tenVadModelConfig = TenVadModelConfig(
                    model = vadFile.absolutePath,
                    threshold = 0.35f,
                    minSilenceDuration = 0.50f,
                    minSpeechDuration = 0.12f,
                    windowSize = TEN_VAD_WINDOW,
                    maxSpeechDuration = 6.0f
                ),
                sampleRate = sampleRate,
                numThreads = 1,
                provider = "cpu",
                debug = false
            )
            vad = Vad(assetManager = null, config = vadCfg)
            Log.i(TAG, "Shared TEN VAD loaded in ${SystemClock.elapsedRealtime() - startMs} ms")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to init shared TEN VAD: ${t.message}", t)
            vad = null
            false
        }
    }

    /**
     * Loads [overrideLanguage] (or the user's manual selection) and sets it as the active
     * recognizer. In single-model mode (`useCache = false`), releases any previously loaded
     * recognizer first.
     */
    @Synchronized
    fun initialize(
        overrideLanguage: AsrLanguage? = null,
        preserveTranscript: Boolean = false,
        useCache: Boolean = false
    ) {
        resetAudioBuffers()
        if (!preserveTranscript) {
            resetTranscriptBuffers()
        }
        val chosenLang = overrideLanguage ?: AsrLanguage.getSelected(appContext)
        if (!useCache && recognizerCache.isNotEmpty() && !recognizerCache.containsKey(chosenLang)) {
            evictAllRecognizers()
        }
        ensureVadInitialized()
        getOrLoadRecognizer(chosenLang, allowCache = useCache)
    }

    /**
     * Ensures [language] is loaded (reusing the warm LRU cache when allowed) and returns it.
     * Evicts the least-recently-used recognizer first if free RAM falls below [LOW_AVAIL_MEM_BYTES].
     */
    @Synchronized
    fun ensureLanguageLoaded(language: AsrLanguage, allowCache: Boolean = true): AsrLanguage {
        val resolvedLang = resolveAvailableLanguage(language)
        getOrLoadRecognizer(resolvedLang, allowCache = allowCache)
        return activeLanguage
    }

    /**
     * Returns the most recent speech samples (up to 2.0 s) while someone is speaking continuously,
     * used for early mid-sentence LID so endpoint decoding incurs **0 ms** extra LID latency.
     */
    @Synchronized
    fun getPendingSpeechForEarlyLid(minSamples: Int = PARTIAL_DECODE_STEP_SAMPLES): FloatArray? {
        val size = pendingSpeech.size
        if (size < minSamples) return null
        val start = (size - MAX_LID_WINDOW_SAMPLES).coerceAtLeast(0)
        val count = size - start
        val out = FloatArray(count)
        for (i in 0 until count) {
            out[i] = pendingSpeech[start + i]
        }
        return out
    }

    /**
     * Returns true when `pendingSpeech` is non-empty (caller currently mid-utterance).
     */
    @Synchronized
    fun isCurrentlyInSpeech(): Boolean = pendingSpeech.isNotEmpty()

    @Synchronized
    fun getPendingSpeechSamplesCount(): Int = pendingSpeech.size

    fun isLastVadSpeechDetected(): Boolean = lastVadSpeechDetected

    fun getLastVadSegmentCount(): Int = lastVadSegmentCount

    /**
     * Silently pre-warms at most one uncached language model inside [allowedLanguages] during idle
     * call silence when free RAM comfortably exceeds [minAvailBytes] (saves ~220 MB by never
     * warming the unused 3rd language!).
     */
    @Synchronized
    fun prewarmNextLanguageIfSafe(
        minAvailBytes: Long,
        allowedLanguages: List<AsrLanguage>
    ): AsrLanguage? {
        if (recognizerCache.size >= MAX_WARM_RECOGNIZERS) return null
        val availBytes = getAvailableMemoryBytes()
        if (availBytes < minAvailBytes) return null
        val nextLang = allowedLanguages
            .firstOrNull { !recognizerCache.containsKey(it) && AsrLanguage.resolveLanguageFiles(appContext, it) != null }
            ?: return null
        val savedActive = activeLanguage
        val savedLabel = activeEngineLabel
        Log.i(TAG, "Silent pre-warm [${nextLang.code}] (availMem=${availBytes / (1024L * 1024L)}MB)")
        getOrLoadRecognizer(nextLang, allowCache = true)
        activeLanguage = savedActive
        activeEngineLabel = savedLabel
        return nextLang
    }

    /**
     * Decodes a live partial preview of the active utterance using [language]'s warm recognizer.
     */
    @Synchronized
    fun emitLivePartial(callId: String, language: AsrLanguage): TranscriptChunk? {
        if (pendingSpeech.size < PARTIAL_DECODE_STEP_SAMPLES) return null
        val rec = recognizerCache[language] ?: return null
        lastPartialSampleCount = pendingSpeech.size
        val preview = decodeFloatArray(rec, pendingSpeech.toFloatArray())
        if (preview.isEmpty() || preview == lastEmittedPartial) return null
        lastEmittedPartial = preview
        Log.d(TAG, "Partial [${language.code}][$callId]: \"$preview\"")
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

    /**
     * Feeds a raw audio chunk through the shared TEN VAD and returns all completed speech
     * segments. When [partialLanguage] is provided, also emits a live partial preview.
     * Pass `partialLanguage = null` in warm-router mode to run early mid-sentence LID first.
     */
    @Synchronized
    fun pushAudioAndDrainSegments(
        callId: String,
        samples: FloatArray,
        partialLanguage: AsrLanguage? = null
    ): Pair<List<FloatArray>, TranscriptChunk?> {
        if (samples.isEmpty()) return emptyList<FloatArray>() to null
        val vadInst = vad ?: return emptyList<FloatArray>() to null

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

        val segments = ArrayList<FloatArray>()
        while (!vadInst.empty()) {
            val segment = vadInst.front()
            vadInst.pop()
            pendingSpeech.clear()
            lastPartialSampleCount = 0
            if (segment.samples.size >= MIN_DECODE_SAMPLES) {
                segments.add(segment.samples)
            } else {
                Log.d(TAG, "Dropped short VAD blip (${segment.samples.size} samples)")
            }
        }
        lastVadSpeechDetected = vadInst.isSpeechDetected()
        lastVadSegmentCount = segments.size

        var partialChunk: TranscriptChunk? = null
        if (segments.isEmpty() && partialLanguage != null &&
            pendingSpeech.size >= PARTIAL_DECODE_STEP_SAMPLES &&
            (pendingSpeech.size - lastPartialSampleCount) >= PARTIAL_DECODE_STEP_SAMPLES
        ) {
            val rec = recognizerCache[partialLanguage]
            if (rec != null) {
                lastPartialSampleCount = pendingSpeech.size
                val preview = decodeFloatArray(rec, pendingSpeech.toFloatArray())
                if (preview.isNotEmpty() && preview != lastEmittedPartial) {
                    lastEmittedPartial = preview
                    Log.d(TAG, "Partial [${partialLanguage.code}][$callId]: \"$preview\"")
                    val baseWindow = buildRollingWindow()
                    val combined = if (baseWindow.isEmpty()) preview else "$baseWindow $preview"
                    partialChunk = TranscriptChunk(
                        callId = callId,
                        partialText = combined,
                        latestUtterance = latestFinalizedUtterance,
                        rollingWindow = combined,
                        isEndpoint = false
                    )
                }
            }
        }

        return segments to partialChunk
    }

    /**
     * Decodes [samples] using an already-warm recognizer in the LRU cache without loading
     * new models or modifying transcript buffers. Used as a fast (~150 ms) English plausibility
     * guard before allowing Whisper Base LID to switch away from English on Indian accents.
     */
    @Synchronized
    fun previewDecodeOnly(language: AsrLanguage, samples: FloatArray): String? {
        if (samples.size < MIN_DECODE_SAMPLES) return null
        val rec = recognizerCache[language] ?: return null
        return decodeFloatArray(rec, samples)
    }

    /**
     * Commits text already produced by [previewDecodeOnly] without running CTC inference twice.
     */
    @Synchronized
    fun commitPreDecodedSegment(
        callId: String,
        language: AsrLanguage,
        text: String,
        decodeMs: Long = 0L
    ): TranscriptChunk? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        activeLanguage = language
        activeEngineLabel = if (vad != null) "${language.engineLabel} + TEN VAD" else language.engineLabel
        Log.d(TAG, "Endpoint [${language.code}][$callId] (${decodeMs} ms, reused preview): \"$cleaned\"")
        return commitFinalChunk(callId, cleaned)
    }

    /**
     * Decodes a finalized TEN-VAD speech segment directly with [language]'s warm CTC recognizer
     * (loading it into the RAM-aware cache on first use) and commits the result to the shared
     * 45-word rolling window & full call transcript.
     */
    @Synchronized
    fun decodeAndCommitSegment(
        callId: String,
        language: AsrLanguage,
        samples: FloatArray,
        allowCache: Boolean = true
    ): TranscriptChunk? {
        if (samples.size < MIN_DECODE_SAMPLES) return null
        val startMs = SystemClock.elapsedRealtime()
        val resolvedLang = resolveAvailableLanguage(language)
        val rec = getOrLoadRecognizer(resolvedLang, allowCache = allowCache)
        val text = decodeFloatArray(rec, samples)
        val decodeMs = SystemClock.elapsedRealtime() - startMs
        if (text.isEmpty()) {
            Log.d(TAG, "Empty decode [${resolvedLang.code}] (${samples.size} samples, $decodeMs ms)")
            return null
        }
        Log.d(TAG, "Endpoint [${resolvedLang.code}][$callId] ($decodeMs ms): \"$text\"")
        return commitFinalChunk(callId, text)
    }

    /**
     * Single-model convenience path used by manual off-call Tab 5 Mic Self-Test.
     */
    @Synchronized
    fun feedAudio(callId: String, samples: FloatArray): TranscriptChunk? {
        if (samples.isEmpty()) return null
        val rec = recognizerCache[activeLanguage] ?: return null
        val vadInst = vad

        if (vadInst == null) {
            appendToPendingSpeech(samples)
            if (pendingSpeech.size >= 40000) {
                val text = decodeFloatArray(rec, pendingSpeech.toFloatArray())
                pendingSpeech.clear()
                lastPartialSampleCount = 0
                if (text.isNotEmpty()) {
                    return commitFinalChunk(callId, text)
                }
            }
            return null
        }

        val (segments, partialChunk) = pushAudioAndDrainSegments(
            callId = callId,
            samples = samples,
            partialLanguage = activeLanguage
        )
        var lastChunk: TranscriptChunk? = null
        for (seg in segments) {
            val text = decodeFloatArray(rec, seg)
            if (text.isNotEmpty()) {
                lastChunk = commitFinalChunk(callId, text)
            }
        }
        return lastChunk ?: partialChunk
    }

    @Synchronized
    fun flushAndGetFullTranscript(): String {
        val rec = recognizerCache[activeLanguage]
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

    @Synchronized
    fun release(preserveTranscript: Boolean = false) {
        try {
            vad?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Error releasing TEN VAD: ${e.message}")
        } finally {
            vad = null
        }

        evictAllRecognizers()
        resetAudioBuffers()
        if (!preserveTranscript) {
            resetTranscriptBuffers()
        }
        activeEngineLabel = "Idle"
        Log.i(TAG, "Sherpa-ONNX native resources released (preserveTranscript=$preserveTranscript)")
    }

    private fun resolveAvailableLanguage(requested: AsrLanguage): AsrLanguage {
        if (AsrLanguage.resolveLanguageFiles(appContext, requested) != null) {
            return requested
        }
        if (requested != AsrLanguage.ENGLISH &&
            AsrLanguage.resolveLanguageFiles(appContext, AsrLanguage.ENGLISH) != null
        ) {
            Log.w(TAG, "${requested.displayName} model missing; falling back to EN FastConformer")
            return AsrLanguage.ENGLISH
        }
        throw IllegalStateException(
            "No offline ASR model found in asr-models/. Push en/ml/hi model.int8.onnx files via adb."
        )
    }

    private fun getOrLoadRecognizer(language: AsrLanguage, allowCache: Boolean): OfflineRecognizer {
        recognizerCache[language]?.let { existing ->
            activeLanguage = language
            activeEngineLabel = if (vad != null) "${language.engineLabel} + TEN VAD" else language.engineLabel
            return existing
        }

        val ctcFiles = AsrLanguage.resolveLanguageFiles(appContext, language)
            ?: throw IllegalStateException(
                "Model files for ${language.displayName} missing in asr-models/."
            )

        // Memory-safe eviction before loading a new recognizer.
        if (!allowCache) {
            evictAllRecognizers()
        } else {
            val availBytes = getAvailableMemoryBytes()
            val availMb = availBytes / (1024L * 1024L)
            while (recognizerCache.size >= MAX_WARM_RECOGNIZERS ||
                (recognizerCache.isNotEmpty() && availBytes < LOW_AVAIL_MEM_BYTES)
            ) {
                val lruEntry = recognizerCache.entries.firstOrNull() ?: break
                Log.i(TAG, "Evicting LRU recognizer ${lruEntry.key.code} (cached=${recognizerCache.size}, availMem=${availMb}MB)")
                safeReleaseRecognizer(lruEntry.key, lruEntry.value)
                recognizerCache.remove(lruEntry.key)
                if (availBytes < LOW_AVAIL_MEM_BYTES && recognizerCache.isNotEmpty()) {
                    // Only keep 1 recognizer under low RAM pressure.
                    continue
                }
                break
            }
        }

        val (modelFile, tokensFile) = ctcFiles
        val startMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "Loading ${language.engineLabel}: model=${modelFile.name} threads=$NUM_THREADS (cached=${recognizerCache.size})")

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
            modelConfig = OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(model = modelFile.absolutePath),
                tokens = tokensFile.absolutePath,
                numThreads = NUM_THREADS,
                debug = false,
                provider = "cpu"
            ),
            decodingMethod = "greedy_search"
        )

        val rec = OfflineRecognizer(assetManager = null, config = config)
        recognizerCache[language] = rec
        activeLanguage = language
        activeEngineLabel = if (vad != null) "${language.engineLabel} + TEN VAD" else language.engineLabel
        Log.i(
            TAG,
            "$activeEngineLabel ready in ${SystemClock.elapsedRealtime() - startMs} ms (warm=${recognizerCache.keys.joinToString(",") { it.code }})"
        )
        return rec
    }

    private fun evictAllRecognizers() {
        for ((lang, rec) in recognizerCache) {
            safeReleaseRecognizer(lang, rec)
        }
        recognizerCache.clear()
    }

    private fun safeReleaseRecognizer(lang: AsrLanguage, rec: OfflineRecognizer) {
        try {
            rec.release()
            Log.d(TAG, "Released recognizer [${lang.code}]")
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing recognizer [${lang.code}]: ${t.message}")
        }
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
        lastEmittedPartial = ""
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

    private fun resetAudioBuffers() {
        vadRemainderLen = 0
        pendingSpeech.clear()
        lastPartialSampleCount = 0
        lastEmittedPartial = ""
        lastVadSpeechDetected = false
        lastVadSegmentCount = 0
    }

    private fun resetTranscriptBuffers() {
        rollingWords.clear()
        fullTranscriptBuilder.clear()
        latestFinalizedUtterance = ""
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
