package com.gcammod.cameralogger

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Restarts [CaptureService] if Android stops it (OEM task killers, low-memory
 * pressure). The capture itself runs in Shizuku's shell process, so it survives the
 * app being swiped away; this only makes sure a new capture starts again.
 */
class WatchdogService : Service() {

    override fun onCreate() {
        super.onCreate()
        Log.i("watchdog started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Shizuku.isAlive()) {
            Log.i("watchdog keeping capture alive")
        }
        runCatching { CaptureService.start(this) }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.w("task removed, scheduling restart")
        runCatching { CaptureService.start(this) }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private object Shizuku {
        fun isAlive(): Boolean = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)
    }
}
