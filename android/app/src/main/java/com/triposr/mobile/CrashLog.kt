package com.triposr.mobile

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a running log of what the app is doing and turns crashes into a text report the
 * user can copy and paste.
 *
 * Java/Kotlin crashes are caught by an uncaught-exception handler. Native crashes (e.g. inside
 * the QNN / Hexagon libraries), ANRs and out-of-memory kills can't be caught in-process, so on
 * the next launch we ask Android why the previous process died (ApplicationExitInfo) and attach
 * the tail of that session's log, which shows the last step before the crash.
 */
object CrashLog {
    private const val MAX_LINES = 1200
    private lateinit var app: Application
    private lateinit var dir: File
    private val lines = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /** Report about how the previous session ended, if it ended badly. Null when nothing to show. */
    @Volatile var pendingReport: String? = null; private set

    /** True when the previous session of the main process ended abnormally (this launch only). */
    @Volatile var previousSessionCrashed = false; private set

    /** Last error caught while the app kept running (shown on the error screen). */
    @Volatile var lastError: String? = null; private set

    fun init(application: Application) {
        app = application
        dir = File(application.filesDir, "logs").apply { mkdirs() }
        Health.init(dir)
        val previousLog = File(dir, "previous_session.log")
        val session = File(dir, "session.log")
        if (session.exists()) session.renameTo(previousLog)

        val javaCrash = File(dir, "crash.txt").takeIf { it.exists() }?.readText()
        val exit = previousExit()
        val flag = File(dir, "crashed.flag")
        previousSessionCrashed = flag.exists() || exit != null
        flag.delete()
        pendingReport = when {
            javaCrash != null -> javaCrash
            exit != null -> buildReport("Previous session ended: ${exit}", null,
                previousLog.takeIf { it.exists() }?.readLines()?.takeLast(250))
            else -> null
        }
        if (javaCrash != null) Health.report(tr("קריסה"), tr("האפליקציה קרסה בהפעלה הקודמת (דוח מלא למעלה)"))
        else if (exit != null) Health.report(tr("קריסה"), tr("ההפעלה הקודמת הסתיימה בתקלה: {0}", exit.lineSequence().first()))

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                log("CRASH on thread ${thread.name}: ${e}")
                File(dir, "crash.txt").writeText(buildReport("Crash (uncaught exception)", e, lines.toList()))
                File(dir, "crashed.flag").createNewFile()
            }
            previous?.uncaughtException(thread, e)
        }
        log("App start: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) on ${Build.MANUFACTURER} ${Build.MODEL}")
    }

    /** Memory right now, cheap enough for every screen change: Java heap and native (C++, GL buffers). */
    fun mem(): String {
        val rt = Runtime.getRuntime()
        val heap = (rt.totalMemory() - rt.freeMemory()) shr 20
        val native = android.os.Debug.getNativeHeapAllocatedSize() shr 20
        peakHeap = maxOf(peakHeap, heap); peakNative = maxOf(peakNative, native)
        return "mem heap ${heap}/${rt.maxMemory() shr 20} MB, native ${native} MB"
    }

    /** [mem] plus the whole process (PSS, includes graphics) and the phone's free RAM; slower (~20 ms). */
    fun memFull(): String {
        val pss = runCatching { android.os.Debug.getPss() shr 10 }.getOrDefault(-1)
        peakPss = maxOf(peakPss, pss)
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return "${mem()}, pss ${pss} MB, phone free ${mi.availMem shr 20} MB${if (mi.lowMemory) " (LOW)" else ""}"
    }

    @Volatile var peakHeap = 0L; private set
    @Volatile var peakNative = 0L; private set
    @Volatile var peakPss = 0L; private set

    /**
     * Called right before the app ends its own process on purpose (restart to switch language),
     * so the next launch does not report that kill as a crash.
     */
    fun markRestart(why: String) {
        log("Restarting on purpose: ${why}")
        app.getSharedPreferences("crashlog", Context.MODE_PRIVATE).edit()
            .putLong("restart_at", System.currentTimeMillis()).commit()
    }

    /**
     * Logs memory every few seconds when it moved by a lot since the last line, so a report
     * shows memory climbing towards a kill (the kill itself leaves no line).
     */
    fun startMemoryWatch() {
        Thread({
            var last = -1000L
            while (true) {
                runCatching {
                    val rt = Runtime.getRuntime()
                    val now = ((rt.totalMemory() - rt.freeMemory()) shr 20) + (android.os.Debug.getNativeHeapAllocatedSize() shr 20)
                    if (kotlin.math.abs(now - last) >= 60) { log("Memory changed: ${memFull()}"); last = now }
                }
                Thread.sleep(2000)
            }
        }, "memory-watch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    @Synchronized
    fun log(message: String) {
        val line = "${time.format(Date())} ${message}"
        runCatching { android.util.Log.i("TripoSR", message) } // plain JVM unit tests have no android.util.Log
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        runCatching { File(dir, "session.log").appendText(line + "\n") }
    }

    fun error(where: String, e: Throwable) {
        // Leaving a screen cancels its work; that is not an error worth a report.
        if (e is kotlinx.coroutines.CancellationException) return log("${where}: cancelled (screen left)")
        log("ERROR in ${where}: ${e}")
        Health.report(where, e.toString())
        lastError = buildReport("Error in ${where}", e, lines.toList().takeLast(80))
    }

    fun dismissPending() {
        pendingReport = null
        File(dir, "crash.txt").delete()
    }

    fun recentLog(): List<String> = synchronized(this) { lines.toList() }

    fun clear() = synchronized(this) {
        lines.clear()
        File(dir, "session.log").delete()
        File(dir, "previous_session.log").delete()
        dismissPending()
        lastError = null
        Health.clear()
    }

    /** Full diagnostics: device, app, model state plus recent log lines. */
    fun diagnostics(): String {
        // TripoSG loads its parts hundreds of times per run; those lines would push the useful ones out.
        fun compact(lines: List<String>) = lines.filterNot { ": opened " in it && "_dit" in it }
        val current = compact(recentLog())
        // Right after a restart the interesting run is in the previous session's log.
        val previous = if (current.size >= 40) emptyList() else
            File(dir, "previous_session.log").takeIf { it.exists() }?.readLines()?.let(::compact)?.takeLast(100).orEmpty()
        val log = if (previous.isEmpty()) current.takeLast(150)
            else listOf("(previous session)") + previous + listOf("(this session)") + current
        return buildReport("Diagnostics", null, log)
    }

    fun buildReport(title: String, e: Throwable?, log: List<String>?): String = buildString {
        appendLine("=== ${APP_NAME} — ${title} ===")
        appendLine("Time: ${stamp.format(Date())}")
        appendLine("App: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        appendLine("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), region ${runCatching { Region.country(app) }.getOrDefault("?")}")
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        appendLine("RAM: ${mem.availMem shr 20} MB free of ${mem.totalMem shr 20} MB, heap limit ${am.largeMemoryClass} MB")
        appendLine("Memory now: ${runCatching { mem() }.getOrDefault("?")}; peak this run: heap ${peakHeap} MB, native ${peakNative} MB, pss ${peakPss} MB")
        appendLine("Model: ${runCatching { ModelStore.describe(app) }.getOrDefault("?")}")
        appendLine("Settings: ${runCatching { Settings.describe(app) }.getOrDefault("?")}")
        appendLine("Extras: ${runCatching { Extras.describe(app) }.getOrDefault("?")}")
        appendLine("Engines: ${runCatching { Engines.describe(app) }.getOrDefault("?")}")
        if (BuildConfig.LAB) {
            appendLine("--- Device profile (chip, memory, and each model's settings on this phone) ---")
            appendLine(DeviceReader.describe(app))
        }
        runCatching { Engines.recentRuns(app) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { runs ->
            appendLine("--- Model runs (engine, processor that ran, seconds per stage) ---")
            runs.forEach { appendLine(it) }
        }
        val problems = runCatching { Health.problems() }.getOrDefault(emptyList())
        if (problems.isNotEmpty()) {
            appendLine("--- Problems (${problems.size}) ---")
            problems.forEach { appendLine(it.toString()) }
        }
        if (e != null) {
            appendLine("--- Exception ---")
            appendLine(e.stackTraceToString().take(6000))
        }
        if (!log.isNullOrEmpty()) {
            appendLine("--- Log ---")
            log.forEach { appendLine(it) }
        }
    }

    private fun importance(i: Int) = when {
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "on screen"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "visible"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "working in the background"
        else -> "idle in the background"
    }

    private fun previousExit(): String? {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        // Only the main process; the device test runs in ":probe" and may crash on purpose.
        val info = runCatching {
            am.getHistoricalProcessExitReasons(app.packageName, 0, 10).firstOrNull { it.processName == app.packageName }
        }.getOrNull() ?: return null
        val prefs = app.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
        if (prefs.getLong("seen_exit", 0) >= info.timestamp) return null
        prefs.edit().putLong("seen_exit", info.timestamp).apply()
        // The app ended itself to restart (language switch): not a fault.
        val restartAt = prefs.getLong("restart_at", 0)
        if (info.reason == ApplicationExitInfo.REASON_SIGNALED && kotlin.math.abs(info.timestamp - restartAt) < 15_000) {
            log("Previous run was restarted on purpose (language switch)")
            return null
        }

        // Android clears idle apps out of memory all the time, and Samsung's battery care kills
        // them with signal 9 (SIGKILL). That is not a fault: only count such a kill when the app
        // was on screen or working (a service) at that moment.
        val clearedIdle = info.reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
            (info.reason == ApplicationExitInfo.REASON_SIGNALED && info.status == 9)
        if (clearedIdle && info.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE) {
            log("Previous run was cleared from memory while idle in the background (normal)")
            return null
        }
        val reason = when (info.reason) {
            ApplicationExitInfo.REASON_CRASH -> "Java crash"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash (C/C++ library, e.g. ONNX Runtime / QNN)"
            ApplicationExitInfo.REASON_ANR -> "app not responding (ANR)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "killed by the system for low memory"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "killed for excessive resource usage"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization failure"
            ApplicationExitInfo.REASON_SIGNALED -> "killed by signal ${info.status}"
            else -> return null // normal exit, user swipe, update, etc.
        }
        return buildString {
            append(reason)
            append(" at ${stamp.format(Date(info.timestamp))}")
            info.description?.let { append(" — ${it}") }
            append(" (pss ${info.pss shr 10} MB, rss ${info.rss shr 10} MB, ${importance(info.importance)})")
            if (info.reason == ApplicationExitInfo.REASON_ANR) {
                runCatching { info.traceInputStream?.bufferedReader()?.readText()?.take(3000) }
                    .getOrNull()?.let { append("\n--- ANR trace ---\n${it}") }
            }
        }
    }
}

class TripoApp : Application() {
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Off screen or short of memory: the NPU graphs kept open between runs are closed.
        NpuPool.onTrimMemory(level)
        // 5/10/15: the phone is short of memory while the app is in front (15 = about to kill others).
        if (level != TRIM_MEMORY_UI_HIDDEN) CrashLog.log("Android asked to free memory (level ${level}) · ${CrashLog.mem()}")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        CrashLog.log("Android: phone is very low on memory · ${CrashLog.mem()}")
    }

    override fun onCreate() {
        super.onCreate()
        // The capability test runs in its own process and must not touch the app's logs/state.
        if (getProcessName().endsWith(":probe")) return
        I18n.init(this)
        CrashLog.init(this)
        AppState.init(this)
        CrashLog.startMemoryWatch()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) = CrashLog.log("Window opened: ${a.javaClass.simpleName}")
            override fun onActivityStarted(a: android.app.Activity) {}
            override fun onActivityResumed(a: android.app.Activity) { NpuPool.onForeground(); CrashLog.log("App in front · ${CrashLog.mem()}") }
            override fun onActivityPaused(a: android.app.Activity) = CrashLog.log("App left the front (home, other app or screen off)")
            override fun onActivityStopped(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) = CrashLog.log("Window closed: ${a.javaClass.simpleName}")
        })
    }
}
