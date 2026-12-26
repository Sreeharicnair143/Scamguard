package com.example.scamguard.asr

import android.content.res.AssetManager
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * Production low-RAM streaming ASR wrapper around Sherpa-ONNX 2.0.4 Zipformer 20M (int8).
 *
 * Uses AssetManager directly to load quantized ONNX graphs from `assets/asr-en-20m/`
 * with zero extra file copies. Call [release] promptly when a call ends to free
 * ~60-90 MB of native C++ ONNX heap immediately.
 */
class SherpaAsrEngine(
    private val assetManager: AssetManager,
    private val modelDir: String = "asr-en-20m",
    private val sampleRate: Int = 16000
) {
    companion object {
        private const val TAG = "SherpaAsrEngine"
        private const val MAX_ROLLING_WORDS = 45
        private const val PARTIAL_THROTTLE_MS = 200L
        private val WHITESPACE_REGEX = Regex("\\s+")
    }

    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null

    private val rollingWords = ArrayDeque<String>(MAX_ROLLING_WORDS)
    private val fullTranscriptBuilder = StringBuilder()
    private var latestFinalizedUtterance: String = ""
    private var lastPartialEmitMs: Long = 0L
    private var lastEmittedPartial: String = ""

    @Synchronized
    fun initialize() {
        if (recognizer != null && stream != null) return

        rollingWords.clear()
        fullTranscriptBuilder.clear()
        latestFinalizedUtterance = ""
        lastPartialEmitMs = 0L
        lastEmittedPartial = ""

        val featConfig = FeatureConfig(
            sampleRate = sampleRate,
            featureDim = 80
        )

        val transducerConfig = OnlineTransducerModelConfig(
            encoder = "$modelDir/encoder-epoch-99-avg-1.int8.onnx",
            decoder = "$modelDir/decoder-epoch-99-avg-1.int8.onnx",
            joiner = "$modelDir/joiner-epoch-99-avg-1.int8.onnx"
        )

        val modelConfig = OnlineModelConfig(
            transducer = transducerConfig,
            tokens = "$modelDir/tokens.txt",
            numThreads = 2,
            debug = false,
            provider = "cpu"
        )

        val endpointConfig = EndpointConfig(
            rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.0f, minUtteranceLength = 0.0f),
            rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 0.8f, minUtteranceLength = 0.0f),
            rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0.0f, minUtteranceLength = 15.0f)
        )

        val config = OnlineRecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            endpointConfig = endpointConfig,
            enableEndpoint = true,
            decodingMethod = "modified_beam_search",
            maxActivePaths = 4
        )

        val startMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "Initializing Sherpa-ONNX from assets/$modelDir/ (sampleRate=$sampleRate, threads=2)")
        val rec = OnlineRecognizer(assetManager = assetManager, config = config)
        val st = rec.createStream("")
        recognizer = rec
        stream = st
        Log.i(TAG, "Sherpa-ONNX Zipformer 20M initialized in ${SystemClock.elapsedRealtime() - startMs} ms")
    }

    @Synchronized
    fun feedAudio(callId: String, samples: FloatArray): TranscriptChunk? {
        val rec = recognizer ?: return null
        val st = stream ?: return null
        if (samples.isEmpty()) return null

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

            if (currentText.isNotEmpty()) {
                Log.d(TAG, "Endpoint [$callId]: \"$currentText\"")
                appendFinalizedText(currentText)
                latestFinalizedUtterance = currentText
                val window = buildRollingWindow()
                return TranscriptChunk(
                    callId = callId,
                    partialText = window,
                    latestUtterance = currentText,
                    rollingWindow = window,
                    isEndpoint = true
                )
            }
            return null
        }

        if (currentText.isEmpty()) return null

        val nowMs = SystemClock.elapsedRealtime()
        if (currentText != lastEmittedPartial && (nowMs - lastPartialEmitMs) >= PARTIAL_THROTTLE_MS) {
            lastPartialEmitMs = nowMs
            lastEmittedPartial = currentText
            Log.d(TAG, "Partial [$callId]: \"$currentText\"")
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
        val rec = recognizer
        val st = stream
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
            stream?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing OnlineStream: ${e.message}")
        } finally {
            stream = null
        }

        try {
            recognizer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing OnlineRecognizer: ${e.message}")
        } finally {
            recognizer = null
        }

        rollingWords.clear()
        fullTranscriptBuilder.clear()
        latestFinalizedUtterance = ""
        lastPartialEmitMs = 0L
        lastEmittedPartial = ""
        Log.i(TAG, "Sherpa-ONNX native resources released")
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
