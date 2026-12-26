package com.example.scamguard.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * Shizuku UserService running with elevated shell/ADB privileges (no root required)
 * to capture raw incoming caller audio via VOICE_DOWNLINK (fallback: VOICE_CALL)
 * across earpiece, speaker, and Bluetooth routes.
 *
 * Probes each AudioSource with a short read to verify non-zero PCM before committing
 * to the stream, avoiding silent halts on OEM HALs that restrict VOICE_DOWNLINK.
 */
@Keep
class ShizukuDownlinkService() : ICallAudioService.Stub() {

    @Suppress("UNUSED_PARAMETER")
    @Keep
    constructor(context: Context) : this()

    companion object {
        private const val TAG = "ShizukuDownlinkSvc"
        private const val CHUNK_BYTES = 3200 // 1600 samples * 2 bytes (100 ms @ 16 kHz)
        private const val PROBE_READS = 6
    }

    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var outputStream: ParcelFileDescriptor.AutoCloseOutputStream? = null
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission")
    override fun startCapture(sampleRate: Int): ParcelFileDescriptor? {
        stopCapture()

        val opened = openWorkingDownlinkRecorder(sampleRate) ?: run {
            Log.w(TAG, "Failed to initialize any working VOICE_DOWNLINK/VOICE_CALL AudioRecord")
            return null
        }
        val recorder = opened.first
        val initialBytes = opened.second
        val initialLen = opened.third

        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (e: IOException) {
            Log.e(TAG, "Failed to create IPC pipe: ${e.message}")
            safeReleaseRecorder(recorder)
            return null
        }

        val readFd = pipe[0]
        val writeFd = pipe[1]
        val out = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)

        audioRecord = recorder
        outputStream = out
        running.set(true)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            try {
                if (initialLen > 0) {
                    out.write(initialBytes, 0, initialLen)
                }
                while (running.get()) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        out.write(buffer, 0, read)
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord.read returned error code $read")
                        break
                    }
                }
            } catch (e: IOException) {
                Log.i(TAG, "Downlink pipe closed: ${e.message}")
            } catch (e: Exception) {
                Log.w(TAG, "Downlink capture error: ${e.message}")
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
        exitProcess(0)
    }

    @SuppressLint("MissingPermission")
    private fun openWorkingDownlinkRecorder(sampleRate: Int): Triple<AudioRecord, ByteArray, Int>? {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 2)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_DOWNLINK,
            MediaRecorder.AudioSource.VOICE_CALL
        )

        var fallbackReady: Triple<AudioRecord, ByteArray, Int>? = null

        for (source in sources) {
            val candidate = try {
                AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord creation failed for source=$source: ${e.message}")
                null
            }

            if (candidate == null || candidate.state != AudioRecord.STATE_INITIALIZED) {
                safeReleaseRecorder(candidate)
                continue
            }

            try {
                candidate.startRecording()
            } catch (e: Exception) {
                Log.w(TAG, "startRecording failed for source=$source: ${e.message}")
                safeReleaseRecorder(candidate)
                continue
            }

            val probeBuf = ByteArray(CHUNK_BYTES)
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
                Log.w(TAG, "source=$source read failed during probe ($lastRead)")
                safeReleaseRecorder(candidate)
                continue
            }

            if (gotNonZero) {
                Log.i(TAG, "Selected live non-zero Shizuku AudioRecord source=$source at ${sampleRate}Hz")
                safeReleaseRecorder(fallbackReady?.first)
                return Triple(candidate, probeBuf, lastRead)
            }

            Log.w(TAG, "source=$source returned initial silence during probe; keeping as fallback")
            if (fallbackReady == null) {
                fallbackReady = Triple(candidate, probeBuf, lastRead)
            } else {
                safeReleaseRecorder(candidate)
            }
        }

        return fallbackReady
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
        } catch (_: Exception) {}
        try {
            recorder.release()
        } catch (_: Exception) {}
    }
}
