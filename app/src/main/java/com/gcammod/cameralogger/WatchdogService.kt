package com.gcammod.cameralogger

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/**
 * Restarts [CaptureService] if Android stops it (OEM task killers, low-memory
 * pressure). The capture itself runs in Shizuku's shell process, so it survives the
 * app being swiped away; this only makes sure a new capture starts again.
 *
 * A crash-loop guard stops the watchdog from retrying forever when the service keeps
 * dying: after [MAX_RAPID_RESTARTS] attempts inside [WINDOW_MS] it gives up and logs
 * the reason, instead of thrashing the process (which is what made Android mark the
 * uid as a bad process).
 */
class WatchdogService : Service() {

    override fun onCreate() {
        super.onCreate()
        Log.i("watchdog started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ShizukuApi.alive()) {
            Log.w("watchdog: shizuku not running, waiting")
            return START_STICKY
        }
        if (!allowedToRestart()) {
            Log.e("watchdog: too many rapid restarts, staying idle")
            return START_NOT_STICKY
        }
        Log.i("watchdog: restarting capture")
        CaptureService.start(this, delayMs = 800L)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.w("task removed, scheduling restart")
        CaptureService.start(this, delayMs = 800L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Sliding-window restart limiter persisted across process restarts. */
    private fun allowedToRestart(): Boolean {
        val file = File(filesDir, "watchdog_restarts")
        val now = System.currentTimeMillis()
        val stamps = runCatching {
            file.readLines().mapNotNull { it.trim().toLongOrNull() }
        }.getOrDefault(emptyList())
        val recent = stamps.filter { now - it < WINDOW_MS } + now
        runCatching { file.writeText(recent.joinToString("\n")) }
        return recent.size <= MAX_RAPID_RESTARTS
    }

    private object ShizukuApi {
        fun alive(): Boolean =
            runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)
    }

    private companion object {
        const val MAX_RAPID_RESTARTS = 5
        const val WINDOW_MS = 60_000L
    }
}
