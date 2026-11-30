package com.gcammod.cameralogger

import android.os.IBinder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs inside a process owned by Shevery (uid 2000 "shell" or uid 0 root), so it can
 * read every diagnostic source on the device: the full logcat ring (all buffers),
 * the kernel ring (dmesg), dropbox entries, ANR traces, tombstones and dumpsys.
 *
 * Instantiated by Shevery as a UserService, not as an Android Service.
 *
 * Layout under the target directory:
 *
 *   logcat.txt            continuous, unfiltered, every buffer
 *   events.txt            camera opened/closed transitions
 *   shot_<time>.png       screenshot taken each time the camera starts
 *   snapshot_<n>/dmesg.txt
 *   snapshot_<n>/dropbox_*.txt
 *   snapshot_<n>/anr_*.txt
 *   snapshot_<n>/tombstone_*.txt
 *   snapshot_<n>/dumpsys_*.txt
 *   snapshot_<n>/ps.txt, meminfo.txt
 */
class LogService : ILogService.Stub() {

    private val running = AtomicBoolean(false)
    private var process: Process? = null
    private var writer: Thread? = null
    private var dir: File? = null
    private var scheduler: ScheduledExecutorService? = null

    override fun start(outputDir: String) {
        if (!running.compareAndSet(false, true)) {
            Log.w("capture already running")
            return
        }
        val base = File(outputDir)
        base.mkdirs()
        dir = base

        try {
            startLogcat(File(base, "logcat.txt"))
            startSnapshots(base)
            Log.i("capture started -> $outputDir")
        } catch (t: Throwable) {
            running.set(false)
            Log.e("capture start failed", t)
            throw t
        }
    }

    /**
     * Continuous, unfiltered capture.
     *
     * No `-T` flag: that one prints the last N lines and exits instead of following, so
     * the previous `-T 1` capture stopped after a single line. Without it, logcat prints
     * the whole ring buffer and then keeps following.
     */
    private fun startLogcat(file: File) {
        val pb = ProcessBuilder(
            "logcat", "-v", "threadtime", "-b", "all"
        )
        pb.redirectErrorStream(true)
        val p = pb.start()
        process = p

        writer = Thread {
            try {
                p.inputStream.bufferedReader().use { reader ->
                    file.bufferedWriter().use { out ->
                        out.write("# cameralogger logcat started ${Date()}\n")
                        reader.forEachLine { line ->
                            out.write(line)
                            out.newLine()
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e("logcat reader died", t)
            } finally {
                running.set(false)
            }
        }.also { it.isDaemon = true; it.start() }
    }

    /**
     * Periodic dumps. The first one runs immediately so a capture launched together
     * with a repro already has the state before it, and a new one every
     * [SNAPSHOT_INTERVAL_SECONDS] catches whatever accumulates afterwards.
     */
    private fun startSnapshots(base: File) {
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "cameralogger-snapshots").apply { isDaemon = true }
        }
        scheduler = exec
        exec.scheduleWithFixedDelay({
            runCatching { snapshot(base) }.onFailure { Log.e("snapshot failed", it) }
        }, 0, SNAPSHOT_INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    private fun snapshot(base: File) {
        val n = synchronized(this) { ++snapshotCount }
        val out = File(base, "snapshot_$n")
        out.mkdirs()
        Log.i("snapshot $n -> ${out.absolutePath}")

        write(out, "dmesg.txt", "dmesg -v")
        write(out, "ps.txt", "ps -A -o USER,PID,PPID,VSZ,RSS,STAT,NAME")
        write(out, "meminfo.txt", "dumpsys meminfo")
        write(out, "dropbox.txt", "dumpsys dropbox --print")
        write(out, "anr_dir.txt", "ls -la /data/anr")
        write(out, "tombstones.txt", "ls -la /data/tombstones")
        write(out, "dumpsys_media_camera.txt", "dumpsys media.camera")
        write(out, "dumpsys_activity.txt", "dumpsys activity activities")
        write(out, "dumpsys_package.txt",
            "dumpsys package $CAMERA_PKG")
        write(out, "dumpsys_mediaprovider.txt", "dumpsys media.provider")
        write(out, "dumpsys_media_store.txt", "dumpsys media.extractor")

        copyEach(out, "dropbox_", "/data/system/dropbox")
        copyEach(out, "anr_", "/data/anr")
        copyEach(out, "tombstone_", "/data/tombstones")
    }

    /**
     * Copies small text files from a privileged directory the shell user can read.
     *
     * `ls` runs with `-t` so the newest entries win when the directory holds more than
     * [MAX_FILES_PER_DIR] files, and a name that already starts with the prefix is not
     * prefixed twice ("tombstone_tombstone_04").
     */
    private fun copyEach(dest: File, prefix: String, sourceDir: String) {
        val names = run("ls -1 -t $sourceDir")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("ls:") && !it.startsWith("error:") }
            .toList()
        for (name in names.take(MAX_FILES_PER_DIR)) {
            val src = "$sourceDir/$name"
            val size = run("stat -c %s '$src'").trim().toIntOrNull() ?: continue
            if (size <= 0 || size > MAX_SINGLE_FILE) continue
            val text = run("cat '$src'")
            if (text.startsWith("error:")) continue
            val base = name.replace('/', '_').take(80)
            val fileName = if (base.startsWith(prefix)) base else prefix + base
            File(dest, fileName).writeText(text)
        }
    }

    private fun write(dir: File, name: String, command: String) {
        val text = run(command)
        if (text.isNotEmpty() && !text.startsWith("error:")) {
            File(dir, name).writeText(text)
        }
    }

    /**
     * Applies a setting only when it is not already in place.
     *
     * Re-applying an app-op makes Android kill the process (the earlier version set
     * `MANAGE_EXTERNAL_STORAGE` on every start and restarted forever), so [check] must
     * print nothing when the value is already correct.
     */
    private fun ensure(what: String, check: String, apply: String) {
        val current = run(check)
        if (current.isEmpty()) {
            Log.i("$what already set")
            return
        }
        Log.i("$what -> " + run(apply))
    }

    override fun stop(): Long {
        running.set(false)
        scheduler?.shutdownNow()
        scheduler = null
        process?.destroy()
        process = null
        writer?.join(2000)
        val size = dir?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        Log.i("capture stopped, $size bytes")
        return size
    }

    /**
     * Stops Android from killing Termux (and this capture) when Termux goes to the
     * background. The phantom process killer is the usual culprit on Android 12+.
     */
    override fun protectTermux() {
        ensure(
            "phantom proc monitor",
            "test \"\$(settings get global settings_enable_monitor_phantom_procs)\" = false || echo missing",
            "settings put global settings_enable_monitor_phantom_procs false"
        )
        ensure(
            "max_phantom_processes",
            "device_config get activity_manager max_phantom_processes | grep -q 2147483647 || echo missing",
            "device_config put activity_manager max_phantom_processes 2147483647"
        )
        ensure(
            "cached_apps_freezer",
            "test \"\$(settings get global cached_apps_freezer)\" = disabled || echo missing",
            "settings put global cached_apps_freezer disabled"
        )
        for (pkg in listOf("com.termux", APP_ID)) {
            ensure(
                "deviceidle whitelist $pkg",
                "dumpsys deviceidle whitelist | grep -q \"$pkg,\" || echo missing",
                "cmd deviceidle whitelist +$pkg"
            )
            for (op in listOf("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "WAKE_LOCK")) {
                // `grep -q allow` prints nothing when the op is already allowed; the
                // previous `grep -v allow` was inverted and re-applied every payload.
                ensure(
                    "$op $pkg",
                    "cmd appops get $pkg $op | grep -q 'allow' || echo missing",
                    "cmd appops set $pkg $op allow"
                )
            }
        }
        Log.i("protectTermux done")
    }

    /**
     * Grants the app its own runtime permissions and the background exemptions it
     * needs. A normal app cannot grant itself these; the shell user can.
     */
    override fun selfSetup() {
        run("pm grant $APP_ID android.permission.POST_NOTIFICATIONS")
        // Only grant what the manifest declares: granting an undeclared permission
        // fails and, for storage, changes the app-op and kills the process.
        for (permission in DECLARED_PERMISSIONS) {
            run("pm grant $APP_ID $permission")
        }
        ensure(
            "package_verifier_enable",
            "test \"\$(settings get global package_verifier_enable)\" = 0 || echo missing",
            "settings put global package_verifier_enable 0"
        )
        ensure(
            "deviceidle whitelist",
            "dumpsys deviceidle whitelist | grep -q \"$APP_ID,\" || echo missing",
            "cmd deviceidle whitelist +$APP_ID"
        )
        Log.i("selfSetup done")
    }

    /**
     * True while a camera process exists.
     *
     * Checking the process rather than the resumed activity is what decides whether a
     * shot can be in flight: during a permission dialog or a bottom sheet the camera
     * activity is not the top one, but the process is alive and the capture is running.
     */
    override fun isCameraRunning(): Boolean {
        val ps = run("ps -A -o NAME")
        return CAMERA_PACKAGES.any { ps.lineSequence().any { line -> line.trim() == it } }
    }

    /**
     * Screenshots the current display. `screencap` writes a PNG as the shell user,
     * which is the identity this service runs as.
     */
    override fun screenshot(outputPath: String) {
        val file = File(outputPath)
        file.parentFile?.mkdirs()
        val result = run("screencap -p '$outputPath'")
        if (result.startsWith("error:") || !file.exists() || file.length() == 0L) {
            Log.e("screenshot failed: $result")
        } else {
            Log.i("screenshot -> ${file.absolutePath} (${file.length()} bytes)")
        }
    }

    override fun appendEvent(text: String) {
        val base = dir ?: return
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        runCatching { File(base, "events.txt").appendText("$stamp $text\n") }
    }

    override fun exec(command: String): String = run(command)

    private fun run(command: String): String = try {
        val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        text.trim()
    } catch (t: Throwable) {
        "error: ${t.message}"
    }

    override fun asBinder(): IBinder = this

    @Volatile
    private var snapshotCount = 0

    private companion object {
        const val SNAPSHOT_INTERVAL_SECONDS = 30L
        const val MAX_FILES_PER_DIR = 40
        const val MAX_SINGLE_FILE = 8 * 1024 * 1024
        const val APP_ID = "com.gcammod.cameralogger"
        const val CAMERA_PKG = "com.google.android.GoogleCamera"

        val DECLARED_PERMISSIONS = listOf(
            "android.permission.POST_NOTIFICATIONS"
        )

        val CAMERA_PACKAGES = listOf(
            "com.google.android.GoogleCamera",
            "org.codeaurora.snapcam",
            "com.android.camera"
        )
    }
}
