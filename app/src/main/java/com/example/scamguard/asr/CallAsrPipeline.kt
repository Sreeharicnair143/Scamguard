package com.example.scamguard.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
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
        private const val TARGET_MIC_RMS = 0.05f
        private const val MAX_MIC_GAIN = 3.5f
        private const val MAX_PEAK_AFTER_GAIN = 0.85f
        private const val PRE_ROLL_CHUNKS = 3 // 300 ms pre-roll so word onsets ("H", "S", "F") are never clipped
        private const val ZERO_SIGNAL_RMS_EPSILON = 0.0001f
        private const val MAX_INITIAL_ZERO_CHUNKS = 20 // ~2.0 s of pure digital silence -> try next source
        private const val TRAILING_SILENT_CHUNKS = 14 // ~1.4 s trailing silence for 1.2 s endpointing
        private const val CHANNEL_CAPACITY = 80 // 8.0 s buffer so zero audio is lost during dynamic LID + CTC load
        private const val LID_PRE_ROLL_CHUNKS = 4 // 400 ms pre-roll for word onsets
        private const val LID_MIN_VOICED_CHUNKS = 25 // 2.5 s REAL speech (TEN VAD gated) -> accurate ML vs HI vs EN
        private const val LID_SHORT_VOICED_CHUNKS = 14 // 1.4 s real speech + pause
        private const val LID_SILENCE_AFTER_SPEECH_CHUNKS = 9 // 0.9 s pause
        private const val LID_MAX_BUFFER_CHUNKS = 55 // 5.5 s cap after speech starts
        private const val LID_VAD_WINDOW = 256 // 16 ms @ 16 kHz for TEN VAD
    }

    private val appContext = context.applicationContext
    private val languageDetector = SpokenLanguageDetector(appContext)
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

    fun start(
        callId: String,
        requestedTier: CaptureTier = selectBestTier(),
        dynamicLanguageMode: Boolean = false
    ) {
        scope.launch {
            lifecycleMutex.withLock {
                if (running.get()) {
                    Log.d(TAG, "ASR pipeline already running for $activeCallId")
                    return@withLock
                }
                startInternal(
                    callId = callId,
                    requestedTier = requestedTier,
                    isSelfTest = false,
                    dynamicLanguageMode = dynamicLanguageMode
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
                    isSelfTest = true,
                    dynamicLanguageMode = false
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

        languageDetector.release()
        asrEngine.release()
        if (wasRunning || callId.isNotEmpty()) {
            AsrSessionManager.reset(statusMessage = "Idle")
        }
    }

    private suspend fun startInternal(
        callId: String,
        requestedTier: CaptureTier,
        isSelfTest: Boolean,
        dynamicLanguageMode: Boolean
    ) {
        activeCallId = callId
        usedShizuku = false
        chunksSent = 0
        chunksGated = 0
        activeTier = requestedTier
        selfTestActive.set(isSelfTest)
        running.set(true)

        val useAutoLid = dynamicLanguageMode && !isSelfTest && languageDetector.isModelAvailable()
        val manualLang = AsrLanguage.getSelected(appContext)
        val initialStatus = if (useAutoLid) {
            "Detecting caller language..."
        } else {
            "Loading ${manualLang.engineLabel}..."
        }

        AsrSessionManager.reset(statusMessage = initialStatus)
        AsrSessionManager.setRunning(true, statusMessage = initialStatus)
        AsrSessionManager.setActiveTier(requestedTier)

        val engineLabel: String
        if (useAutoLid) {
            AsrSessionManager.setLanguageState(
                isAutoMode = true,
                isDetecting = true,
                languageCode = "",
                languageLabel = "Detecting..."
            )
            engineLabel = "Auto LID + CTC"
            Log.i(TAG, "Dynamic call language detection enabled (Whisper Base/Tiny LID -> EN/ML/HI)")
        } else {
            try {
                // ALWAYS initialize ONNX off the Main thread (lifecycleScope defaults to Main).
                withContext(Dispatchers.Default) {
                    asrEngine.initialize(overrideLanguage = manualLang)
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
            engineLabel = asrEngine.getActiveEngineLabel()
            val activeLang = asrEngine.getActiveLanguage()
            AsrSessionManager.setLanguageState(
                isAutoMode = dynamicLanguageMode && !isSelfTest,
                isDetecting = false,
                languageCode = activeLang.code,
                languageLabel = if (dynamicLanguageMode && !isSelfTest) {
                    "Auto fallback: ${activeLang.displayName}"
                } else {
                    "Manual: ${activeLang.displayName}"
                }
            )
            Log.i(TAG, "ASR engine ready: $engineLabel")
            AsrSessionManager.setStatusMessage("Ready ($engineLabel)")
        }

        val channel = Channel<FloatArray>(capacity = CHANNEL_CAPACITY)
        audioChannel = channel

        decodeJob = scope.launch(Dispatchers.Default) {
            try {
                if (useAutoLid) {
                    runDynamicLidThenDecode(callId, channel)
                } else {
                    for (samples in channel) {
                        val chunk = asrEngine.feedAudio(callId, samples)
                        if (chunk != null) {
                            nlpConsumer.onTranscriptReady(chunk)
                        }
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
                        statusPrefix = "$engineLabel • Self-test"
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
                            statusMessage = "$engineLabel • Shizuku Downlink"
                        )
                        AsrSessionManager.setEarpieceWarning(null)
                        onActiveTierResolved?.invoke(CaptureTier.SHIZUKU_DOWNLINK)
                        runPfdReadLoop(pfd, channel)
                        return@launch
                    }
                    val shizukuErr = ShizukuAudioManager.lastError.ifBlank { "unavailable" }
                    Log.w(TAG, "Shizuku downlink unavailable ($shizukuErr); falling back to mic capture")
                    AsrSessionManager.setStatusMessage("Shizuku err: $shizukuErr")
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
                    statusPrefix = "$engineLabel • Listening"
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

        languageDetector.release()
        asrEngine.release()
        AsrSessionManager.reset(statusMessage = "Idle")
    }

    /**
     * Collects confirmed caller speech using TEN VAD (ignoring line noise, hiss, and silence),
     * detects EN/ML/HI with Whisper Base INT8 (falling back to Tiny if Base is absent, then
     * releasing its RAM immediately), initializes only the detected CTC model, replays the
     * buffered opening words so nothing is missed, then streams live audio continuously.
     */
    private suspend fun runDynamicLidThenDecode(
        callId: String,
        channel: Channel<FloatArray>
    ) {
        val preRoll = ArrayDeque<FloatArray>(LID_PRE_ROLL_CHUNKS)
        val replayBuffer = ArrayList<FloatArray>(LID_MAX_BUFFER_CHUNKS)
        val speechOnlySamples = ArrayList<Float>(LID_MIN_VOICED_CHUNKS * CHUNK_SAMPLES + CHUNK_SAMPLES)
        var speechStarted = false
        var voicedChunks = 0
        var silenceAfterSpeech = 0
        var engineReady = false

        val lidVad: Vad? = try {
            AsrLanguage.resolveTenVadFile(appContext)?.let { vadFile ->
                val cfg = VadModelConfig(
                    tenVadModelConfig = TenVadModelConfig(
                        model = vadFile.absolutePath,
                        threshold = 0.5f,
                        minSilenceDuration = 0.25f,
                        minSpeechDuration = 0.16f,
                        windowSize = LID_VAD_WINDOW,
                        maxSpeechDuration = 5.0f
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false
                )
                Vad(assetManager = null, config = cfg)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "LID TEN VAD init failed, falling back to RMS gating: ${t.message}")
            null
        }
        val vadFrame = FloatArray(LID_VAD_WINDOW)

        try {
            for (samples in channel) {
                if (!engineReady) {
                    val rms = computeRms(samples)
                    val isVoiced = if (lidVad != null) {
                        var voicedFrames = 0
                        var offset = 0
                        while (offset + LID_VAD_WINDOW <= samples.size) {
                            System.arraycopy(samples, offset, vadFrame, 0, LID_VAD_WINDOW)
                            lidVad.acceptWaveform(vadFrame)
                            if (lidVad.isSpeechDetected()) {
                                voicedFrames++
                                for (s in vadFrame) speechOnlySamples.add(s)
                            }
                            offset += LID_VAD_WINDOW
                        }
                        voicedFrames > 0
                    } else {
                        val hit = rms >= SILENCE_RMS_THRESHOLD
                        if (hit) {
                            for (s in samples) speechOnlySamples.add(s)
                        }
                        hit
                    }

                    if (!speechStarted) {
                        if (preRoll.size >= LID_PRE_ROLL_CHUNKS) {
                            preRoll.removeFirst()
                        }
                        preRoll.addLast(samples)
                        if (isVoiced) {
                            speechStarted = true
                            while (preRoll.isNotEmpty()) {
                                replayBuffer.add(preRoll.removeFirst())
                            }
                            voicedChunks = 1
                            silenceAfterSpeech = 0
                        }
                        continue
                    }

                    replayBuffer.add(samples)
                    if (isVoiced) {
                        voicedChunks++
                        silenceAfterSpeech = 0
                    } else {
                        silenceAfterSpeech++
                    }

                    val shouldDetect =
                        voicedChunks >= LID_MIN_VOICED_CHUNKS ||
                            (voicedChunks >= LID_SHORT_VOICED_CHUNKS && silenceAfterSpeech >= LID_SILENCE_AFTER_SPEECH_CHUNKS) ||
                            replayBuffer.size >= LID_MAX_BUFFER_CHUNKS

                    if (!shouldDetect) continue

                    // Release LID VAD immediately before loading Whisper Base.
                    try {
                        lidVad?.release()
                    } catch (_: Throwable) {}

                    // Feed pure speech frames to Whisper Base; fall back to full replay buffer if tiny.
                    val lidInput = if (speechOnlySamples.size >= 8000) {
                        speechOnlySamples.toFloatArray()
                    } else {
                        val totalSamples = replayBuffer.sumOf { it.size }
                        FloatArray(totalSamples).also { out ->
                            var pos = 0
                            for (chunk in replayBuffer) {
                                System.arraycopy(chunk, 0, out, pos, chunk.size)
                                pos += chunk.size
                            }
                        }
                    }

                    val speechRms = computeRms(lidInput)
                    Log.i(
                        TAG,
                        "Running LID on ${lidInput.size} samples (voicedChunks=$voicedChunks, replayChunks=${replayBuffer.size}, rms=${"%.4f".format(speechRms)}, tenVad=${lidVad != null})"
                    )
                    AsrSessionManager.setStatusMessage("Identifying language...")
                    val detection = languageDetector.detectAndRelease(lidInput, SAMPLE_RATE)
                    val targetLang = detection?.mappedLanguage ?: AsrLanguage.getSelected(appContext)
                    val raw = detection?.rawIsoCode?.lowercase().orEmpty()
                    val autoLabel = if (detection?.mappedLanguage != null) {
                        "Auto: ${targetLang.displayName} ($raw)"
                    } else {
                        if (raw.isNotEmpty()) "Auto ($raw→${targetLang.displayName})"
                        else "Auto→${targetLang.displayName}"
                    }

                    AsrSessionManager.setLanguageState(
                        isAutoMode = true,
                        isDetecting = false,
                        languageCode = targetLang.code,
                        languageLabel = autoLabel
                    )
                    AsrSessionManager.setStatusMessage("Loading ${targetLang.engineLabel}...")

                    asrEngine.initialize(overrideLanguage = targetLang)
                    val readyLabel = asrEngine.getActiveEngineLabel()
                    val tierText = activeTier?.displayLabel ?: "Active"
                    Log.i(TAG, "Dynamic call locked to $autoLabel ($readyLabel) — replaying ${replayBuffer.size} chunks")
                    AsrSessionManager.setStatusMessage("$readyLabel • $tierText")

                    // Replay the opening speech buffer so the caller's first words are transcribed.
                    for (buffered in replayBuffer) {
                        val chunk = asrEngine.feedAudio(callId, buffered)
                        if (chunk != null) {
                            nlpConsumer.onTranscriptReady(chunk)
                        }
                    }
                    replayBuffer.clear()
                    speechOnlySamples.clear()
                    preRoll.clear()
                    engineReady = true
                    continue
                }

                val chunk = asrEngine.feedAudio(callId, samples)
                if (chunk != null) {
                    nlpConsumer.onTranscriptReady(chunk)
                }
            }
        } finally {
            if (!engineReady) {
                try {
                    lidVad?.release()
                } catch (_: Throwable) {}
            }
        }
    }

    private suspend fun runPfdReadLoop(
        pfd: ParcelFileDescriptor,
        outChannel: Channel<FloatArray>
    ) {
        val byteBuffer = ByteArray(CHUNK_BYTES)
        var chunkCount = 0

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
                chunkCount++

                if (chunkCount % 20 == 1) {
                    Log.d(TAG, "Audio [SHIZUKU] chunk #$chunkCount samples=$sampleCount rms=${"%.5f".format(rms)} sent=$chunksSent")
                }

                // Stream VOICE_DOWNLINK continuously with zero AGC pumping and zero onset chopping!
                val res = outChannel.trySend(floats)
                if (res.isSuccess) chunksSent++
                AsrSessionManager.updateTelemetry(
                    audioSourceLabel = "SHIZUKU",
                    rms = rms,
                    chunksSent = chunksSent,
                    chunksGated = chunksGated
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
            val preRoll = ArrayDeque<FloatArray>(PRE_ROLL_CHUNKS)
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
                            preRoll = preRoll,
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
            val shizukuNote = ShizukuAudioManager.lastError.takeIf { it.isNotBlank() }
                ?.let { " | Shizuku: $it" }
                .orEmpty()
            Log.e(TAG, "All AudioRecord sources failed or returned silence: $lastFailureReason$shizukuNote")
            AsrSessionManager.setStatusMessage(
                if (shizukuNote.isNotEmpty()) "Shizuku err: ${ShizukuAudioManager.lastError}"
                else "Call audio blocked by Android (RMS 0.000). Start Shizuku for earpiece & speaker capture."
            )
            AsrSessionManager.setEarpieceWarning(
                if (shizukuNote.isNotEmpty()) "Shizuku downlink error: ${ShizukuAudioManager.lastError}"
                else "Android muted the mic during this call. Start Shizuku via Wireless Debugging and grant permission in Tab 5 for earpiece & speaker transcription."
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
        preRoll: ArrayDeque<FloatArray>,
        sourceLabel: String
    ): Int {
        val nextTrailing = if (rms >= SILENCE_RMS_THRESHOLD) {
            // Flush 300ms pre-roll on speech onset so leading consonants are preserved.
            if (trailingSilentRemaining == 0 && preRoll.isNotEmpty()) {
                while (preRoll.isNotEmpty()) {
                    val prev = preRoll.removeFirst()
                    val res = outChannel.trySend(prev)
                    if (res.isSuccess) chunksSent++
                }
            }
            val conditioned = applyPeakSafeMicGain(samples, rms)
            val res = outChannel.trySend(conditioned)
            if (res.isSuccess) chunksSent++
            TRAILING_SILENT_CHUNKS
        } else if (trailingSilentRemaining > 0) {
            val res = outChannel.trySend(samples)
            if (res.isSuccess) chunksSent++
            trailingSilentRemaining - 1
        } else {
            if (preRoll.size >= PRE_ROLL_CHUNKS) {
                preRoll.removeFirst()
            }
            preRoll.addLast(samples)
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
     * Gentle peak-safe boost for quiet mic self-test PCM (avoids hard clipping and gain pumping).
     */
    private fun applyPeakSafeMicGain(samples: FloatArray, rms: Float): FloatArray {
        if (rms <= ZERO_SIGNAL_RMS_EPSILON || rms >= TARGET_MIC_RMS) return samples
        var peak = 0f
        for (s in samples) {
            val a = kotlin.math.abs(s)
            if (a > peak) peak = a
        }
        val desiredGain = (TARGET_MIC_RMS / rms).coerceIn(1.0f, MAX_MIC_GAIN)
        val peakSafeGain = if (peak > 0.0001f) (MAX_PEAK_AFTER_GAIN / peak) else desiredGain
        val gain = minOf(desiredGain, peakSafeGain)
        if (gain <= 1.05f) return samples
        return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-0.98f, 0.98f) }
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
