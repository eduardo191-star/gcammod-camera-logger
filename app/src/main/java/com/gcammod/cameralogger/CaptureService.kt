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
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Headless foreground service: asks Shizuku for shell privilege, binds [LogService]
 * through Shizuku (so it runs as uid 2000/0) and starts a logcat capture into
 * Download/cameralogger/.
 */
class CaptureService : Service() {

    private var logService: ILogService? = null
    private var bound = false
    private var pendingStart = false
    private var bindAttempts = 0
    private var watching = false
    private var captureDir: File = File("/storage/emulated/0/Download/cameralogger")
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val args: Shizuku.UserServiceArgs
        get() = Shizuku.UserServiceArgs(
            ComponentName(packageName, LogService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("log")
            .debuggable(false)
            .version(1)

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

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grant ->
        if (grant == PackageManager.PERMISSION_GRANTED) {
            bindLogService()
        } else {
            Log.e("shizuku permission denied")
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky {
            // This callback may run before the client is attached, so it only
            // schedules a bind; bindLogService never throws.
            runCatching { bindLogService() }.onFailure { Log.e("binder listener", it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_CAPTURE
        when (action) {
            ACTION_START -> {
                pendingStart = true
                bindLogService()
            }
            ACTION_STOP -> {
                logService?.let { runCatching { it.stop() } }
                stopSelf()
            }
            ACTION_PROTECT -> {
                bindLogService()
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
        if (!Shizuku.pingBinder()) {
            Log.w("shizuku binder not available yet, retrying")
            scheduleRetry()
            return
        }
        if (Shizuku.isPreV11()) {
            Log.e("Shizuku older than v11 is not supported")
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            // Android 11+ needs a foreground UI for the prompt; Shizuku throws if we
            // ask without one, so the attempt is guarded and retried later.
            try {
                if (!Shizuku.shouldShowRequestPermissionRationale()) {
                    Log.i("requesting Shizuku permission")
                    Shizuku.requestPermission(REQUEST_CODE)
                }
            } catch (t: Throwable) {
                Log.w("permission prompt needs foreground: ${t.message}")
            }
            scheduleRetry()
            return
        }
        try {
            Shizuku.bindUserService(args, connection)
        } catch (t: Throwable) {
            // "Not an attached client" means the binder was obtained before the
            // process registered with Shizuku; a retry after the received listener
            // has fired succeeds.
            Log.e("bind failed, retrying", t)
            scheduleRetry()
        }
    }

    /** Retries the bind a few times while Shizuku finishes attaching this client. */
    private fun scheduleRetry() {
        if (bindAttempts >= MAX_BIND_ATTEMPTS) {
            Log.e("giving up after $MAX_BIND_ATTEMPTS bind attempts")
            return
        }
        bindAttempts++
        mainHandler.postDelayed({ bindLogService() }, 2000L)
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
            Log.i("capture running as uid " + runCatching { Shizuku.getUid() }.getOrDefault(-1))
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
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post(object : Runnable {
            private var wasForeground = false

            override fun run() {
                val service = logService
                if (service == null) {
                    watching = false
                    return
                }
                val nowForeground = runCatching { service.isCameraForeground() }.getOrDefault(false)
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
                handler.postDelayed(this, WATCH_INTERVAL_MS)
            }
        })
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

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
                    .setContentText("Capturing GCam logs through Shizuku")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setOngoing(true)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    // Android 14+ requires the explicit FGS type at the call site.
                    startForeground(
                        NOTIFICATION_ID, notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        } catch (t: Throwable) {
            // A missing notification permission or an FGS policy change must not kill
            // the process: the capture still works while the app is in the foreground.
            Log.e("startForeground failed (capture continues)", t)
        }
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        if (bound) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            bound = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_CAPTURE = "com.gcammod.cameralogger.action.START"
        const val ACTION_START = "com.gcammod.cameralogger.action.START"
        const val ACTION_STOP = "com.gcammod.cameralogger.action.STOP"
        const val ACTION_PROTECT = "com.gcammod.cameralogger.action.PROTECT"
        private const val REQUEST_CODE = 3001
        private const val NOTIFICATION_ID = 42
        private const val MAX_BIND_ATTEMPTS = 15
        private const val WATCH_INTERVAL_MS = 3000L

        fun start(context: Context, delayMs: Long = 0L) {
            val intent = Intent(context, CaptureService::class.java)
                .setAction(ACTION_START)
            val launch: () -> Unit = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Unit
            }
            if (delayMs > 0L) {
                android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(launch, delayMs)
            } else {
                runCatching { launch() }.onFailure { Log.e("start failed", it) }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CaptureService::class.java)
                .setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure { Log.e("stop failed", it) }
        }
    }
}
