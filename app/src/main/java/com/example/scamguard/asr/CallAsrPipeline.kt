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
        private const val TARGET_MIC_RMS = 0.05f
        private const val MAX_MIC_GAIN = 3.5f
        private const val MAX_PEAK_AFTER_GAIN = 0.85f
        private const val PRE_ROLL_CHUNKS = 3 // 300 ms pre-roll so word onsets ("H", "S", "F") are never clipped
        private const val ZERO_SIGNAL_RMS_EPSILON = 0.0001f
        private const val MAX_INITIAL_ZERO_CHUNKS = 20 // ~2.0 s of pure digital silence -> try next source
        private const val TRAILING_SILENT_CHUNKS = 14 // ~1.4 s trailing silence for 1.2 s endpointing
        private const val CHANNEL_CAPACITY = 80 // 8.0 s buffer so zero audio is lost during dynamic LID + CTC load
        // Strict 2-language pair warm routing (Whisper Base LID -> EN+ML OR EN+HI only)
        private const val MIN_LID_SEGMENT_SAMPLES = 14400 // 0.9 s — skip LID on tiny "Hello"/"Ok" replies
        private const val EARLY_LID_TRIGGER_SAMPLES = 24000 // 1.5 s — fast switch, no 3-way ML/HI conflict!
        private const val MAX_LID_WINDOW_SAMPLES = 32000 // Cap LID to most recent 2.0 s (~390 ms inference)
        private const val SILENT_CHUNKS_BEFORE_PREWARM = 10 // ~1.0 s quiet pause before warming next model
        private const val LOW_RAM_THRESHOLD_BYTES = 450L * 1024L * 1024L // < 450 MB free -> strict 1-model fallback (avoids 4.3 s Whisper reload at ~700 MB!)
        private const val PREWARM_MIN_AVAIL_MEM_BYTES = 900L * 1024L * 1024L // Safely warm 2nd pair model while >= 900 MB free
        // Smooth peak-safe downlink normalization ONLY for truly quiet cellular VOICE_DOWNLINK
        // (never pumps or clips already-loud callers >= 0.048 RMS).
        private const val DOWNLINK_MIN_BOOST_RMS = 0.006f
        private const val DOWNLINK_BYPASS_RMS = 0.048f
        private const val DOWNLINK_TARGET_RMS = 0.055f
        private const val DOWNLINK_MAX_GAIN = 2.5f
        private const val DOWNLINK_MAX_PEAK = 0.85f
        // Energy-gated safety net if TEN VAD under-triggers on soft/codec-filtered speech
        private const val FALLBACK_SPEECH_RMS = 0.014f // Post-boost active speech (far above 0.00024 floor)
        private const val FALLBACK_PRE_ROLL_CHUNKS = 2 // 200 ms onset preservation
        private const val FALLBACK_MIN_SAMPLES = 6400 // 0.4 s
        private const val FALLBACK_MAX_SAMPLES = 96000 // 6.0 s max flush (matches TEN VAD)
        private const val FALLBACK_SILENCE_CHUNKS = 5 // 0.5 s pause flush
        private val WORD_TOKEN_REGEX = Regex("[a-z]+")
        private val WEIRD_EN_CLUSTER_REGEX = Regex("(aa|ii|uu|hh|kk|jj|vv|ww|xx|ksh|shh|tsg|^ng|sng|tzh|zgh)")
        // Strictly general English grammar/function words & basic numbers (no bank/scam-specific terms)
        // so Manglish/Hinglish sentences with loanwords ("bank", "account", "block") still route to ML/HI.
        private val CORE_ENGLISH_WORDS = setOf(
            "a", "an", "the", "of", "to", "in", "on", "at", "for", "from", "with", "by", "as",
            "is", "am", "are", "was", "were", "be", "been", "being",
            "have", "has", "had", "do", "does", "did",
            "will", "would", "can", "could", "should", "may", "might", "must",
            "i", "me", "my", "mine", "you", "your", "yours", "we", "us", "our", "ours",
            "he", "him", "his", "she", "her", "it", "its", "they", "them", "their",
            "this", "that", "these", "those", "and", "or", "but", "if", "so", "than", "then",
            "not", "no", "yes", "ok", "okay", "please", "thank", "thanks", "hello", "hi", "hey",
            "good", "how", "what", "when", "where", "why", "who", "which", "here", "there",
            "just", "now", "out", "up", "down", "all", "any", "some", "very", "more", "most",
            "also", "only", "still", "into", "over", "after", "before", "about", "because",
            "right", "today", "tomorrow", "again", "both", "each", "much", "many",
            "read", "send", "sent", "give", "take", "get", "got", "know", "mean", "tell", "said",
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
            "hundred", "thousand", "million"
        )
    }

    private val appContext = context.applicationContext
    private val languageDetector = SpokenLanguageDetector(appContext)
    private val manualRedetectRequested = AtomicBoolean(false)
    private val lifecycleMutex = Mutex()
    private val running = AtomicBoolean(false)
    private val selfTestActive = AtomicBoolean(false)

    @Volatile
    var activeTier: CaptureTier? = null
        private set

    private var activeCallId: String = ""
    private var captureJob: Job? = null
    private var decodeJob: Job? = null
    private var lidPreloadJob: Job? = null
    private var audioChannel: Channel<FloatArray>? = null
    private var usedShizuku: Boolean = false
    private var chunksSent: Int = 0
    private var chunksGated: Int = 0
    @Volatile
    private var lastRawDownlinkRms: Float = 0f
    @Volatile
    private var lastDownlinkGain: Float = 1.0f

    fun isRunning(): Boolean = running.get()

    fun isSelfTestActive(): Boolean = running.get() && selfTestActive.get()

    /**
     * Triggers an immediate mid-call language re-check on the caller's latest buffered speech.
     */
    fun requestLanguageRedetect() {
        if (running.get() && !selfTestActive.get()) {
            manualRedetectRequested.set(true)
            Log.i(TAG, "Manual mid-call language re-detect requested")
        }
    }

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
        val preload = lidPreloadJob
        val ch = audioChannel
        val shizukuWasUsed = usedShizuku

        captureJob = null
        decodeJob = null
        lidPreloadJob = null
        audioChannel = null
        usedShizuku = false
        activeTier = null

        cap?.cancel()
        preload?.cancel()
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
                languageLabel = "Warming Auto…"
            )
            engineLabel = "Warm Auto LID + CTC"
            Log.i(TAG, "Per-utterance warm multi-language routing enabled (EN/ML/HI + TEN VAD + Whisper Base LID)")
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
        val preload = lidPreloadJob
        val ch = audioChannel
        val shizukuWasUsed = usedShizuku

        captureJob = null
        decodeJob = null
        lidPreloadJob = null
        audioChannel = null
        usedShizuku = false
        activeTier = null

        if (!wasRunning && cap == null && dec == null && preload == null) {
            asrEngine.release()
            return
        }

        cap?.cancel()
        preload?.cancel()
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
        try {
            preload?.join()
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
     * **Per-Utterance Warm Routing** (zero model substitutions, zero mid-call lock-in):
     *
     * 1. Keeps 1 shared **TEN VAD** instance running for the entire call to segment every
     *    natural spoken utterance on pauses (`0.35 s` silence, max `4.5 s`).
     * 2. Keeps **Whisper Base LID** warm in RAM (under normal free memory) so classifying
     *    each utterance takes **~300–600 ms** instead of ~2 s disk reloads.
     * 3. Keeps **EN / ML / HI** CTC recognizers in a **RAM-aware LRU cache** (`allowCache`)
     *    so switching back and forth (`EN -> ML -> EN -> HI`) takes **0 ms** after first load!
     * 4. For very short replies (`< 0.9 s` like *"Hello"*, *"Ok"*, *"അതെ"*), skips LID and
     *    decodes instantly using `lastValidLanguage` so short interjections never hijack the call.
     * 5. When Whisper returns an out-of-set code (e.g., `"ja"` on mixed Manglish), **holds
     *    `lastValidLanguage`** instead of snapping back to English.
     * 6. Releases **100%** of native models immediately when the call disconnects.
     */
    private suspend fun runDynamicLidThenDecode(
        callId: String,
        channel: Channel<FloatArray>
    ) {
        manualRedetectRequested.set(false)
        val availBytes = asrEngine.getAvailableMemoryBytes()
        val warmMultiModel = availBytes >= LOW_RAM_THRESHOLD_BYTES
        Log.i(
            TAG,
            "Starting per-utterance router: availMem=${availBytes / (1024L * 1024L)}MB warmMultiModel=$warmMultiModel"
        )

        val vadOk = asrEngine.ensureVadInitialized()
        if (!vadOk) {
            Log.w(TAG, "Shared TEN VAD unavailable; falling back to preferred language single-model mode")
            val fallbackLang = AsrLanguage.getSelected(appContext)
            asrEngine.initialize(overrideLanguage = fallbackLang, useCache = false)
            for (samples in channel) {
                asrEngine.feedAudio(callId, samples)?.let { nlpConsumer.onTranscriptReady(it) }
            }
            return
        }

        // Automatic per-call 2-language pair locking:
        // - Load EN FastConformer FIRST (~2.3 s) so English-first / English-only calls transcribe immediately!
        // - Preload Whisper Base LID asynchronously in the background right after EN is ready (eliminates
        //   the previous ~4 s startup blind spot before decoding even began).
        // - Starts OPEN: caller may speak English only, or begin in English, Malayalam, OR Hindi!
        // - First confirmed Indic language locks THIS call only:
        //     * Malayalam -> EN + ML (Hindi NEVER loaded/selected for rest of call)
        //     * Hindi     -> EN + HI (Malayalam NEVER loaded/selected for rest of call)
        // - Next call resets automatically back to OPEN.
        var lockedPair: CallLanguagePair? = null
        var lastValidLang = AsrLanguage.ENGLISH
        var hasLockedValidLang = false
        val lidWarmReady = AtomicBoolean(false)
        val lidPreloadDone = AtomicBoolean(!warmMultiModel)
        asrEngine.ensureLanguageLoaded(lastValidLang, allowCache = warmMultiModel)
        Log.i(TAG, "Call started in OPEN auto-pair mode (EN live immediately; Whisper Base LID warming asynchronously)")

        if (warmMultiModel) {
            lidPreloadJob?.cancel()
            lidPreloadJob = scope.launch(Dispatchers.Default) {
                try {
                    val ok = languageDetector.preload()
                    lidWarmReady.set(ok)
                    if (ok) {
                        Log.i(TAG, "Async Whisper Base LID ready for live pair detection")
                    }
                } finally {
                    lidPreloadDone.set(true)
                }
            }
        }

        val tierText = activeTier?.displayLabel ?: "Active"
        AsrSessionManager.setLanguageState(
            isAutoMode = true,
            isDetecting = false,
            languageCode = lastValidLang.code,
            languageLabel = if (warmMultiModel) "[EN+?] English (LID warming…)" else "[EN+?] English"
        )
        AsrSessionManager.setStatusMessage("${asrEngine.getActiveEngineLabel()} • $tierText")

        var earlyLidDoneForUtterance = false
        var earlyRawIso = ""
        var pendingPairConfirm = false
        var pendingIndicToEnConfirm = false
        var consecutiveEnInLockedPair = 0
        var consecutiveSilentChunks = 0
        var allPrewarmed = false
        var lastPartialEmitMs = 0L

        // Energy-gated fallback buffers (used ONLY when TEN VAD stays silent on audible speech)
        val fallbackPreRoll = ArrayDeque<FloatArray>(FALLBACK_PRE_ROLL_CHUNKS)
        val fallbackSpeech = ArrayList<Float>(FALLBACK_MAX_SAMPLES)
        var fallbackSilentChunks = 0

        for (samples in channel) {
            val chunkRms = computeRms(samples)
            val (vadSegments, _) = asrEngine.pushAudioAndDrainSegments(
                callId = callId,
                samples = samples,
                partialLanguage = null
            )

            val vadActive = vadSegments.isNotEmpty() || asrEngine.isCurrentlyInSpeech()
            val segments: List<FloatArray>
            if (vadActive) {
                // TEN VAD owns this speech — clear fallback buffer so nothing is ever decoded twice.
                fallbackSpeech.clear()
                fallbackPreRoll.clear()
                fallbackSilentChunks = 0
                segments = vadSegments
            } else {
                // TEN VAD reported silence: guard against quiet/filtered cellular speech being dropped.
                if (chunkRms >= FALLBACK_SPEECH_RMS) {
                    if (fallbackSpeech.isEmpty() && fallbackPreRoll.isNotEmpty()) {
                        while (fallbackPreRoll.isNotEmpty()) {
                            val pre = fallbackPreRoll.removeFirst()
                            for (v in pre) fallbackSpeech.add(v)
                        }
                    }
                    for (v in samples) {
                        if (fallbackSpeech.size < FALLBACK_MAX_SAMPLES) {
                            fallbackSpeech.add(v)
                        }
                    }
                    fallbackSilentChunks = 0
                } else if (fallbackSpeech.isNotEmpty()) {
                    fallbackSilentChunks++
                    for (v in samples) {
                        if (fallbackSpeech.size < FALLBACK_MAX_SAMPLES) {
                            fallbackSpeech.add(v)
                        }
                    }
                } else {
                    if (fallbackPreRoll.size >= FALLBACK_PRE_ROLL_CHUNKS) {
                        fallbackPreRoll.removeFirst()
                    }
                    fallbackPreRoll.addLast(samples)
                }

                val shouldFlushFallback = fallbackSpeech.isNotEmpty() && (
                    fallbackSpeech.size >= FALLBACK_MAX_SAMPLES ||
                        (fallbackSilentChunks >= FALLBACK_SILENCE_CHUNKS && fallbackSpeech.size >= FALLBACK_MIN_SAMPLES)
                    )
                if (shouldFlushFallback) {
                    val flushed = fallbackSpeech.toFloatArray()
                    fallbackSpeech.clear()
                    fallbackPreRoll.clear()
                    fallbackSilentChunks = 0
                    Log.w(TAG, "TEN VAD silent on audible speech (rms=${"%.4f".format(chunkRms)}); flushing ${flushed.size} fallback samples")
                    segments = listOf(flushed)
                } else {
                    segments = emptyList()
                }
            }

            // 1. Mid-sentence: run EARLY Whisper Base LID at ~1.5 s (only once async preload is ready!)
            if (segments.isEmpty()) {
                if (asrEngine.isCurrentlyInSpeech()) {
                    consecutiveSilentChunks = 0
                    val isLidReadyNow = lidWarmReady.get()
                    val earlyAudio = if (!earlyLidDoneForUtterance && isLidReadyNow) {
                        asrEngine.getPendingSpeechForEarlyLid(EARLY_LID_TRIGGER_SAMPLES)
                    } else {
                        null
                    }
                    if (earlyAudio != null) {
                        earlyLidDoneForUtterance = true
                        val pairTag = lockedPair?.displayLabel ?: "EN+?"
                        AsrSessionManager.setLanguageState(
                            isAutoMode = true,
                            isDetecting = true,
                            languageCode = lastValidLang.code,
                            languageLabel = "[$pairTag] Checking…"
                        )
                        val availForEarly = asrEngine.getAvailableMemoryBytes()
                        val canCache = availForEarly >= LOW_RAM_THRESHOLD_BYTES
                        val detection = if (lidWarmReady.get() && canCache) {
                            languageDetector.detectWarm(earlyAudio, lockedPair, SAMPLE_RATE)
                        } else {
                            if (!canCache) {
                                Log.w(TAG, "Low RAM (${availForEarly / (1024L * 1024L)}MB < 450MB); using detectAndRelease for early LID")
                                languageDetector.release()
                                lidWarmReady.set(false)
                            }
                            languageDetector.detectAndRelease(earlyAudio, lockedPair, SAMPLE_RATE)
                        }
                        val mapped = detection?.mappedLanguage
                        val rawEarly = detection?.rawIsoCode?.lowercase().orEmpty()
                        earlyRawIso = rawEarly
                        val statusLabel: String
                        if (mapped != null) {
                            // Never lock or flip from ENGLISH -> Indic on a noisy 1.5 s early clip
                            // (Indian-accented English frequently triggers early "te"/"ml"/"hi" blips!).
                            // Never flip from Indic -> ENGLISH on a 1.5 s early clip either
                            // (Manglish callers drop English phrases like "six digit OTP" inside Malayalam!).
                            if (mapped != AsrLanguage.ENGLISH && (lockedPair == null || lastValidLang == AsrLanguage.ENGLISH)) {
                                pendingPairConfirm = true
                                pendingIndicToEnConfirm = false
                                statusLabel = if (lockedPair == null) {
                                    "[EN+?] Confirming ${mapped.displayName} ($rawEarly)…"
                                } else {
                                    "[${lockedPair.displayLabel}] Confirming ${mapped.displayName} ($rawEarly)…"
                                }
                                Log.i(TAG, "Tentative early ${mapped.code} (raw=\"$rawEarly\"); deferring switch to endpoint EN check")
                            } else if (mapped == AsrLanguage.ENGLISH && lastValidLang != AsrLanguage.ENGLISH) {
                                pendingPairConfirm = false
                                pendingIndicToEnConfirm = true
                                val tag = lockedPair?.displayLabel ?: "EN+?"
                                statusLabel = "[$tag] ${lastValidLang.displayName} (checking en…)"
                                Log.i(TAG, "Tentative early EN while in ${lastValidLang.code}; deferring to endpoint (Manglish guard)")
                            } else {
                                pendingPairConfirm = false
                                pendingIndicToEnConfirm = false
                                if (mapped != AsrLanguage.ENGLISH) {
                                    consecutiveEnInLockedPair = 0
                                }
                                if (hasLockedValidLang && mapped != lastValidLang) {
                                    Log.i(TAG, "Early switch [${lockedPair?.displayLabel ?: "OPEN"}]: ${lastValidLang.code} -> ${mapped.code} (raw=\"$rawEarly\", ${detection.latencyMs} ms)")
                                }
                                lastValidLang = mapped
                                hasLockedValidLang = true
                                val tag = lockedPair?.displayLabel ?: "EN+?"
                                statusLabel = "[$tag] ${mapped.displayName} ($rawEarly)"
                            }
                        } else {
                            pendingPairConfirm = false
                            pendingIndicToEnConfirm = false
                            val tag = lockedPair?.displayLabel ?: "EN+?"
                            statusLabel = if (rawEarly.isNotEmpty()) {
                                "[$tag] ${lastValidLang.displayName} (held $rawEarly)"
                            } else {
                                "[$tag] ${lastValidLang.displayName}"
                            }
                            Log.i(TAG, "Early LID [$tag] holding ${lastValidLang.code} (raw=\"$rawEarly\")")
                        }
                        val resolved = asrEngine.ensureLanguageLoaded(lastValidLang, allowCache = canCache)
                        lastValidLang = resolved
                        AsrSessionManager.setLanguageState(
                            isAutoMode = true,
                            isDetecting = false,
                            languageCode = resolved.code,
                            languageLabel = statusLabel
                        )
                        AsrSessionManager.setStatusMessage("${asrEngine.getActiveEngineLabel()} • $tierText")
                        if (!pendingPairConfirm) {
                            asrEngine.emitLivePartial(callId, resolved)?.let {
                                lastPartialEmitMs = System.nanoTime() / 1_000_000L
                                nlpConsumer.onTranscriptReady(it)
                            }
                        }
                    } else if (earlyLidDoneForUtterance || !isLidReadyNow) {
                        val nowMs = System.nanoTime() / 1_000_000L
                        if ((nowMs - lastPartialEmitMs) >= 900L) {
                            asrEngine.emitLivePartial(callId, lastValidLang)?.let {
                                lastPartialEmitMs = nowMs
                                nlpConsumer.onTranscriptReady(it)
                            }
                        }
                    }
                } else if (fallbackSpeech.isEmpty()) {
                    consecutiveSilentChunks++
                    // 2. Once the pair IS locked, silently pre-warm ONLY the 2nd language (EN<->ML or EN<->HI).
                    val currentPair = lockedPair
                    if (currentPair != null && !allPrewarmed && warmMultiModel &&
                        consecutiveSilentChunks >= SILENT_CHUNKS_BEFORE_PREWARM
                    ) {
                        val allowed = listOf(AsrLanguage.ENGLISH, currentPair.secondaryLang)
                        val warmed = asrEngine.prewarmNextLanguageIfSafe(
                            minAvailBytes = PREWARM_MIN_AVAIL_MEM_BYTES,
                            allowedLanguages = allowed
                        )
                        if (warmed == null) {
                            allPrewarmed = true
                        } else {
                            consecutiveSilentChunks = 0
                        }
                    }
                }
                continue
            }

            // 3. Segment finalized by TEN VAD (or energy fallback): run LID once ready, skip duplicate early LID.
            for (segSamples in segments) {
                val forceLid = manualRedetectRequested.getAndSet(false)
                val needsConfirm = pendingPairConfirm || pendingIndicToEnConfirm
                val skipDuplicateLid = earlyLidDoneForUtterance && !forceLid && !needsConfirm
                val priorEarlyRaw = earlyRawIso
                earlyLidDoneForUtterance = false
                earlyRawIso = ""
                pendingPairConfirm = false
                pendingIndicToEnConfirm = false
                consecutiveSilentChunks = 0

                // Never lock out LID permanently after a transient RAM dip!
                val lidReadyForSeg = lidWarmReady.get() || (lidPreloadDone.get() && languageDetector.isModelAvailable())
                val shouldRunLid = lidReadyForSeg && !skipDuplicateLid &&
                    (forceLid || needsConfirm || segSamples.size >= MIN_LID_SEGMENT_SAMPLES)

                val chosenLang: AsrLanguage
                val statusLabel: String
                var preDecodedEnglishText: String? = null
                var preDecodedEnglishMs = 0L

                if (shouldRunLid) {
                    val lidCap = if (needsConfirm) 48000 else MAX_LID_WINDOW_SAMPLES
                    val lidInput = if (segSamples.size > lidCap) {
                        segSamples.copyOfRange(segSamples.size - lidCap, segSamples.size)
                    } else {
                        segSamples
                    }

                    val tagBefore = lockedPair?.displayLabel ?: "EN+?"
                    AsrSessionManager.setLanguageState(
                        isAutoMode = true,
                        isDetecting = true,
                        languageCode = lastValidLang.code,
                        languageLabel = if (needsConfirm) "[$tagBefore] Confirming…" else "[$tagBefore] Checking…"
                    )
                    val availForEnd = asrEngine.getAvailableMemoryBytes()
                    val canCacheForLid = availForEnd >= LOW_RAM_THRESHOLD_BYTES
                    val detection = if (lidWarmReady.get() && canCacheForLid) {
                        languageDetector.detectWarm(lidInput, lockedPair, SAMPLE_RATE)
                    } else {
                        if (!canCacheForLid) {
                            Log.w(TAG, "Low RAM (${availForEnd / (1024L * 1024L)}MB < 450MB); using detectAndRelease at endpoint")
                            languageDetector.release()
                            lidWarmReady.set(false)
                        }
                        languageDetector.detectAndRelease(lidInput, lockedPair, SAMPLE_RATE)
                    }

                    val mapped = detection?.mappedLanguage
                    val rawEnd = detection?.rawIsoCode?.lowercase().orEmpty()
                    if (mapped != null) {
                        // When Whisper Base agrees on Indic at BOTH 1.5 s early AND full endpoint
                        // (e.g. ml+ml or te+ml or hi+hi), do NOT let hallucinated Manglish words like
                        // "Oa charmy and America. I know that call in Li is a specious ok transaction on"
                        // fool the loose EN guard — require overwhelmingly pure English (>=70%) to override!
                        val hasWhisperIndicConsensus = (
                            (rawEnd == "ml" && priorEarlyRaw in setOf("ml", "ta", "te", "kn")) ||
                                (rawEnd == "hi" && priorEarlyRaw in setOf("hi", "ur"))
                            )

                        // Fast (~150 ms) EN plausibility guard before switching from ENGLISH -> Indic or locking pair:
                        // stops Indian-accented English ("te"/"ml" blips) from ever triggering Malayalam/Hindi!
                        var rejectedFalseIndic = false
                        if (mapped != AsrLanguage.ENGLISH &&
                            (lockedPair == null || lastValidLang == AsrLanguage.ENGLISH) &&
                            asrEngine.isLanguageCached(AsrLanguage.ENGLISH)
                        ) {
                            val checkStartNs = System.nanoTime()
                            val enCandidate = asrEngine.previewDecodeOnly(AsrLanguage.ENGLISH, segSamples)
                            val checkMs = (System.nanoTime() - checkStartNs) / 1_000_000L
                            val blockSwitch = if (enCandidate == null) {
                                false
                            } else if (hasWhisperIndicConsensus) {
                                isOverwhelminglyEnglish(enCandidate)
                            } else {
                                isClearlyEnglish(enCandidate)
                            }
                            if (enCandidate != null && blockSwitch) {
                                rejectedFalseIndic = true
                                preDecodedEnglishText = enCandidate
                                preDecodedEnglishMs = checkMs
                                Log.i(
                                    TAG,
                                    "Rejected false Indic switch (raw=\"$rawEnd\", early=\"$priorEarlyRaw\", consensus=$hasWhisperIndicConsensus, ${checkMs} ms) — clearly English: \"$enCandidate\""
                                )
                            } else {
                                Log.i(
                                    TAG,
                                    "EN sanity check passed switch to ${mapped.code} (raw=\"$rawEnd\", early=\"$priorEarlyRaw\", consensus=$hasWhisperIndicConsensus, en=\"${enCandidate.orEmpty()}\")"
                                )
                            }
                        }

                        // Fast (~150 ms) Manglish/Hinglish guard before switching Indic -> ENGLISH:
                        // IndicConformer (ML) handles Manglish English words ("UPI", "KYC", "OTP") accurately,
                        // whereas NeMo EN destroys Malayalam words. Only switch back to EN on clearly pure English!
                        var rejectedFalseEnglish = false
                        if (mapped == AsrLanguage.ENGLISH &&
                            lastValidLang != AsrLanguage.ENGLISH &&
                            asrEngine.isLanguageCached(AsrLanguage.ENGLISH)
                        ) {
                            val checkStartNs = System.nanoTime()
                            val enCandidate = asrEngine.previewDecodeOnly(AsrLanguage.ENGLISH, segSamples)
                            val checkMs = (System.nanoTime() - checkStartNs) / 1_000_000L
                            val strongEn = enCandidate != null && isStrictlyEnglish(enCandidate)
                            val overwhelmingEn = enCandidate != null && isOverwhelminglyEnglish(enCandidate)
                            if (strongEn) {
                                consecutiveEnInLockedPair++
                                if (overwhelmingEn || consecutiveEnInLockedPair >= 2) {
                                    preDecodedEnglishText = enCandidate
                                    preDecodedEnglishMs = checkMs
                                    Log.i(
                                        TAG,
                                        "Confirmed Indic->EN switch (streak=$consecutiveEnInLockedPair, overwhelming=$overwhelmingEn, ${checkMs} ms): \"$enCandidate\""
                                    )
                                } else {
                                    rejectedFalseEnglish = true
                                    Log.i(
                                        TAG,
                                        "Held ${lastValidLang.code} (1st EN utterance, awaiting confirmation for Manglish safety): \"$enCandidate\""
                                    )
                                }
                            } else {
                                consecutiveEnInLockedPair = 0
                                rejectedFalseEnglish = true
                                Log.i(
                                    TAG,
                                    "Rejected false Indic->EN switch (Manglish/mixed, ${checkMs} ms) — keeping ${lastValidLang.code}: \"${enCandidate.orEmpty()}\""
                                )
                            }
                        }

                        if (rejectedFalseIndic) {
                            consecutiveEnInLockedPair = 0
                            lastValidLang = AsrLanguage.ENGLISH
                            hasLockedValidLang = true
                            chosenLang = AsrLanguage.ENGLISH
                            val tagKeep = lockedPair?.displayLabel ?: "EN+?"
                            statusLabel = "[$tagKeep] English (guarded $rawEnd)"
                        } else if (rejectedFalseEnglish) {
                            chosenLang = lastValidLang
                            val tagKeep = lockedPair?.displayLabel ?: "EN+?"
                            statusLabel = "[$tagKeep] ${lastValidLang.displayName} (kept Manglish)"
                        } else {
                            if (mapped != AsrLanguage.ENGLISH) {
                                consecutiveEnInLockedPair = 0
                            }
                            // Lock the call pair on the very first confirmed Indic utterance!
                            if (lockedPair == null && mapped != AsrLanguage.ENGLISH) {
                                val canLockHindi = mapped != AsrLanguage.HINDI || needsConfirm || segSamples.size >= 24000
                                if (canLockHindi) {
                                    lockedPair = if (mapped == AsrLanguage.MALAYALAM) {
                                        CallLanguagePair.EN_ML
                                    } else {
                                        CallLanguagePair.EN_HI
                                    }
                                    allPrewarmed = false
                                    Log.i(TAG, "LOCKED call pair to ${lockedPair!!.displayLabel} (raw=\"$rawEnd\", confirmed=$needsConfirm)")
                                } else {
                                    Log.i(TAG, "OPEN mode: skipped short unconfirmed HI ($rawEnd, ${segSamples.size} samples)")
                                }
                            }

                            val allowUseMapped = lockedPair != null || mapped != AsrLanguage.HINDI
                            if (allowUseMapped) {
                                if (hasLockedValidLang && mapped != lastValidLang) {
                                    Log.i(TAG, "Switch [${lockedPair?.displayLabel ?: "OPEN"}]: ${lastValidLang.code} -> ${mapped.code} (raw=\"$rawEnd\", ${detection.latencyMs} ms)")
                                }
                                lastValidLang = mapped
                                hasLockedValidLang = true
                                chosenLang = mapped
                                val tagAfter = lockedPair?.displayLabel ?: "EN+?"
                                statusLabel = "[$tagAfter] ${mapped.displayName} ($rawEnd)"
                            } else {
                                chosenLang = lastValidLang
                                statusLabel = "[EN+?] ${lastValidLang.displayName} (skipped short $rawEnd)"
                            }
                        }
                    } else {
                        chosenLang = lastValidLang
                        val tag = lockedPair?.displayLabel ?: "EN+?"
                        statusLabel = if (rawEnd.isNotEmpty()) {
                            "[$tag] ${lastValidLang.displayName} (held $rawEnd)"
                        } else {
                            "[$tag] ${lastValidLang.displayName}"
                        }
                        Log.i(TAG, "Holding [$tag] ${lastValidLang.code} (raw=\"$rawEnd\")")
                    }
                } else {
                    chosenLang = lastValidLang
                    val tag = lockedPair?.displayLabel ?: "EN+?"
                    statusLabel = if (!lidReadyForSeg && warmMultiModel) {
                        "[$tag] ${lastValidLang.displayName} (LID warming…)"
                    } else {
                        "[$tag] ${lastValidLang.displayName}"
                    }
                }

                val canCache = asrEngine.getAvailableMemoryBytes() >= LOW_RAM_THRESHOLD_BYTES
                val resolvedLang = asrEngine.ensureLanguageLoaded(chosenLang, allowCache = canCache)
                lastValidLang = resolvedLang

                AsrSessionManager.setLanguageState(
                    isAutoMode = true,
                    isDetecting = false,
                    languageCode = resolvedLang.code,
                    languageLabel = statusLabel
                )
                AsrSessionManager.setStatusMessage("${asrEngine.getActiveEngineLabel()} • $tierText")

                val chunk = if (preDecodedEnglishText != null && resolvedLang == AsrLanguage.ENGLISH) {
                    asrEngine.commitPreDecodedSegment(
                        callId = callId,
                        language = AsrLanguage.ENGLISH,
                        text = preDecodedEnglishText,
                        decodeMs = preDecodedEnglishMs
                    )
                } else {
                    asrEngine.decodeAndCommitSegment(
                        callId = callId,
                        language = resolvedLang,
                        samples = segSamples,
                        allowCache = canCache
                    )
                }
                if (chunk != null) {
                    nlpConsumer.onTranscriptReady(chunk)
                }
            }
        }
    }

    private suspend fun runPfdReadLoop(
        pfd: ParcelFileDescriptor,
        outChannel: Channel<FloatArray>
    ) {
        val byteBuffer = ByteArray(CHUNK_BYTES)
        var chunkCount = 0
        var smoothedGain = 1.0f

        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            while (currentCoroutineContext().isActive && running.get()) {
                val bytesRead = readExactChunk(input, byteBuffer)
                if (bytesRead <= 0) {
                    Log.w(TAG, "Shizuku PFD read ended (bytesRead=$bytesRead)")
                    break
                }

                val sampleCount = bytesRead / 2
                if (sampleCount == 0) continue

                val rawFloats = pcm16LeToFloatArray(byteBuffer, sampleCount)
                val rawRms = computeRms(rawFloats)
                lastRawDownlinkRms = rawRms

                // Smooth peak-safe gain boost ONLY on audible speech (never boosts 0.00024 line silence).
                val (floats, appliedGain, outRms) = applySmoothDownlinkGain(rawFloats, rawRms, smoothedGain)
                smoothedGain = appliedGain
                lastDownlinkGain = appliedGain
                chunkCount++

                if (chunkCount % 20 == 1) {
                    Log.d(
                        TAG,
                        "Audio [SHIZUKU] chunk #$chunkCount rawRms=${"%.5f".format(rawRms)} outRms=${"%.5f".format(outRms)} " +
                            "gain=${"%.2f".format(appliedGain)}x vad=${asrEngine.isLastVadSpeechDetected()} " +
                            "pending=${asrEngine.getPendingSpeechSamplesCount()} sent=$chunksSent"
                    )
                }

                // Stream smoothed VOICE_DOWNLINK continuously with zero AGC pumping and zero onset chopping!
                val res = outChannel.trySend(floats)
                if (res.isSuccess) chunksSent++
                AsrSessionManager.updateTelemetry(
                    audioSourceLabel = "SHIZUKU",
                    rms = outRms,
                    chunksSent = chunksSent,
                    chunksGated = chunksGated
                )
            }
        }
    }

    /**
     * General English plausibility check used to block false `EN -> ML/HI` switches caused by
     * Indian-accented English tripping Whisper Base's 1.5 s language head (`"te"`, `"ml"`).
     * Relies strictly on general English function words & orthography (no domain/scam words)
     * so Manglish/Hinglish sentences containing loanwords still switch cleanly.
     */
    private fun isClearlyEnglish(text: String): Boolean {
        val tokens = WORD_TOKEN_REGEX.findAll(text.lowercase()).map { it.value }.toList()
        if (tokens.isEmpty()) return false
        var coreHits = 0
        val uniqueCore = HashSet<String>()
        var weirdCount = 0
        for (tok in tokens) {
            if (tok in CORE_ENGLISH_WORDS) {
                coreHits++
                uniqueCore.add(tok)
            } else if (tok.length >= 4 && WEIRD_EN_CLUSTER_REGEX.containsMatchIn(tok)) {
                weirdCount++
            }
        }
        if (weirdCount > 0 && weirdCount.toFloat() / tokens.size >= 0.15f) {
            return false
        }
        val ratio = coreHits.toFloat() / tokens.size
        return when {
            tokens.size <= 2 -> coreHits >= 1 && ratio >= 0.50f && weirdCount == 0
            tokens.size <= 5 -> coreHits >= 2 && ratio >= 0.40f && weirdCount == 0
            else -> uniqueCore.size >= 3 && ratio >= 0.28f && weirdCount == 0
        }
    }

    /**
     * Stricter English gate used before switching AWAY from an active Malayalam/Hindi call
     * back to English — prevents Manglish sentences ("ending in seven four eight two...
     * Account block aavathe irikkanam") from kicking out IndicConformer (ML).
     */
    private fun isStrictlyEnglish(text: String): Boolean {
        val tokens = WORD_TOKEN_REGEX.findAll(text.lowercase()).map { it.value }.toList()
        if (tokens.size < 4) return false
        var coreHits = 0
        val uniqueCore = HashSet<String>()
        var weirdCount = 0
        for (tok in tokens) {
            if (tok in CORE_ENGLISH_WORDS) {
                coreHits++
                uniqueCore.add(tok)
            } else if (tok.length >= 4 && WEIRD_EN_CLUSTER_REGEX.containsMatchIn(tok)) {
                weirdCount++
            }
        }
        val ratio = coreHits.toFloat() / tokens.size
        return weirdCount == 0 && uniqueCore.size >= 4 && ratio >= 0.55f
    }

    /**
     * Allows an immediate 1-utterance switch from Indic -> English only for unmistakably pure
     * English sentences (e.g., "we have just sent to your phone" or "how are you doing today").
     */
    private fun isOverwhelminglyEnglish(text: String): Boolean {
        val tokens = WORD_TOKEN_REGEX.findAll(text.lowercase()).map { it.value }.toList()
        if (tokens.size < 5) return false
        var coreHits = 0
        val uniqueCore = HashSet<String>()
        var weirdCount = 0
        for (tok in tokens) {
            if (tok in CORE_ENGLISH_WORDS) {
                coreHits++
                uniqueCore.add(tok)
            } else if (tok.length >= 4 && WEIRD_EN_CLUSTER_REGEX.containsMatchIn(tok)) {
                weirdCount++
            }
        }
        val ratio = coreHits.toFloat() / tokens.size
        return weirdCount == 0 && uniqueCore.size >= 4 && ratio >= 0.70f
    }

    /**
     * Smoothly lifts ONLY truly quiet cellular `VOICE_DOWNLINK` audio (`0.006 <= rawRms < 0.048`)
     * toward `0.055` without amplifying the `0.00024` silence floor or pumping/clipping loud callers.
     */
    private fun applySmoothDownlinkGain(
        samples: FloatArray,
        rawRms: Float,
        prevGain: Float
    ): Triple<FloatArray, Float, Float> {
        // Bypass immediately for normal/loud callers -> ZERO gain pumping, ZERO clipping!
        if (rawRms >= DOWNLINK_BYPASS_RMS) {
            return Triple(samples, 1.0f, rawRms)
        }
        // Do not boost digital silence or soft background breaths between words.
        if (rawRms < DOWNLINK_MIN_BOOST_RMS) {
            val decayed = (prevGain * 0.5f).let { if (it < 1.05f) 1.0f else it }
            return Triple(samples, decayed, rawRms)
        }
        var peak = 0f
        for (s in samples) {
            val a = kotlin.math.abs(s)
            if (a > peak) peak = a
        }
        val desired = (DOWNLINK_TARGET_RMS / rawRms).coerceIn(1.0f, DOWNLINK_MAX_GAIN)
        val peakLimit = if (peak > 0.0001f) (DOWNLINK_MAX_PEAK / peak) else desired
        val targetGain = minOf(desired, peakLimit).coerceAtLeast(1.0f)
        // Fast pull-down on loud syllables; gentle attack upward so quiet speech stays clean.
        val alpha = if (targetGain < prevGain) 0.85f else 0.20f
        val gain = (prevGain + alpha * (targetGain - prevGain)).coerceIn(1.0f, DOWNLINK_MAX_GAIN)
        val safeGain = if (peak > 0.0001f) minOf(gain, DOWNLINK_MAX_PEAK / peak).coerceAtLeast(1.0f) else gain
        if (safeGain <= 1.03f) {
            return Triple(samples, 1.0f, rawRms)
        }
        val boosted = FloatArray(samples.size) { i -> (samples[i] * safeGain).coerceIn(-0.98f, 0.98f) }
        return Triple(boosted, safeGain, rawRms * safeGain)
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
