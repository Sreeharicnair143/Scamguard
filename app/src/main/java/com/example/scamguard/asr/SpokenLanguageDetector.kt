package com.example.scamguard.asr

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentification
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationWhisperConfig

/**
 * Spoken Language Identification powered by **Whisper Base INT8** (`lid/base-encoder.int8.onnx`
 * + `lid/base-decoder.int8.onnx`, falling back to Whisper Tiny if Base is absent).
 *
 * Uses strict 2-language pair mapping ([AsrLanguage.mapIsoForPair]):
 * - In [CallLanguagePair.EN_ML] mode: Hindi is NEVER selected (every Indic code maps to Malayalam).
 * - In [CallLanguagePair.EN_HI] mode: Malayalam is NEVER selected (every Indic code maps to Hindi).
 * - Non-Indic noise codes (`ar`, `ja`, `pl`, `ru`, `fr`, `tr`, `la`) return `null` so the router
 *   holds the last valid language inside the active pair.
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
    private var warmIdentifier: SpokenLanguageIdentification? = null

    @Volatile
    private var warmModelTag: String = "Whisper"

    fun isModelAvailable(): Boolean = AsrLanguage.resolveLidFiles(appContext) != null

    fun isLoaded(): Boolean = warmIdentifier != null

    @Synchronized
    fun preload(): Boolean {
        if (warmIdentifier != null) return true
        val files = AsrLanguage.resolveLidFiles(appContext) ?: run {
            Log.w(TAG, "Whisper Base LID files not found in asr-models/lid/")
            return false
        }
        val startMs = SystemClock.elapsedRealtime()
        return try {
            val (encoderFile, decoderFile) = files
            val modelTag = if (encoderFile.name.startsWith("base")) "Whisper Base" else "Whisper Tiny"
            Log.i(TAG, "Preloading $modelTag LID (warm): enc=${encoderFile.name} dec=${decoderFile.name}")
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
            warmIdentifier = SpokenLanguageIdentification(assetManager = null, config = config)
            warmModelTag = modelTag
            Log.i(TAG, "$modelTag LID preloaded in ${SystemClock.elapsedRealtime() - startMs} ms")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to preload LID: ${t.javaClass.simpleName}: ${t.message}", t)
            warmIdentifier = null
            false
        }
    }

    @Synchronized
    fun detectWarm(
        samples: FloatArray,
        pair: CallLanguagePair?,
        sampleRate: Int = 16000
    ): DetectionResult? {
        if (samples.isEmpty()) return null
        val lid = warmIdentifier ?: run {
            if (!preload()) return null
            warmIdentifier ?: return null
        }

        val startMs = SystemClock.elapsedRealtime()
        return try {
            val stream = lid.createStream()
            val rawLang = try {
                stream.acceptWaveform(samples, sampleRate)
                lid.compute(stream).trim().lowercase()
            } finally {
                try {
                    stream.release()
                } catch (_: Throwable) {}
            }
            val mapped = if (pair != null) {
                AsrLanguage.mapIsoForPair(rawLang, pair)
            } else {
                AsrLanguage.mapIsoOpen(rawLang)
            }
            val elapsed = SystemClock.elapsedRealtime() - startMs
            val modeLabel = pair?.displayLabel ?: "OPEN"
            Log.i(
                TAG,
                "[$warmModelTag LID | $modeLabel] raw=\"$rawLang\" -> ${mapped?.displayName ?: "hold"} in $elapsed ms (${samples.size} samples)"
            )
            DetectionResult(rawIsoCode = rawLang, mappedLanguage = mapped, latencyMs = elapsed)
        } catch (t: Throwable) {
            Log.e(TAG, "Warm LID compute failed: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        }
    }

    @Synchronized
    fun detectAndRelease(
        samples: FloatArray,
        pair: CallLanguagePair?,
        sampleRate: Int = 16000
    ): DetectionResult? {
        if (samples.isEmpty()) return null
        val files = AsrLanguage.resolveLidFiles(appContext) ?: return null
        val startMs = SystemClock.elapsedRealtime()
        var lid: SpokenLanguageIdentification? = null
        return try {
            val (encoderFile, decoderFile) = files
            val modelTag = if (encoderFile.name.startsWith("base")) "Whisper Base" else "Whisper Tiny"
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
            val stream = lid.createStream()
            val rawLang = try {
                stream.acceptWaveform(samples, sampleRate)
                lid.compute(stream).trim().lowercase()
            } finally {
                try {
                    stream.release()
                } catch (_: Throwable) {}
            }
            val mapped = if (pair != null) {
                AsrLanguage.mapIsoForPair(rawLang, pair)
            } else {
                AsrLanguage.mapIsoOpen(rawLang)
            }
            val elapsed = SystemClock.elapsedRealtime() - startMs
            val modeLabel = pair?.displayLabel ?: "OPEN"
            Log.i(
                TAG,
                "[$modelTag LID | $modeLabel] raw=\"$rawLang\" -> ${mapped?.displayName ?: "hold"} in $elapsed ms"
            )
            DetectionResult(rawIsoCode = rawLang, mappedLanguage = mapped, latencyMs = elapsed)
        } catch (t: Throwable) {
            Log.e(TAG, "Whisper LID failed: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        } finally {
            try {
                lid?.release()
            } catch (_: Throwable) {}
        }
    }

    @Synchronized
    fun release() {
        try {
            warmIdentifier?.release()
        } catch (_: Throwable) {
        } finally {
            warmIdentifier = null
            Log.i(TAG, "Warm LID native resources released")
        }
    }
}
