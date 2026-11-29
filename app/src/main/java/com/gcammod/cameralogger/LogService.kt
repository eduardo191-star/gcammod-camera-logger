package com.gcammod.cameralogger

import android.os.IBinder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs inside a process owned by Shizuku (uid 2000 "shell" or uid 0 root), so it
 * can read the full logcat buffer and write to shared storage without any
 * app-level permission.
 */
class LogService : ILogService.Stub() {

    private val running = AtomicBoolean(false)
    private var process: Process? = null
    private var writer: Thread? = null
    private var output: File? = null

    override fun start(outputPath: String) {
        if (!running.compareAndSet(false, true)) {
            Log.w("capture already running")
            return
        }
        val file = File(outputPath)
        file.parentFile?.mkdirs()
        output = file

        try {
            val pb = ProcessBuilder(
                "logcat", "-v", "threadtime", "-T", "1",
                "-b", "main", "-b", "system", "-b", "crash",
                // Camera / GCam / media pipeline tags that matter for a failed save.
                "libgcam:V", "ShotTracker:V", "CAM_Jpe:V", "CAM_fsa:V",
                "CAM_Shot:V", "MediaProvider:V", "MediaStore:V",
                "GoogleCamera:V", "AndroidRuntime:E", "*:S"
            )
            pb.redirectErrorStream(true)
            val p = pb.start()
            process = p

            writer = Thread {
                try {
                    p.inputStream.bufferedReader().use { reader ->
                        file.bufferedWriter().use { out ->
                            out.write("# cameralogger capture started ${java.util.Date()}\n")
                            reader.forEachLine { line ->
                                out.write(line)
                                out.newLine()
                                if (file.length() > MAX_BYTES) {
                                    out.write("# size cap reached, capture stops here\n")
                                    p.destroy()
                                    return@forEachLine
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.e("capture reader died", t)
                } finally {
                    running.set(false)
                }
            }.also { it.isDaemon = true; it.start() }

            Log.i("capture started -> $outputPath")
        } catch (t: Throwable) {
            running.set(false)
            Log.e("capture start failed", t)
            throw t
        }
    }

    override fun stop(): Long {
        running.set(false)
        process?.destroy()
        process = null
        writer?.join(2000)
        val size = output?.length() ?: 0L
        Log.i("capture stopped, $size bytes")
        return size
    }

    /**
     * Stops Android from killing Termux (and this capture) when Termux goes to the
     * background. The phantom process killer is the usual culprit on Android 12+.
     */
    override fun protectTermux() {
        val commands = listOf(
            "settings put global settings_enable_monitor_phantom_procs false",
            "device_config put activity_manager max_phantom_processes 2147483647",
            "settings put global cached_apps_freezer disabled"
        )
        val result = commands.joinToString("\n") { cmd ->
            cmd + " -> " + run(cmd)
        }
        Log.i("protectTermux:\n$result")
    }

    /** Best-effort keep-alive for the Termux shell session. */
    override fun keepAlive() {
        Log.i("keepAlive: " + run("dumpsys deviceidle whitelist +com.termux"))
    }

    override fun exec(command: String): String = run(command)

    private fun run(command: String): String = try {
        val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        if (text.isEmpty()) "ok" else text
    } catch (t: Throwable) {
        "error: ${t.message}"
    }

    override fun asBinder(): IBinder = this

    private companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}
