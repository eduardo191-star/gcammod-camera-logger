package com.gcammod.cameralogger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.hamondev.shevery.api.SheveryPrivilege
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Headless foreground service that drives the capture through Shevery's native
 * privilege API.
 *
 * Compared with the legacy Shizuku path this removes the "Not an attached client"
 * dance: [SheveryPrivilege.connectFast] pulls the server binder in one IPC call, so
 * there is no waiting for IActivityManager observers and no retry loop.
 */
class CaptureService : Service() {

    private var logService: ILogService? = null
    private var bound = false
    private var pendingStart = false
    private var watching = false
    private var captureDir: File = File("/storage/emulated/0/Download/cameralogger")
    private val mainHandler = Handler(Looper.getMainLooper())

    // One instance for both bind and unbind: Shevery matches the removal request on the
    // arguments object it handed out, so a fresh copy could leave the service running.
    private val args: SheveryPrivilege.UserServiceArgs by lazy {
        SheveryPrivilege.UserServiceArgs(
            ComponentName(packageName, LogService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("log")
            .debuggable(false)
            .version(1)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bound = true
            logService = binder?.let { ILogService.Stub.asInterface(it) }
            Log.i("user service connected")
            if (pendingStart) {
                pendingStart = false
                beginCapture()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            logService = null
            Log.w("user service disconnected")
        }
    }

    private val permissionListener =
        SheveryPrivilege.OnPermissionResultListener { _, grant ->
            if (grant == PackageManager.PERMISSION_GRANTED) {
                Log.i("privilege granted")
                bindLogService()
            } else {
                Log.e("privilege denied")
            }
        }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()

        // Fast path: pull the binder immediately instead of waiting for observers.
        val connected = runCatching { SheveryPrivilege.connectFast(this) }.getOrDefault(false)
        Log.i("connectFast -> $connected")

        SheveryPrivilege.addPermissionResultListener(permissionListener)
        SheveryPrivilege.addBinderReceivedListenerSticky {
            runCatching { bindLogService() }.onFailure { Log.e("binder listener", it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                logService?.let { runCatching { it.stop() } }
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                pendingStart = true
                bindLogService()
            }
        }
        return START_STICKY
    }

    private fun bindLogService() {
        if (bound) {
            if (pendingStart) {
                pendingStart = false
                beginCapture()
            }
            return
        }
        if (!SheveryPrivilege.pingBinder()) {
            Log.w("server binder not ready, pulling again")
            runCatching { SheveryPrivilege.connectFast(this) }
            return
        }
        if (SheveryPrivilege.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            try {
                if (!SheveryPrivilege.shouldShowRequestPermissionRationale()) {
                    Log.i("requesting privilege")
                    SheveryPrivilege.requestPermission(REQUEST_CODE)
                }
            } catch (t: Throwable) {
                Log.w("permission prompt needs foreground: ${t.message}")
            }
            return
        }
        // Shevery 14.x exposes user services unconditionally; no capability gate needed.
        try {
            SheveryPrivilege.bindUserService(args, connection)
        } catch (t: Throwable) {
            Log.e("bind failed", t)
        }
    }

    private fun beginCapture() {
        val service = logService ?: run {
            Log.w("no user service yet")
            return
        }
        runCatching {
            service.selfSetup()
            service.protectTermux()
            service.start(outputDir().absolutePath)
            Log.i("capture started as uid " + SheveryPrivilege.getUid())
            startCameraWatcher()
        }.onFailure { Log.e("capture start failed", it) }
    }

    /**
     * Polls for the camera becoming the foreground app. On each transition it records
     * the event and takes a screenshot, so the exact UI state of a failed capture is
     * preserved next to the log.
     */
    private fun startCameraWatcher() {
        if (watching) return
        watching = true
        mainHandler.post(object : Runnable {
            private var wasForeground = false

            override fun run() {
                val service = logService
                if (service == null) {
                    watching = false
                    return
                }
                val nowForeground =
                    runCatching { service.isCameraForeground() }.getOrDefault(false)
                if (nowForeground != wasForeground) {
                    wasForeground = nowForeground
                    val state = if (nowForeground) "camera_foreground" else "camera_background"
                    runCatching {
                        service.appendEvent(state)
                        if (nowForeground) {
                            service.screenshot(
                                File(captureDir, "shot_" + stamp() + ".png").absolutePath
                            )
                        }
                    }
                }
                mainHandler.postDelayed(this, WATCH_INTERVAL_MS)
            }
        })
    }

    private fun outputDir(): File {
        val dir = File(captureDirBase(), "cam_" + stamp())
        captureDir = dir
        return dir
    }

    private fun captureDirBase(): File {
        @Suppress("DEPRECATION")
        val base = Environment.getExternalStorageDirectory()
        return File(base, "Download/cameralogger")
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /** Never let a notification failure kill the process. */
    private fun startForegroundNotification() {
        val channelId = "cameralogger"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "Camera logger", NotificationManager.IMPORTANCE_LOW)
                )
                val notification = Notification.Builder(this, channelId)
                    .setContentTitle("Camera logger active")
                    .setContentText("Capturing camera logs through Shevery")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setOngoing(true)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID, notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        } catch (t: Throwable) {
            Log.e("startForeground failed (capture continues)", t)
        }
    }

    override fun onDestroy() {
        runCatching { SheveryPrivilege.removePermissionResultListener(permissionListener) }
        if (bound) {
            runCatching { SheveryPrivilege.unbindUserService(args, connection, true) }
            bound = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.gcammod.cameralogger.action.START"
        const val ACTION_STOP = "com.gcammod.cameralogger.action.STOP"
        private const val REQUEST_CODE = 3001
        private const val NOTIFICATION_ID = 42
        private const val WATCH_INTERVAL_MS = 3000L

        fun start(context: Context, delayMs: Long = 0L) {
            val intent = Intent(context, CaptureService::class.java).setAction(ACTION_START)
            val launch: () -> Unit = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Unit
            }
            if (delayMs > 0L) {
                Handler(Looper.getMainLooper()).postDelayed(launch, delayMs)
            } else {
                runCatching { launch() }.onFailure { Log.e("start failed", it) }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CaptureService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure { Log.e("stop failed", it) }
        }
    }
}
