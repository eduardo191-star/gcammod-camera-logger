package com.gcammod.cameralogger

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/**
 * Tiny launcher that exists only to hand control to [CaptureService] and close itself.
 *
 * It has no UI beyond a toast. Its real job is to clear the package's "stopped" state,
 * which Android sets after a force-stop and which otherwise blocks broadcasts and
 * services from starting the capture again.
 */
class HeadlessActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Toast.makeText(this, "Camera logger starting", Toast.LENGTH_SHORT).show()
        CaptureService.start(this)
        finishAndRemoveTask()
    }
}
