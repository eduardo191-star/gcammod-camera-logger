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
import android.os.IBinder
import android.os.SystemClock
import com.hamondev.shevery.api.SheveryPrivilege
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Headless foreground service that drives the capture through Shevery's native
 * privilege API.
 *
 * The flow is deliberately push-based: [SheveryPrivilege.connectFast] pulls the server
 * binder synchronously, and the sticky listener fires immediately when a binder is
 * already cached, so there is no polling loop and no "Not an attached client" window.
 * Every state change is driven from one of three callbacks:
 *
 *  1. binder received  -> ask for the permission if it is missing, else bind the service
 *  2. permission result -> bind the service
 *  3. service connected -> start the capture
 *
 * Retries are bounded and backed off. An unbounded retry loop on a device where the
 * user never installs the Shevery server spins forever and drains the battery, which is
 * what the previous version did.
 */
class CaptureService : Service() {

    private var logService: ILogService? = null
    private var bound = false
    private var pendingStart = false
    private var watching = false
    private var cameraOpen = false
    private var startedAtMs = 0L
    private var retries = 0
    private var captureDir: File = File("/storage/emulated/0/Download/cameralogger")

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
            retries = 0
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
            // The privileged process died (server restart, user revoked). Drop the
            // watcher so it does not spin on a null service, and rebind.
            watching = false
            cameraOpen = false
            Log.w("user service disconnected; rebinding")
            scheduleBindRetry()
        }
    }

    private val permissionListener =
        SheveryPrivilege.OnPermissionResultListener { _, grant ->
            if (grant == PackageManager.PERMISSION_GRANTED) {
                Log.i("privilege granted")
                retries = 0
                bindLogService()
            } else {
                // Denial is a user decision: say so once and stop asking, instead of
                // re-prompting every three seconds.
                Log.e("privilege denied by user; capture cannot start")
                pendingStart = false
            }
        }

    private val binderListener = SheveryPrivilege.OnBinderReceivedListener {
        Log.i("server binder received")
        retries = 0
        runCatching { bindLogService() }.onFailure { Log.e("binder listener", it) }
    }

    private val binderDeadListener = SheveryPrivilege.OnBinderDeadListener {
        Log.w("server binder died")
        bound = false
        logService = null
        watching = false
        cameraOpen = false
        // connectFast() re-pulls the binder once the server is back; the sticky binder
        // listener then resumes the flow.
        scheduleBindRetry()
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()

        // Fast path: pull the binder immediately instead of waiting for observers.
        val connected = runCatching { SheveryPrivilege.connectFast(this) }.getOrDefault(false)
        Log.i("connectFast -> $connected")

        SheveryPrivilege.addPermissionResultListener(permissionListener)
        SheveryPrivilege.addBinderReceivedListenerSticky(binderListener)
        SheveryPrivilege.addBinderDeadListener(binderDeadListener)

        if (connected) {
            runCatching { bindLogService() }.onFailure { Log.e("initial bind", it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                stopCapture()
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
            // Nothing to bind to yet. connectFast() may still succeed if the server was
            // started after this process; otherwise wait for the sticky binder listener
            // and retry with backoff.
            val pulled = runCatching { SheveryPrivilege.connectFast(this) }.getOrDefault(false)
            if (!pulled) {
                scheduleBindRetry()
            }
            return
        }
        val granted = runCatching { SheveryPrivilege.checkSelfPermission() }
            .getOrDefault(PackageManager.PERMISSION_DENIED)
        if (granted != PackageManager.PERMISSION_GRANTED) {
            try {
                Log.i("requesting privilege")
                SheveryPrivilege.requestPermission(REQUEST_CODE)
            } catch (t: Throwable) {
                // Requesting needs a foreground Activity; without one the user has to
                // grant it from the Shevery app. Report it instead of looping.
                Log.w("permission prompt needs a foreground activity: ${t.message}")
            }
            return
        }
        try {
            SheveryPrivilege.bindUserService(args, connection)
        } catch (t: Throwable) {
            Log.e("bind failed", t)
            scheduleBindRetry()
        }
    }

    /** Bounded exponential backoff: 1s, 2s, 4s, 8s, then every 15s. */
    private fun scheduleBindRetry() {
        if (retries > MAX_RETRIES) {
            Log.w("giving up after $retries bind attempts; send START to retry")
            return
        }
        val delay = minOf(15_000L, 1_000L shl minOf(retries, 4))
        retries++
        Log.i("bind retry #$retries in ${delay}ms")
        mainHandler.postDelayed({ runCatching { bindLogService() } }, delay)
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
            startedAtMs = SystemClock.elapsedRealtime()
            val uid = runCatching { SheveryPrivilege.getUid() }.getOrDefault(-1)
            Log.i("capture started in ${captureDir.absolutePath} as uid $uid")
            service.appendEvent("capture_start uid=$uid dir=${captureDir.absolutePath}")
            startCameraWatcher()
        }.onFailure { Log.e("capture start failed", it) }
    }

    /**
     * Watches the camera process instead of the resumed activity.
     *
     * The previous version asked `dumpsys activity activities | topResumedActivity`,
     * which only matches when the camera activity is the very top window: during the
     * permission dialog, a bottom sheet or the quick-settings shade it reads as
     * "closed" and the transition is recorded twice. Checking for a live camera process
     * is what actually decides whether a shot can be in flight.
     */
    private fun startCameraWatcher() {
        if (watching) return
        watching = true
        mainHandler.post(object : Runnable {
            override fun run() {
                val service = logService
                if (service == null) {
                    watching = false
                    return
                }
                val open = runCatching { service.isCameraRunning() }.getOrDefault(false)
                if (open != cameraOpen) {
                    cameraOpen = open
                    val state = if (open) "camera_opened" else "camera_closed"
                    runCatching {
                        service.appendEvent(state)
                        if (open) {
                            service.screenshot(
                                File(captureDir, "shot_" + stamp() + ".png").absolutePath
                            )
                        }
                    }.onFailure { Log.w("event $state failed: ${it.message}") }
                }
                mainHandler.postDelayed(this, WATCH_INTERVAL_MS)
            }
        })
    }

    private fun stopCapture() {
        mainHandler.removeCallbacksAndMessages(null)
        watching = false
        cameraOpen = false
        val service = logService ?: return
        runCatching { service.stop() }
            .onSuccess { Log.i("capture stopped, $it bytes") }
            .onFailure { Log.e("capture stop failed", it) }
    }

    private fun outputDir(): File {
        val dir = File(captureDirBase(), "cam_" + stamp())
        captureDir = dir
        return dir
    }

    private fun captureDirBase(): File =
        File("/storage/emulated/0/Download/cameralogger")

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
        mainHandler.removeCallbacksAndMessages(null)
        watching = false
        runCatching { SheveryPrivilege.removePermissionResultListener(permissionListener) }
        runCatching { SheveryPrivilege.removeBinderReceivedListener(binderListener) }
        runCatching { SheveryPrivilege.removeBinderDeadListener(binderDeadListener) }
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
        private const val MAX_RETRIES = 8

        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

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
                mainHandler.postDelayed(launch, delayMs)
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
