package com.gcammod.cameralogger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the capture after a reboot, when Shizuku is already up. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            runCatching { CaptureService.start(context) }
        }
    }
}
