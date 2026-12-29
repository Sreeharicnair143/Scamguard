package com.example.scamguard.asr

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Thread-safe singleton holding observable ASR UI state.
 * Holds NO Context, Activity, or View references (LeakCanary safe).
 */
object AsrSessionManager {

    private const val MAX_HISTORY_ENTRIES = 100

    data class TranscriptHistoryEntry(
        val callId: String,
        val text: String,
        val timestampMs: Long
    )

    data class AsrUiState(
        val isRunning: Boolean = false,
        val activeTier: CaptureTier? = null,
        val isAutoLanguageMode: Boolean = false,
        val isDetectingLanguage: Boolean = false,
        val activeLanguageCode: String = "",
        val activeLanguageLabel: String = "",
        val audioSourceLabel: String = "",
        val audioLevelRms: Float = 0f,
        val chunksSent: Int = 0,
        val chunksGated: Int = 0,
        val partialText: String = "",
        val latestUtterance: String = "",
        val rollingWindow: String = "",
        val earpieceWarning: String? = null,
        val statusMessage: String = "Idle"
    )

    private val _state = MutableStateFlow(AsrUiState())
    val state: StateFlow<AsrUiState> = _state.asStateFlow()

    private val _history = MutableStateFlow<List<TranscriptHistoryEntry>>(emptyList())
    val history: StateFlow<List<TranscriptHistoryEntry>> = _history.asStateFlow()

    fun addHistoryEntry(callId: String, text: String, timestampMs: Long) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val entry = TranscriptHistoryEntry(
            callId = callId.ifBlank { "Live ASR" },
            text = clean,
            timestampMs = timestampMs
        )
        _history.update { current ->
            (listOf(entry) + current).take(MAX_HISTORY_ENTRIES)
        }
    }

    fun clearHistory() {
        _history.value = emptyList()
    }

    fun setRunning(running: Boolean, statusMessage: String? = null) {
        _state.update { current ->
            current.copy(
                isRunning = running,
                statusMessage = statusMessage ?: if (running) "Listening" else "Idle"
            )
        }
    }

    fun setActiveTier(tier: CaptureTier?, statusMessage: String? = null) {
        _state.update { current ->
            current.copy(
                activeTier = tier,
                statusMessage = statusMessage ?: current.statusMessage
            )
        }
    }

    fun updateTranscript(
        partialText: String,
        latestUtterance: String,
        rollingWindow: String
    ) {
        _state.update { current ->
            current.copy(
                partialText = partialText,
                latestUtterance = latestUtterance.ifEmpty { current.latestUtterance },
                rollingWindow = rollingWindow
            )
        }
    }

    fun setEarpieceWarning(warning: String?) {
        _state.update { current ->
            current.copy(earpieceWarning = warning)
        }
    }

    fun setLanguageState(
        isAutoMode: Boolean,
        isDetecting: Boolean,
        languageCode: String,
        languageLabel: String
    ) {
        _state.update { current ->
            current.copy(
                isAutoLanguageMode = isAutoMode,
                isDetectingLanguage = isDetecting,
                activeLanguageCode = languageCode,
                activeLanguageLabel = languageLabel
            )
        }
    }

    fun setStatusMessage(message: String) {
        _state.update { current ->
            current.copy(statusMessage = message)
        }
    }

    fun updateTelemetry(
        audioSourceLabel: String,
        rms: Float,
        chunksSent: Int,
        chunksGated: Int
    ) {
        _state.update { current ->
            current.copy(
                audioSourceLabel = audioSourceLabel,
                audioLevelRms = rms,
                chunksSent = chunksSent,
                chunksGated = chunksGated
            )
        }
    }

    fun reset(statusMessage: String = "Idle") {
        _state.value = AsrUiState(statusMessage = statusMessage)
    }
}
