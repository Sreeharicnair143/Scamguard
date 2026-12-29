package com.example.scamguard.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * Shizuku UserService running as shell (UID 2000, holds CAPTURE_AUDIO_OUTPUT)
 * to capture raw incoming caller audio via VOICE_DOWNLINK (fallback: VOICE_CALL)
 * across earpiece, speaker, and Bluetooth routes without root.
 */
@Keep
class ShizukuDownlinkService() : ICallAudioService.Stub() {

    @Keep
    constructor(context: Context) : this() {
        serviceContext = resolveShellContext(context)
    }

    private fun resolveShellContext(base: Context): Context {
        // Shizuku UserService runs as shell (UID 2000), while the default injected Context has
        // packageName/opPackageName = "com.example.scamguard". Android 15 AppOps rejects the
        // UID/package mismatch ("Package com.example.scamguard does not belong to uid 2000").
        val pkgCtx = try {
            base.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
        } catch (e: Throwable) {
            Log.w(TAG, "createPackageContext(com.android.shell) failed: ${e.message}")
            base
        }

        val wrapped = object : android.content.ContextWrapper(pkgCtx) {
            override fun getPackageName(): String = "com.android.shell"
            override fun getOpPackageName(): String = "com.android.shell"
            override fun getAttributionSource(): android.content.AttributionSource {
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    android.content.AttributionSource.Builder(Process.myUid())
                        .setPackageName("com.android.shell")
                        .build()
                } else {
                    super.getAttributionSource()
                }
            }
        }
        Log.i(TAG, "Resolved shell context: pkg=${wrapped.packageName} opPkg=${wrapped.opPackageName} uid=${Process.myUid()}")
        return wrapped
    }

    companion object {
        private const val TAG = "ShizukuDownlinkSvc"
        private const val CHUNK_BYTES_16K = 3200 // 1600 samples * 2 bytes (100 ms @ 16 kHz)
        private const val PROBE_READS = 3 // ~300 ms quick probe so startup stays fast
    }

    @Volatile
    private var serviceContext: Context? = null

    @Volatile
    private var lastErrorMessage: String = ""

    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var outputStream: ParcelFileDescriptor.AutoCloseOutputStream? = null
    private var captureThread: Thread? = null

    override fun getLastError(): String = lastErrorMessage

    @SuppressLint("MissingPermission")
    override fun startCapture(sampleRate: Int): ParcelFileDescriptor? {
        stopCapture()
        lastErrorMessage = ""

        val opened = openWorkingDownlinkRecorder(sampleRate) ?: run {
            if (lastErrorMessage.isBlank()) {
                lastErrorMessage = "Failed to initialize VOICE_DOWNLINK/VOICE_CALL AudioRecord"
            }
            Log.e(TAG, lastErrorMessage)
            return null
        }

        val recorder = opened.recorder
        val actualRate = opened.sampleRate
        val initialBytes = opened.initialBytes
        val initialLen = opened.initialLen

        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (e: IOException) {
            lastErrorMessage = "createPipe failed: ${e.message}"
            Log.e(TAG, lastErrorMessage)
            safeReleaseRecorder(recorder)
            return null
        }

        val readFd = pipe[0]
        val writeFd = pipe[1]
        val out = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)

        audioRecord = recorder
        outputStream = out
        running.set(true)

        val needsUpsample2x = (actualRate == 8000 && sampleRate == 16000)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(if (needsUpsample2x) CHUNK_BYTES_16K / 2 else CHUNK_BYTES_16K)
            try {
                if (initialLen > 0) {
                    val outBytes = if (needsUpsample2x) upsamplePcm16Le2x(initialBytes, initialLen) else initialBytes
                    val outLen = if (needsUpsample2x) outBytes.size else initialLen
                    out.write(outBytes, 0, outLen)
                }
                while (running.get()) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        if (needsUpsample2x) {
                            val up = upsamplePcm16Le2x(buffer, read)
                            out.write(up, 0, up.size)
                        } else {
                            out.write(buffer, 0, read)
                        }
                    } else if (read < 0) {
                        lastErrorMessage = "AudioRecord.read error code=$read"
                        Log.w(TAG, lastErrorMessage)
                        break
                    }
                }
            } catch (e: IOException) {
                Log.i(TAG, "Downlink pipe closed: ${e.message}")
            } catch (e: Throwable) {
                lastErrorMessage = "Downlink thread error: ${e.javaClass.simpleName}: ${e.message}"
                Log.e(TAG, lastErrorMessage, e)
            } finally {
                running.set(false)
                safeReleaseRecorder(recorder)
                try {
                    out.close()
                } catch (_: IOException) {}
                synchronized(this@ShizukuDownlinkService) {
                    if (audioRecord === recorder) audioRecord = null
                    if (outputStream === out) outputStream = null
                }
            }
        }, "ScamGuard-ShizukuDownlink")
        thread.isDaemon = true
        captureThread = thread
        thread.start()

        Log.i(TAG, "Shizuku downlink streaming started (source=${opened.source}, actualRate=${actualRate}Hz, targetRate=${sampleRate}Hz)")
        return readFd
    }

    override fun stopCapture() {
        running.set(false)

        val recorderToRelease: AudioRecord?
        val outToClose: ParcelFileDescriptor.AutoCloseOutputStream?
        val threadToJoin: Thread?

        synchronized(this) {
            recorderToRelease = audioRecord
            outToClose = outputStream
            threadToJoin = captureThread
            audioRecord = null
            outputStream = null
            captureThread = null
        }

        safeReleaseRecorder(recorderToRelease)
        try {
            outToClose?.close()
        } catch (_: IOException) {}

        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(500L)
            } catch (_: InterruptedException) {}
        }
    }

    override fun destroy() {
        stopCapture()
        serviceContext = null
        exitProcess(0)
    }

    private data class OpenedRecorder(
        val recorder: AudioRecord,
        val source: Int,
        val sampleRate: Int,
        val initialBytes: ByteArray,
        val initialLen: Int
    )

    @SuppressLint("MissingPermission")
    private fun openWorkingDownlinkRecorder(requestedRate: Int): OpenedRecorder? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_DOWNLINK,
            MediaRecorder.AudioSource.VOICE_CALL
        )
        val rates = if (requestedRate == 16000) intArrayOf(16000, 8000) else intArrayOf(requestedRate, 16000, 8000)

        var fallbackReady: OpenedRecorder? = null
        val errors = StringBuilder()

        for (source in sources) {
            val srcLabel = if (source == MediaRecorder.AudioSource.VOICE_DOWNLINK) "VOICE_DOWNLINK" else "VOICE_CALL"
            for (rate in rates) {
                val candidate = createAudioRecord(source, rate)
                if (candidate == null) {
                    errors.append("$srcLabel@${rate}:initFail; ")
                    continue
                }

                try {
                    candidate.startRecording()
                } catch (e: Throwable) {
                    val msg = "$srcLabel@${rate}:startErr(${e.javaClass.simpleName}:${e.message}); "
                    Log.w(TAG, msg)
                    errors.append(msg)
                    safeReleaseRecorder(candidate)
                    continue
                }

                if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    val msg = "$srcLabel@${rate}:notRecording(${candidate.recordingState}); "
                    Log.w(TAG, msg)
                    errors.append(msg)
                    safeReleaseRecorder(candidate)
                    continue
                }

                val probeBuf = ByteArray(if (rate == 8000) CHUNK_BYTES_16K / 2 else CHUNK_BYTES_16K)
                var lastRead = 0
                var gotNonZero = false
                for (attempt in 0 until PROBE_READS) {
                    val read = candidate.read(probeBuf, 0, probeBuf.size)
                    if (read > 0) {
                        lastRead = read
                        if (hasNonZeroPcm(probeBuf, read)) {
                            gotNonZero = true
                            break
                        }
                    } else if (read < 0) {
                        lastRead = read
                        break
                    }
                }

                if (lastRead <= 0) {
                    val msg = "$srcLabel@${rate}:read=$lastRead; "
                    Log.w(TAG, msg)
                    errors.append(msg)
                    safeReleaseRecorder(candidate)
                    continue
                }

                val opened = OpenedRecorder(candidate, source, rate, probeBuf, lastRead)
                if (gotNonZero) {
                    Log.i(TAG, "Selected live non-zero $srcLabel@${rate}Hz")
                    safeReleaseRecorder(fallbackReady?.recorder)
                    return opened
                }

                Log.i(TAG, "$srcLabel@${rate}Hz initialized cleanly (initial silence); keeping as ready recorder")
                if (fallbackReady == null) {
                    fallbackReady = opened
                } else {
                    safeReleaseRecorder(candidate)
                }
                break
            }
        }

        if (fallbackReady == null) {
            lastErrorMessage = errors.toString().trim().ifBlank { "No VOICE_DOWNLINK/VOICE_CALL source opened" }
        }
        return fallbackReady
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int, sampleRate: Int): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(if (sampleRate == 8000) CHUNK_BYTES_16K else CHUNK_BYTES_16K * 2)

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        // 1. Prefer AudioRecord.Builder with wrapped shell Context (uid=2000, pkg=com.android.shell).
        val ctx = serviceContext
        if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                Log.i(TAG, "Trying Builder+ShellContext source=$source rate=$sampleRate opPkg=${ctx.opPackageName} attr=${ctx.attributionSource}")
                val built = AudioRecord.Builder()
                    .setContext(ctx)
                    .setAudioSource(source)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuf * 2)
                    .build()
                if (built.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "Created AudioRecord via Builder+ShellContext source=$source rate=$sampleRate")
                    return built
                }
                safeReleaseRecorder(built)
            } catch (e: Throwable) {
                Log.w(TAG, "Builder+ShellContext failed for source=$source rate=$sampleRate: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        // 2. Fallback: Builder without Context
        try {
            val built = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            if (built.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "Created AudioRecord via Builder source=$source rate=$sampleRate")
                return built
            }
            safeReleaseRecorder(built)
        } catch (e: Throwable) {
            Log.w(TAG, "Builder failed for source=$source rate=$sampleRate: ${e.javaClass.simpleName}: ${e.message}")
        }

        // 3. Fallback: classic constructor
        return try {
            val rec = AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "Created AudioRecord via ctor source=$source rate=$sampleRate")
                rec
            } else {
                safeReleaseRecorder(rec)
                null
            }
        } catch (e: Throwable) {
            Log.w(TAG, "AudioRecord ctor failed for source=$source rate=$sampleRate: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun upsamplePcm16Le2x(src: ByteArray, length: Int): ByteArray {
        val sampleCount = length / 2
        if (sampleCount == 0) return ByteArray(0)
        val dst = ByteArray(sampleCount * 4)
        var prev = 0
        for (i in 0 until sampleCount) {
            val lo = src[i * 2].toInt() and 0xFF
            val hi = src[i * 2 + 1].toInt()
            val cur = ((hi shl 8) or lo).toShort().toInt()
            val mid = if (i == 0) cur else (prev + cur) / 2
            // Write interpolated sample then current sample
            dst[i * 4] = (mid and 0xFF).toByte()
            dst[i * 4 + 1] = ((mid shr 8) and 0xFF).toByte()
            dst[i * 4 + 2] = (cur and 0xFF).toByte()
            dst[i * 4 + 3] = ((cur shr 8) and 0xFF).toByte()
            prev = cur
        }
        return dst
    }

    private fun hasNonZeroPcm(bytes: ByteArray, length: Int): Boolean {
        var i = 0
        while (i + 1 < length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toInt()
            if (abs(sample) > 8) return true
            i += 2
        }
        return false
    }

    private fun safeReleaseRecorder(recorder: AudioRecord?) {
        if (recorder == null) return
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        } catch (_: Throwable) {}
        try {
            recorder.release()
        } catch (_: Throwable) {}
    }
}
