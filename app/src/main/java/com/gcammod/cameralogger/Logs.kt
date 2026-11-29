package com.gcammod.cameralogger

import android.os.SystemClock

/** Small logging helper: the service has no Context for a normal Logcat wrapper. */
object Log {
    private const val TAG = "CameraLogger"

    fun i(message: String) = android.util.Log.i(TAG, message)

    fun w(message: String) = android.util.Log.w(TAG, message)

    fun e(message: String, t: Throwable? = null) = android.util.Log.e(TAG, message, t)

    fun uptime(): String = "${SystemClock.elapsedRealtime()}ms"
}
