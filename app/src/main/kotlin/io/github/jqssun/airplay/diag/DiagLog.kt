package io.github.jqssun.airplay.diag

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.jqssun.airplay.bridge.NativeBridge
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * what happened and why, kept on disk whether or not the app's screen is open, so that it is still
 * there after a crash. safe to call from any thread; writes happen in the background
 */
object DiagLog {

    private const val TAG = "DiagLog"
    private const val MAX_BYTES = 1_000_000L
    private const val FLUSH_WAIT_MS = 500L

    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DiagLog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private lateinit var dir: File
    private val current get() = File(dir, "events.txt")
    private val older get() = File(dir, "events.old.txt")
    private val javaCrash get() = File(dir, "crash.txt")
    private val nativeCrash get() = File(dir, "native_crash.txt")
    // present while the server runs, so that a run that just vanished can be told from a normal stop
    private val runningMark get() = File(dir, "running")

    // writer thread only
    private var out: FileOutputStream? = null
    private var written = 0L
    private var last = ""
    private var repeats = 0
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** how the previous run ended, if it did not end normally */
    @Volatile var previousFailure: String? = null; private set

    fun init(app: Application) {
        dir = File(app.filesDir, "diag").apply { mkdirs() }
        runCatching { _reportPreviousRun(app) }.onFailure { Log.w(TAG, "previous run", it) }
        _catchCrashes()
        // needs its file emptied, so only after the previous one was read
        runCatching { NativeBridge.nativeInstallCrashHandler(nativeCrash.path) }
            .onFailure { log("Native crash handler not installed: $it") }
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
        log("App started: $version, ${Build.MANUFACTURER} ${Build.MODEL}, " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), pid ${Process.myPid()}")
    }

    fun log(msg: String) {
        val now = System.currentTimeMillis()
        runCatching { writer.execute { _write(now, msg) } }
    }

    fun error(what: String, t: Throwable) {
        Log.e(TAG, what, t)
        log("$what: ${Log.getStackTraceString(t).trim()}")
    }

    fun serverRunning(running: Boolean) {
        runCatching { if (running) runningMark.createNewFile() else runningMark.delete() }
    }

    /** everything collected, oldest first */
    fun export(target: File, extra: List<String>) {
        _flush()
        target.bufferedWriter().use { w ->
            listOf(older, current).filter { it.exists() }.forEach { f ->
                f.bufferedReader().use { it.copyTo(w) }
            }
            w.write("\n===== App log =====\n")
            extra.forEach { w.write(it); w.write("\n") }
        }
    }

    fun clear() {
        runCatching {
            writer.execute {
                runCatching { out?.close() }
                out = null
                older.delete()
                current.delete()
            }
        }
    }

    private fun _flush() {
        runCatching { writer.submit(Runnable { }).get(FLUSH_WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    private fun _write(now: Long, msg: String) {
        try {
            if (msg == last) {
                repeats++
                return
            }
            if (repeats > 0) _append(now, "(previous line repeated $repeats more times)")
            repeats = 0
            last = msg
            _append(now, msg)
        } catch (e: Exception) {
            Log.w(TAG, "write failed", e)
            runCatching { out?.close() }
            out = null
        }
    }

    // not buffered: what was written survives the death of the process
    private fun _append(now: Long, msg: String) {
        if (out == null || written > MAX_BYTES) {
            out?.close()
            if (current.length() > MAX_BYTES) {
                older.delete()
                current.renameTo(older)
            }
            written = current.length()
            out = FileOutputStream(current, true)
        }
        val line = "${time.format(Date(now))} $msg\n".toByteArray()
        out?.write(line)
        written += line.size
    }

    private fun _catchCrashes() {
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            runCatching {
                _flush()
                javaCrash.writeText("${Date()} in thread \"${thread.name}\"\n${Log.getStackTraceString(t)}")
            }
            system?.uncaughtException(thread, t)
        }
    }

    private fun _reportPreviousRun(app: Application) {
        val found = mutableListOf<String>()
        fun take(file: File, title: String) {
            if (file.length() > 0) found += "$title: ${file.readText().trim()}"
            file.delete()
        }
        take(javaCrash, "Crash")
        take(nativeCrash, "Native crash")
        val wasRunning = runningMark.exists()
        runningMark.delete()
        if (Build.VERSION.SDK_INT >= 30) _exitReasons(app).forEach { found += it }
        if (found.isEmpty() && wasRunning) {
            found += "The app ended while the server was running, without a crash report. Android or a " +
                "battery saver probably stopped it, the app was swiped away or updated, or the tablet restarted."
        }
        if (found.isEmpty()) return
        found.forEach { log("PREVIOUS RUN: $it") }
        previousFailure = found.first().lineSequence().take(2).joinToString(" ")
    }

    @androidx.annotation.RequiresApi(30)
    private fun _exitReasons(app: Application): List<String> {
        val prefs = app.getSharedPreferences("diag", Context.MODE_PRIVATE)
        val seen = prefs.getLong("last_exit", 0)
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val exits = am.getHistoricalProcessExitReasons(null, 0, 8).filter { it.timestamp > seen }
        exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("last_exit", it).apply() }
        return exits.filter { it.reason !in NORMAL_EXITS }.sortedBy { it.timestamp }.map { e ->
            val reason = when (e.reason) {
                ApplicationExitInfo.REASON_CRASH -> "crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                ApplicationExitInfo.REASON_ANR -> "app not responding"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "stopped by Android: low memory"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "stopped by Android: excessive resource use"
                ApplicationExitInfo.REASON_SIGNALED -> "killed by signal ${e.status}"
                else -> "reason ${e.reason}"
            }
            // only this one is text, and the main thread is what matters in it
            val trace = if (e.reason != ApplicationExitInfo.REASON_ANR) "" else runCatching {
                e.traceInputStream?.bufferedReader()?.useLines { lines ->
                    lines.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }.take(60)
                        .joinToString("\n", prefix = "\n")
                }
            }.getOrNull().orEmpty()
            "Android reports: $reason at ${Date(e.timestamp)}, ${e.description ?: "no details"}, " +
                "memory ${e.pss / 1024} MB$trace"
        }
    }

    @androidx.annotation.RequiresApi(30)
    private val NORMAL_EXITS = setOf(
        ApplicationExitInfo.REASON_EXIT_SELF, ApplicationExitInfo.REASON_USER_REQUESTED,
        ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_PERMISSION_CHANGE,
    )
}
