package com.example.scamguard.asr

import android.content.Context
import java.io.File

/**
 * Supported offline Sherpa-ONNX NeMo/IndicConformer CTC models loaded from disk
 * (`<externalFilesDir>/asr-models/` or `<filesDir>/asr-models/`) to keep APK size
 * small and avoid doubling storage usage on 6 GB devices.
 */
enum class AsrLanguage(
    val code: String,
    val displayName: String,
    val modelRelPath: String,
    val tokensRelPath: String,
    val engineLabel: String
) {
    ENGLISH(
        code = "en",
        displayName = "English",
        modelRelPath = "en/model.int8.onnx",
        tokensRelPath = "en/tokens.txt",
        engineLabel = "NeMo FastConformer (EN)"
    ),
    MALAYALAM(
        code = "ml",
        displayName = "Malayalam",
        modelRelPath = "ml/model.int8.onnx",
        tokensRelPath = "tokens.txt",
        engineLabel = "IndicConformer (ML)"
    ),
    HINDI(
        code = "hi",
        displayName = "Hindi",
        modelRelPath = "hi/model.int8.onnx",
        tokensRelPath = "tokens.txt",
        engineLabel = "IndicConformer (HI)"
    );

    companion object {
        private const val PREFS_NAME = "scamguard_asr_prefs"
        private const val KEY_SELECTED_LANG = "selected_asr_language"
        const val MODELS_DIR_NAME = "asr-models"
        const val TEN_VAD_FILE_NAME = "ten-vad.onnx"
        const val LID_BASE_ENCODER_REL_PATH = "lid/base-encoder.int8.onnx"
        const val LID_BASE_DECODER_REL_PATH = "lid/base-decoder.int8.onnx"
        const val LID_ENCODER_REL_PATH = "lid/tiny-encoder.int8.onnx"
        const val LID_DECODER_REL_PATH = "lid/tiny-decoder.int8.onnx"

        fun fromCode(code: String?): AsrLanguage {
            return entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ENGLISH
        }

        /**
         * Maps ISO 639-1 language codes returned by Whisper SpokenLanguageIdentification
         * strictly to our supported offline models. Ambiguous codes (e.g., `ur`, `ta`, `kn`,
         * or noise misfires) return `null` so the pipeline falls back to the user's preferred
         * language instead of corrupting Malayalam speech into Hindi.
         */
        fun fromDetectedIsoCode(isoCode: String?): AsrLanguage? {
            return when (isoCode?.trim()?.lowercase()) {
                "en" -> ENGLISH
                "ml" -> MALAYALAM
                "hi" -> HINDI
                else -> null
            }
        }

        fun getSelected(context: Context): AsrLanguage {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return fromCode(prefs.getString(KEY_SELECTED_LANG, ENGLISH.code))
        }

        fun setSelected(context: Context, language: AsrLanguage) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_SELECTED_LANG, language.code).apply()
        }

        /**
         * Returns candidate root folders where model files can live (external app files first
         * so `adb push` works without root, then internal `filesDir`).
         */
        fun candidateModelDirs(context: Context): List<File> {
            val appCtx = context.applicationContext
            val dirs = mutableListOf<File>()
            appCtx.getExternalFilesDir(null)?.let { dirs.add(File(it, MODELS_DIR_NAME)) }
            dirs.add(File(appCtx.filesDir, MODELS_DIR_NAME))
            return dirs
        }

        fun resolveLanguageFiles(context: Context, language: AsrLanguage): Pair<File, File>? {
            for (root in candidateModelDirs(context)) {
                val model = File(root, language.modelRelPath)
                val tokens = File(root, language.tokensRelPath)
                if (model.isFile && model.length() > 1024L && tokens.isFile && tokens.length() > 0L) {
                    return model to tokens
                }
            }
            return null
        }

        fun resolveTenVadFile(context: Context): File? {
            for (root in candidateModelDirs(context)) {
                val vad = File(root, TEN_VAD_FILE_NAME)
                if (vad.isFile && vad.length() > 1024L) {
                    return vad
                }
            }
            return null
        }

        /**
         * Prefers Whisper Base INT8 (far stronger Malayalam vs Hindi discrimination),
         * falling back to Whisper Tiny INT8 if only tiny files are present on disk.
         */
        fun resolveLidFiles(context: Context): Pair<File, File>? {
            for (root in candidateModelDirs(context)) {
                val baseEnc = File(root, LID_BASE_ENCODER_REL_PATH)
                val baseDec = File(root, LID_BASE_DECODER_REL_PATH)
                if (baseEnc.isFile && baseEnc.length() > 1024L && baseDec.isFile && baseDec.length() > 1024L) {
                    return baseEnc to baseDec
                }
            }
            for (root in candidateModelDirs(context)) {
                val encoder = File(root, LID_ENCODER_REL_PATH)
                val decoder = File(root, LID_DECODER_REL_PATH)
                if (encoder.isFile && encoder.length() > 1024L && decoder.isFile && decoder.length() > 1024L) {
                    return encoder to decoder
                }
            }
            return null
        }

        fun isLidAvailable(context: Context): Boolean {
            return resolveLidFiles(context) != null
        }

        fun isAvailable(context: Context, language: AsrLanguage): Boolean {
            return resolveLanguageFiles(context, language) != null
        }
    }
}
