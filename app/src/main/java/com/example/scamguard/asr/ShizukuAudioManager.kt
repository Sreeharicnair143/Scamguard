package com.example.scamguard.asr

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Manages Shizuku availability, permission requests, and lifecycle of
 * [ShizukuDownlinkService] via Shizuku UserService IPC.
 * Holds NO Activity, View, or Context references (LeakCanary safe).
 */
object ShizukuAudioManager {

    private const val TAG = "ShizukuAudioManager"
    private const val BIND_TIMEOUT_MS = 8000L
    private const val USER_SERVICE_VERSION = 3

    @Volatile
    private var boundService: ICallAudioService? = null

    @Volatile
    private var activeArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    @Volatile
    var lastError: String = ""
        private set

    fun isShizukuAvailable(): Boolean {
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    fun hasShizukuPermission(): Boolean {
        if (!isShizukuAvailable()) return false
        return runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestShizukuPermission(requestCode: Int) {
        if (!isShizukuAvailable()) return
        runCatching {
            if (Shizuku.isPreV11()) return@runCatching
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
            }
        }.onFailure {
            Log.w(TAG, "Failed to request Shizuku permission: ${it.message}")
        }
    }

    suspend fun bindAndStartDownlink(
        context: Context,
        sampleRate: Int = 16000
    ): ParcelFileDescriptor? {
        lastError = ""
        if (!hasShizukuPermission()) {
            lastError = "Shizuku unavailable or permission not granted"
            Log.i(TAG, lastError)
            return null
        }

        val appCtx = context.applicationContext
        val args = Shizuku.UserServiceArgs(
            ComponentName(appCtx, ShizukuDownlinkService::class.java)
        )
            .daemon(false)
            .processNameSuffix("asr_downlink")
            .debuggable(false)
            .version(USER_SERVICE_VERSION)

        stopAndUnbind()

        val timedOut = AtomicBoolean(false)
        val service = withTimeoutOrNull(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine<ICallAudioService?> { continuation ->
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        if (timedOut.get() || !continuation.isActive || this !== activeConnection) {
                            Log.w(TAG, "Shizuku connected late after timeout/cancel; unbinding")
                            runCatching { Shizuku.unbindUserService(args, this, true) }
                            return
                        }
                        val svc = ICallAudioService.Stub.asInterface(binder)
                        boundService = svc
                        Log.i(TAG, "ShizukuDownlinkService connected")
                        continuation.resume(svc)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        Log.w(TAG, "ShizukuDownlinkService disconnected")
                        if (boundService != null) {
                            boundService = null
                        }
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
                }

                activeArgs = args
                activeConnection = connection

                val bindOk = runCatching {
                    Shizuku.bindUserService(args, connection)
                }.onFailure {
                    lastError = "bindUserService failed: ${it.message}"
                    Log.w(TAG, lastError, it)
                }.isSuccess

                if (!bindOk && continuation.isActive) {
                    activeArgs = null
                    activeConnection = null
                    continuation.resume(null)
                }

                continuation.invokeOnCancellation {
                    timedOut.set(true)
                    if (boundService == null) {
                        runCatching { Shizuku.unbindUserService(args, connection, true) }
                    }
                }
            }
        }

        if (service == null) {
            timedOut.set(true)
            if (lastError.isBlank()) {
                lastError = "Shizuku bind timed out after ${BIND_TIMEOUT_MS}ms"
            }
            Log.w(TAG, lastError)
            stopAndUnbind()
            return null
        }

        return withContext(Dispatchers.IO) {
            val pfd = try {
                service.startCapture(sampleRate)
            } catch (e: Throwable) {
                lastError = "startCapture IPC error: ${e.javaClass.simpleName}: ${e.message}"
                Log.w(TAG, lastError, e)
                stopAndUnbind()
                return@withContext null
            }

            if (pfd == null) {
                val remoteErr = runCatching { service.lastError }.getOrDefault("")
                lastError = remoteErr.ifBlank { "Shizuku startCapture returned null" }
                Log.w(TAG, "Shizuku downlink failed: $lastError")
                stopAndUnbind()
            }
            pfd
        }
    }

    fun stopAndUnbind() {
        val svc = boundService
        val args = activeArgs
        val conn = activeConnection

        boundService = null
        activeArgs = null
        activeConnection = null

        runCatching {
            svc?.stopCapture()
        }

        if (args != null && conn != null) {
            runCatching {
                Shizuku.unbindUserService(args, conn, true)
            }.onFailure {
                Log.w(TAG, "Shizuku.unbindUserService error: ${it.message}")
            }
        }
    }
}
