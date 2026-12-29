package com.example.scamguard.asr

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentification
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationWhisperConfig

/**
 * On-demand Spoken Language Identification powered by Sherpa-ONNX 2.0.4 Whisper Tiny INT8.
 *
 * Loads only for the initial ~2-3 seconds of a live call, classifies the incoming caller's
 * language (`en` / `ml` / `hi`), and IMMEDIATELY releases native C++ memory before the
 * selected CTC transcription model is loaded so peak RAM stays ~322 MB PSS on 6 GB phones.
 *
 * Holds ONLY `applicationContext` (zero Activity/View references — LeakCanary safe).
 */
class SpokenLanguageDetector(context: Context) {

    companion object {
        private const val TAG = "SpokenLangDetector"
        private const val NUM_THREADS = 2 // Matches SM6375's 2x Cortex-A78 performance cores
    }

    data class DetectionResult(
        val rawIsoCode: String,
        val mappedLanguage: AsrLanguage?,
        val latencyMs: Long
    )

    private val appContext = context.applicationContext

    @Volatile
    private var activeIdentifier: SpokenLanguageIdentification? = null

    fun isModelAvailable(): Boolean = AsrLanguage.isLidAvailable(appContext)

    /**
     * Runs one-shot language detection on [samples] and frees native Whisper Tiny memory
     * immediately before returning.
     */
    @Synchronized
    fun detectAndRelease(samples: FloatArray, sampleRate: Int = 16000): DetectionResult? {
        if (samples.isEmpty()) return null
        val files = AsrLanguage.resolveLidFiles(appContext) ?: run {
            Log.w(TAG, "Whisper Tiny LID files not found in asr-models/lid/")
            return null
        }

        val startMs = SystemClock.elapsedRealtime()
        var lid: SpokenLanguageIdentification? = null
        return try {
            val (encoderFile, decoderFile) = files
            val modelTag = if (encoderFile.name.startsWith("base")) "Whisper Base" else "Whisper Tiny"
            Log.i(TAG, "Loading $modelTag LID: enc=${encoderFile.name} dec=${decoderFile.name} samples=${samples.size}")
            val config = SpokenLanguageIdentificationConfig(
                whisper = SpokenLanguageIdentificationWhisperConfig(
                    encoder = encoderFile.absolutePath,
                    decoder = decoderFile.absolutePath,
                    tailPaddings = -1
                ),
                numThreads = NUM_THREADS,
                debug = false,
                provider = "cpu"
            )
            lid = SpokenLanguageIdentification(assetManager = null, config = config)
            activeIdentifier = lid

            val stream = lid.createStream()
            val rawLang = try {
                stream.acceptWaveform(samples, sampleRate)
                lid.compute(stream).trim().lowercase()
            } finally {
                try {
                    stream.release()
                } catch (_: Throwable) {}
            }

            val mapped = AsrLanguage.fromDetectedIsoCode(rawLang)
            val elapsed = SystemClock.elapsedRealtime() - startMs
            Log.i(TAG, "[$modelTag LID] raw=\"$rawLang\" -> mapped=${mapped?.displayName ?: "fallback"} in ${elapsed} ms")
            DetectionResult(rawIsoCode = rawLang, mappedLanguage = mapped, latencyMs = elapsed)
        } catch (t: Throwable) {
            Log.e(TAG, "SpokenLanguageIdentification failed: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        } finally {
            try {
                lid?.release()
            } catch (_: Throwable) {}
            activeIdentifier = null
            Log.i(TAG, "LID native resources released")
        }
    }

    fun release() {
        try {
            activeIdentifier?.release()
        } catch (_: Throwable) {
        } finally {
            activeIdentifier = null
        }
    }
}
