package com.gcammod.cameralogger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Headless control surface. Send one of the actions below to start, stop or restart
 * the capture without touching the app:
 *
 *   adb shell am broadcast -a com.gcammod.cameralogger.action.START   -p com.gcammod.cameralogger
 *   adb shell am broadcast -a com.gcammod.cameralogger.action.STOP    -p com.gcammod.cameralogger
 *   adb shell am broadcast -a com.gcammod.cameralogger.action.RESTART -p com.gcammod.cameralogger
 */
class ControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_START -> CaptureService.start(context)
            ACTION_STOP -> CaptureService.stop(context)
            ACTION_RESTART -> {
                CaptureService.stop(context)
                CaptureService.start(context, delayMs = 1500L)
            }
            else -> Log.w("unknown control action: ${intent.action}")
        }
    }

    companion object {
        const val ACTION_START = "com.gcammod.cameralogger.action.START"
        const val ACTION_STOP = "com.gcammod.cameralogger.action.STOP"
        const val ACTION_RESTART = "com.gcammod.cameralogger.action.RESTART"
    }
}
