package com.example.scamguard.asr

import android.util.Log

/**
 * Snapshot emitted by the streaming ASR engine to decouple speech recognition
 * from the Phase II NLP fraud-detection model.
 */
data class TranscriptChunk(
    val callId: String,
    val partialText: String,
    val latestUtterance: String,
    val rollingWindow: String,
    val isEndpoint: Boolean,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Contract consumed by any downstream fraud-analysis / NLP component.
 */
interface NlpTranscriptConsumer {
    suspend fun onTranscriptReady(chunk: TranscriptChunk)
    suspend fun onCallEnded(callId: String, fullTranscript: String)
}

/**
 * Temporary Phase I consumer that forwards live ASR output to [AsrSessionManager]
 * and logs structured transcripts ready for Phase II NLP ingestion.
 */
class StubNlpConsumer : NlpTranscriptConsumer {

    companion object {
        private const val TAG = "ScamGuardNLP"
    }

    override suspend fun onTranscriptReady(chunk: TranscriptChunk) {
        AsrSessionManager.updateTranscript(
            partialText = chunk.partialText,
            latestUtterance = chunk.latestUtterance,
            rollingWindow = chunk.rollingWindow
        )

        if (chunk.isEndpoint) {
            if (chunk.latestUtterance.isNotBlank()) {
                AsrSessionManager.addHistoryEntry(
                    callId = chunk.callId,
                    text = chunk.latestUtterance,
                    timestampMs = chunk.timestampMs
                )
            }
            Log.d(TAG, "[READY FOR NLP] Utterance: \"${chunk.latestUtterance}\"")
            Log.d(TAG, "[NLP WINDOW] ${chunk.rollingWindow}")
        }
    }

    override suspend fun onCallEnded(callId: String, fullTranscript: String) {
        Log.i(TAG, "Call $callId ended. Full transcript (${fullTranscript.length} chars): $fullTranscript")
    }
}
