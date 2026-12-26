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
import kotlin.coroutines.resume

/**
 * Manages Shizuku availability, permission requests, and lifecycle of
 * [ShizukuDownlinkService] via Shizuku UserService IPC.
 * Holds NO Activity, View, or Context references (LeakCanary safe).
 */
object ShizukuAudioManager {

    private const val TAG = "ShizukuAudioManager"
    private const val BIND_TIMEOUT_MS = 3000L
    private const val USER_SERVICE_VERSION = 1

    @Volatile
    private var boundService: ICallAudioService? = null

    @Volatile
    private var activeArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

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
        if (!hasShizukuPermission()) {
            Log.i(TAG, "Shizuku unavailable or permission not granted")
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

        val service = withTimeoutOrNull(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine<ICallAudioService?> { continuation ->
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val svc = ICallAudioService.Stub.asInterface(binder)
                        boundService = svc
                        if (continuation.isActive) {
                            continuation.resume(svc)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        boundService = null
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
                    Log.w(TAG, "Shizuku.bindUserService failed: ${it.message}")
                }.isSuccess

                if (!bindOk && continuation.isActive) {
                    activeArgs = null
                    activeConnection = null
                    continuation.resume(null)
                }

                continuation.invokeOnCancellation {
                    if (boundService == null) {
                        stopAndUnbind()
                    }
                }
            }
        }

        if (service == null) {
            Log.w(TAG, "Timed out or failed binding ShizukuDownlinkService")
            stopAndUnbind()
            return null
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                service.startCapture(sampleRate)
            }.onFailure {
                Log.w(TAG, "Shizuku startCapture failed: ${it.message}")
                stopAndUnbind()
            }.getOrNull()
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
