package com.example.scamguard.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

enum class CaptureTier(val displayLabel: String) {
    SHIZUKU_DOWNLINK("Shizuku Downlink"),
    ACCESSIBILITY_RECOG("Accessibility Helper"),
    STANDARD_SPEAKER_MIC("Speaker Mic")
}

/**
 * Backpressure-safe 3-tier offline streaming ASR pipeline backed by Sherpa-ONNX 2.0.4.
 *
 * - Runs ONNX model initialization on [Dispatchers.Default] (never blocks the Main thread).
 * - Separates audio capture ([Dispatchers.IO], THREAD_PRIORITY_AUDIO) from decoding
 *   ([Dispatchers.Default]) via a bounded [Channel] and an RMS silence gate.
 * - Detects silent/zero-PCM or failing [AudioRecord] sources and automatically falls back
 *   to the next available source while publishing live RMS/chunk diagnostics to [AsrSessionManager].
 */
class CallAsrPipeline(
    context: Context,
    private val scope: CoroutineScope,
    private val asrEngine: SherpaAsrEngine,
    private val nlpConsumer: NlpTranscriptConsumer,
    private val isAccessibilityCaptureActive: () -> Boolean = { false },
    private val onActiveTierResolved: ((CaptureTier) -> Unit)? = null
) {
    companion object {
        private const val TAG = "CallAsrPipeline"
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = 1600 // 100 ms @ 16 kHz for lower latency
        const val CHUNK_BYTES = CHUNK_SAMPLES * 2
        const val SILENCE_RMS_THRESHOLD = 0.002f
        private const val TARGET_SPEECH_RMS = 0.08f
        private const val MAX_AUTO_GAIN = 8.0f
        private const val ZERO_SIGNAL_RMS_EPSILON = 0.0001f
        private const val MAX_INITIAL_ZERO_CHUNKS = 20 // ~2.0 s of pure digital silence -> try next source
        private const val TRAILING_SILENT_CHUNKS = 10 // ~1.0 s trailing silence for 0.8 s endpointing
        private const val CHANNEL_CAPACITY = 16
    }

    private val appContext = context.applicationContext
    private val lifecycleMutex = Mutex()
    private val running = AtomicBoolean(false)
    private val selfTestActive = AtomicBoolean(false)

    @Volatile
    var activeTier: CaptureTier? = null
        private set

    private var activeCallId: String = ""
    private var captureJob: Job? = null
    private var decodeJob: Job? = null
    private var audioChannel: Channel<FloatArray>? = null
    private var usedShizuku: Boolean = false
    private var chunksSent: Int = 0
    private var chunksGated: Int = 0

    fun isRunning(): Boolean = running.get()

    fun isSelfTestActive(): Boolean = running.get() && selfTestActive.get()

    fun selectBestTier(): CaptureTier {
        return when {
            ShizukuAudioManager.hasShizukuPermission() -> CaptureTier.SHIZUKU_DOWNLINK
            isAccessibilityCaptureActive() -> CaptureTier.ACCESSIBILITY_RECOG
            else -> CaptureTier.STANDARD_SPEAKER_MIC
        }
    }

    fun start(callId: String, requestedTier: CaptureTier = selectBestTier()) {
        scope.launch {
            lifecycleMutex.withLock {
                if (running.get()) {
                    Log.d(TAG, "ASR pipeline already running for $activeCallId")
                    return@withLock
                }
                startInternal(
                    callId = callId,
                    requestedTier = requestedTier,
                    isSelfTest = false
                )
            }
        }
    }

    fun startMicSelfTest(callId: String = "mic-test") {
        scope.launch {
            lifecycleMutex.withLock {
                if (running.get()) {
                    Log.d(TAG, "ASR pipeline already running for $activeCallId")
                    return@withLock
                }
                startInternal(
                    callId = callId,
                    requestedTier = CaptureTier.STANDARD_SPEAKER_MIC,
                    isSelfTest = true
                )
            }
        }
    }

    fun stop(callId: String = activeCallId) {
        scope.launch {
            lifecycleMutex.withLock {
                stopInternal(callId)
            }
        }
    }

    /**
     * Synchronous teardown for Service/Activity onDestroy() right before cancelling scope.
     * Immediately stops capture, unbinds Shizuku, and frees native ONNX heap.
     */
    fun shutdownNow(callId: String = activeCallId) {
        val wasRunning = running.getAndSet(false)
        selfTestActive.set(false)
        val cap = captureJob
        val dec = decodeJob
        val ch = audioChannel
        val shizukuWasUsed = usedShizuku

        captureJob = null
        decodeJob = null
        audioChannel = null
        usedShizuku = false
        activeTier = null

        cap?.cancel()
        if (shizukuWasUsed) {
            ShizukuAudioManager.stopAndUnbind()
        }
        ch?.close()
        dec?.cancel()

        asrEngine.release()
        if (wasRunning || callId.isNotEmpty()) {
            AsrSessionManager.reset(statusMessage = "Idle")
        }
    }

    private suspend fun startInternal(
        callId: String,
        requestedTier: CaptureTier,
        isSelfTest: Boolean
    ) {
        activeCallId = callId
        usedShizuku = false
        chunksSent = 0
        chunksGated = 0
        activeTier = requestedTier
        selfTestActive.set(isSelfTest)
        running.set(true)

        AsrSessionManager.reset(statusMessage = "Loading Sherpa-ONNX model...")
        AsrSessionManager.setRunning(true, statusMessage = "Loading Sherpa-ONNX model...")
        AsrSessionManager.setActiveTier(requestedTier)

        try {
            // ALWAYS initialize ONNX off the Main thread (lifecycleScope defaults to Main).
            withContext(Dispatchers.Default) {
                asrEngine.initialize()
            }
        } catch (ce: CancellationException) {
            running.set(false)
            selfTestActive.set(false)
            activeTier = null
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize SherpaAsrEngine: ${t.javaClass.simpleName}: ${t.message}", t)
            running.set(false)
            selfTestActive.set(false)
            activeTier = null
            AsrSessionManager.reset(
                statusMessage = "ASR init failed: ${t.javaClass.simpleName}: ${t.message}"
            )
            return
        }

        val channel = Channel<FloatArray>(capacity = CHANNEL_CAPACITY)
        audioChannel = channel

        decodeJob = scope.launch(Dispatchers.Default) {
            try {
                for (samples in channel) {
                    val chunk = asrEngine.feedAudio(callId, samples)
                    if (chunk != null) {
                        nlpConsumer.onTranscriptReady(chunk)
                    }
                }
            } catch (_: CancellationException) {
                // Normal stop
            } catch (t: Throwable) {
                Log.e(TAG, "Decode loop error: ${t.javaClass.simpleName}: ${t.message}", t)
                AsrSessionManager.setStatusMessage("Decode error: ${t.message}")
            }
        }

        captureJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            try {
                if (isSelfTest) {
                    AsrSessionManager.setActiveTier(
                        CaptureTier.STANDARD_SPEAKER_MIC,
                        statusMessage = "Self-test starting (Mic)..."
                    )
                    runAudioRecordLoopWithFallback(
                        outChannel = channel,
                        sources = intArrayOf(
                            MediaRecorder.AudioSource.MIC,
                            MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            MediaRecorder.AudioSource.DEFAULT
                        ),
                        tierOnSuccess = CaptureTier.STANDARD_SPEAKER_MIC,
                        statusPrefix = "Self-test listening"
                    )
                    return@launch
                }

                if (requestedTier == CaptureTier.SHIZUKU_DOWNLINK) {
                    val pfd = ShizukuAudioManager.bindAndStartDownlink(appContext, SAMPLE_RATE)
                    if (pfd != null) {
                        usedShizuku = true
                        activeTier = CaptureTier.SHIZUKU_DOWNLINK
                        AsrSessionManager.setActiveTier(
                            CaptureTier.SHIZUKU_DOWNLINK,
                            statusMessage = "Listening (Shizuku Downlink)"
                        )
                        AsrSessionManager.setEarpieceWarning(null)
                        onActiveTierResolved?.invoke(CaptureTier.SHIZUKU_DOWNLINK)
                        runPfdReadLoop(pfd, channel)
                        return@launch
                    }
                    Log.w(TAG, "Shizuku downlink unavailable; falling back to mic capture")
                }

                val fallbackTier = if (requestedTier == CaptureTier.ACCESSIBILITY_RECOG) {
                    CaptureTier.ACCESSIBILITY_RECOG
                } else {
                    CaptureTier.STANDARD_SPEAKER_MIC
                }
                activeTier = fallbackTier
                AsrSessionManager.setActiveTier(
                    fallbackTier,
                    statusMessage = "Starting (${fallbackTier.displayLabel})..."
                )
                runAudioRecordLoopWithFallback(
                    outChannel = channel,
                    sources = intArrayOf(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        MediaRecorder.AudioSource.MIC
                    ),
                    tierOnSuccess = fallbackTier,
                    statusPrefix = "Listening"
                )
            } catch (_: CancellationException) {
                // Expected on stop
            } catch (t: Throwable) {
                Log.e(TAG, "Capture loop error: ${t.javaClass.simpleName}: ${t.message}", t)
                AsrSessionManager.setStatusMessage("Capture error: ${t.message}")
            } finally {
                channel.close()
            }
        }
    }

    private suspend fun stopInternal(callId: String) {
        val wasRunning = running.getAndSet(false)
        selfTestActive.set(false)
        val effectiveCallId = callId.ifBlank { activeCallId }

        val cap = captureJob
        val dec = decodeJob
        val ch = audioChannel
        val shizukuWasUsed = usedShizuku

        captureJob = null
        decodeJob = null
        audioChannel = null
        usedShizuku = false
        activeTier = null

        if (!wasRunning && cap == null && dec == null) {
            asrEngine.release()
            return
        }

        cap?.cancel()
        if (shizukuWasUsed) {
            ShizukuAudioManager.stopAndUnbind()
        }
        ch?.close()

        try {
            cap?.join()
        } catch (_: CancellationException) {}
        try {
            dec?.join()
        } catch (_: CancellationException) {}

        val fullTranscript = asrEngine.flushAndGetFullTranscript()
        try {
            nlpConsumer.onCallEnded(effectiveCallId, fullTranscript)
        } catch (e: Exception) {
            Log.w(TAG, "onCallEnded consumer error: ${e.message}")
        }

        asrEngine.release()
        AsrSessionManager.reset(statusMessage = "Idle")
    }

    private suspend fun runPfdReadLoop(
        pfd: ParcelFileDescriptor,
        outChannel: Channel<FloatArray>
    ) {
        val byteBuffer = ByteArray(CHUNK_BYTES)
        var trailingSilentRemaining = 0

        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            while (currentCoroutineContext().isActive && running.get()) {
                val bytesRead = readExactChunk(input, byteBuffer)
                if (bytesRead <= 0) {
                    Log.w(TAG, "Shizuku PFD read ended (bytesRead=$bytesRead)")
                    break
                }

                val sampleCount = bytesRead / 2
                if (sampleCount == 0) continue

                val floats = pcm16LeToFloatArray(byteBuffer, sampleCount)
                val rms = computeRms(floats)
                trailingSilentRemaining = gateAndSend(
                    samples = floats,
                    rms = rms,
                    outChannel = outChannel,
                    trailingSilentRemaining = trailingSilentRemaining,
                    sourceLabel = "SHIZUKU"
                )
            }
        }
    }

    private fun readExactChunk(
        input: java.io.InputStream,
        dest: ByteArray
    ): Int {
        var offset = 0
        while (offset < dest.size) {
            val read = try {
                input.read(dest, offset, dest.size - offset)
            } catch (_: IOException) {
                return if (offset > 0) offset else -1
            }
            if (read < 0) {
                return if (offset > 0) offset else -1
            }
            if (read == 0) break
            offset += read
        }
        return offset - (offset % 2)
    }

    @SuppressLint("MissingPermission")
    private suspend fun runAudioRecordLoopWithFallback(
        outChannel: Channel<FloatArray>,
        sources: IntArray,
        tierOnSuccess: CaptureTier,
        statusPrefix: String
    ) {
        var anyNonZeroEver = false
        var lastFailureReason = "No AudioRecord source available"

        for (sourceIdx in sources.indices) {
            if (!currentCoroutineContext().isActive || !running.get()) return

            val source = sources[sourceIdx]
            val sourceName = audioSourceLabel(source)
            val hasFallback = sourceIdx < sources.lastIndex

            val recorder = createInitializedAudioRecord(source)
            if (recorder == null) {
                lastFailureReason = "$sourceName failed to initialize"
                Log.w(TAG, lastFailureReason)
                continue
            }

            var started = false
            try {
                recorder.startRecording()
                started = (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            } catch (e: Exception) {
                lastFailureReason = "$sourceName startRecording failed: ${e.message}"
                Log.w(TAG, lastFailureReason)
            }

            if (!started) {
                lastFailureReason = "$sourceName did not enter RECORDING state"
                Log.w(TAG, lastFailureReason)
                safeReleaseAudioRecord(recorder)
                continue
            }

            activeTier = tierOnSuccess
            AsrSessionManager.setActiveTier(
                tierOnSuccess,
                statusMessage = "$statusPrefix ($sourceName)"
            )
            onActiveTierResolved?.invoke(tierOnSuccess)
            Log.i(TAG, "AudioRecord actively recording using $sourceName at ${SAMPLE_RATE}Hz")

            val pcmShorts = ShortArray(CHUNK_SAMPLES)
            var trailingSilentRemaining = 0
            var consecutiveZeroChunks = 0
            var readCount = 0
            var shouldTryNextSource = false

            try {
                while (currentCoroutineContext().isActive && running.get()) {
                    val read = recorder.read(pcmShorts, 0, pcmShorts.size)
                    if (read > 0) {
                        readCount++
                        val floats = FloatArray(read) { i -> pcmShorts[i] / 32768.0f }
                        val rms = computeRms(floats)

                        if (rms > ZERO_SIGNAL_RMS_EPSILON) {
                            anyNonZeroEver = true
                            consecutiveZeroChunks = 0
                        } else {
                            consecutiveZeroChunks++
                        }

                        if (readCount % 10 == 1) {
                            Log.d(
                                TAG,
                                "Audio [$sourceName] chunk #$readCount samples=$read rms=${"%.5f".format(rms)} sent=$chunksSent gated=$chunksGated"
                            )
                        }

                        // If this source produces only digital silence for ~2s and we have another source to try, fall back.
                        if (!anyNonZeroEver && hasFallback && consecutiveZeroChunks >= MAX_INITIAL_ZERO_CHUNKS) {
                            lastFailureReason = "$sourceName produced pure silence (RMS ~0)"
                            Log.w(TAG, "$lastFailureReason; trying fallback source")
                            shouldTryNextSource = true
                            break
                        }

                        trailingSilentRemaining = gateAndSend(
                            samples = floats,
                            rms = rms,
                            outChannel = outChannel,
                            trailingSilentRemaining = trailingSilentRemaining,
                            sourceLabel = sourceName
                        )
                    } else if (read < 0) {
                        lastFailureReason = "$sourceName read error code=$read"
                        Log.w(TAG, lastFailureReason)
                        if (hasFallback) {
                            shouldTryNextSource = true
                        }
                        break
                    }
                }
            } finally {
                safeReleaseAudioRecord(recorder)
            }

            if (!shouldTryNextSource) {
                return
            }
        }

        if (!anyNonZeroEver) {
            Log.e(TAG, "All AudioRecord sources failed or returned silence: $lastFailureReason")
            AsrSessionManager.setStatusMessage(
                "Call audio blocked by Android (RMS 0.000). Start Shizuku for earpiece & speaker capture."
            )
            AsrSessionManager.setEarpieceWarning(
                "Android muted the mic during this call. Start Shizuku via Wireless Debugging and grant permission in Tab 5 for earpiece & speaker transcription."
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun createInitializedAudioRecord(source: Int): AudioRecord? {
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 2)

        val candidate = try {
            AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes * 2
            )
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord init exception for ${audioSourceLabel(source)}: ${e.message}")
            return null
        }

        if (candidate.state == AudioRecord.STATE_INITIALIZED) {
            return candidate
        }

        safeReleaseAudioRecord(candidate)
        return null
    }

    private fun safeReleaseAudioRecord(recorder: AudioRecord?) {
        if (recorder == null) return
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        } catch (_: Exception) {}
        try {
            recorder.release()
        } catch (_: Exception) {}
    }

    private fun audioSourceLabel(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        MediaRecorder.AudioSource.VOICE_DOWNLINK -> "VOICE_DOWNLINK"
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        else -> "SOURCE_$source"
    }

    private fun gateAndSend(
        samples: FloatArray,
        rms: Float,
        outChannel: Channel<FloatArray>,
        trailingSilentRemaining: Int,
        sourceLabel: String
    ): Int {
        val nextTrailing = if (rms >= SILENCE_RMS_THRESHOLD) {
            val boosted = applySoftAutoGain(samples, rms)
            val res = outChannel.trySend(boosted)
            if (res.isSuccess) chunksSent++
            TRAILING_SILENT_CHUNKS
        } else if (trailingSilentRemaining > 0) {
            val res = outChannel.trySend(samples)
            if (res.isSuccess) chunksSent++
            trailingSilentRemaining - 1
        } else {
            chunksGated++
            0
        }

        AsrSessionManager.updateTelemetry(
            audioSourceLabel = sourceLabel,
            rms = rms,
            chunksSent = chunksSent,
            chunksGated = chunksGated
        )
        return nextTrailing
    }

    /**
     * Applies gentle, clamped gain boost for quiet phone/mic PCM (e.g., RMS ~0.006)
     * so Zipformer receives consistent speech amplitude without distorting loud input.
     */
    private fun applySoftAutoGain(samples: FloatArray, rms: Float): FloatArray {
        if (rms <= ZERO_SIGNAL_RMS_EPSILON || rms >= TARGET_SPEECH_RMS) return samples
        val gain = (TARGET_SPEECH_RMS / rms).coerceIn(1.0f, MAX_AUTO_GAIN)
        if (gain <= 1.05f) return samples
        return FloatArray(samples.size) { i ->
            (samples[i] * gain).coerceIn(-0.98f, 0.98f)
        }
    }

    private fun pcm16LeToFloatArray(bytes: ByteArray, sampleCount: Int): FloatArray {
        val floats = FloatArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            floats[i] = sample.toShort() / 32768.0f
        }
        return floats
    }

    private fun computeRms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in samples) {
            sumSq += (s * s)
        }
        return sqrt(sumSq / samples.size).toFloat()
    }
}
