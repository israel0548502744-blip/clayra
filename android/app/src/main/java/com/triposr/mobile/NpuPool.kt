package com.triposr.mobile

import ai.onnxruntime.OrtSession
import android.content.ComponentCallbacks2
import android.content.Context
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * When an NPU graph stays open between runs ("warm pool"), and when it goes. Pure, tested on the JVM.
 *
 * Opening a graph costs ~0.65 s plus ~1.7 ms per MB (S25 Ultra, build 146 log, an estimate), so a
 * second run of the same model on another picture saves most of ENCODE when its parts stay open.
 * Open graphs hold RAM, so they are kept only while plenty stays free, are the first thing closed
 * when a graph needs room, and all go when the app leaves the screen, after [IDLE_MS] unused, or
 * before another model runs.
 */
object PoolRules {
    /** Unused this long, a kept graph is closed. */
    const val IDLE_MS = 180_000L
    /** Free RAM kept on top of [Limits.KEEP_FREE_MB] for the next graph to open (about one encoder part). */
    const val RESERVE_MB = 700L
    /** The pool's limit: a share of the phone's RAM (11 GB S25 Ultra: ~3.8 GB, a whole encoder). */
    fun capMb(totalRamMb: Long) = totalRamMb * 35 / 100

    /**
     * A graph just used goes back to the pool (rather than being closed) when this holds; [pooledMb] is
     * what stays kept after [overCap] made room. [freeMb] is read with the graph still open.
     */
    fun keep(foreground: Boolean, freeMb: Long, partMb: Long, pooledMb: Long, totalRamMb: Long,
             keepFreeMb: Long = Limits.KEEP_FREE_MB.toLong()): Boolean =
        foreground && freeMb >= keepFreeMb + RESERVE_MB && pooledMb + partMb <= capMb(totalRamMb)

    /** The weight file beside a graph: an NPU context's "_qnn.bin", or the ".bin" the GPU and CPU graphs of a part share. */
    fun weightsOf(graph: String): String =
        if (graph.endsWith("_ctx.onnx")) graph.removeSuffix(".onnx") + "_qnn.bin"
        else graph.removeSuffix(".onnx").removeSuffix("_cpu").removeSuffix("_gpu") + ".bin"

    /** A kept graph, as the rules see it. [users]: engine ids of the models that run it. */
    class Item(val key: String, val mb: Long, val lastUsed: Long, val users: Set<String>)

    /**
     * What to close so that [freeMb] grows to [wantFreeMb]: graphs of models other than [model] first,
     * then the least recently used. Closing a graph is counted as freeing its size.
     */
    fun toFree(items: List<Item>, freeMb: Long, wantFreeMb: Long, model: String? = null): List<Item> {
        if (freeMb >= wantFreeMb) return emptyList()
        val out = ArrayList<Item>()
        var free = freeMb
        for (it in items.sortedWith(compareBy<Item>({ model != null && model in it.users }, { it.lastUsed }))) {
            if (free >= wantFreeMb) break
            out += it; free += it.mb
        }
        return out
    }

    /**
     * The newest graph wins the room: the least recently used kept graphs to close so that [partMb]
     * fits under [capMb]. Empty when it fits already, or when it can never fit.
     */
    fun overCap(items: List<Item>, partMb: Long, capMb: Long): List<Item> {
        var pooled = items.sumOf { it.mb }
        if (pooled + partMb <= capMb || partMb > capMb) return emptyList()
        val out = ArrayList<Item>()
        for (it in items.sortedBy { it.lastUsed }) {
            if (pooled + partMb <= capMb) break
            out += it; pooled -= it.mb
        }
        return out
    }

    fun expired(lastUsed: Long, now: Long, idleMs: Long = IDLE_MS) = now - lastUsed >= idleMs

    /** Before [model] runs, every kept graph it does not use is closed (the shared DINO stays for Hunyuan / Turbo). */
    fun foreign(users: Set<String>, model: String) = model !in users

    /** Opening a model's first graph while the user is still on the create screen: only with room to spare. */
    fun canPreload(running: Boolean, cached: Boolean, alreadyOpen: Boolean, freeMb: Long, partMb: Long,
                   keepFreeMb: Long = Limits.KEEP_FREE_MB.toLong()): Boolean =
        !running && !cached && !alreadyOpen && freeMb - partMb >= keepFreeMb + RESERVE_MB
}

/**
 * The NPU graphs kept open between runs (see [PoolRules]). A graph is taken with [lease] and given
 * back by closing the lease: it stays open if the rules allow, else it is closed. Graphs in use are
 * never in the pool, so closing the pool never touches a running graph.
 */
object NpuPool {
    private class Entry(val path: String, val name: String, val session: OrtSession, val mb: Long,
                        val users: Set<String>, var lastUsed: Long, val preloaded: Boolean)

    private val idle = LinkedHashMap<String, Entry>()
    private val inFlight = HashMap<String, CountDownLatch>()
    @Volatile private var app: Context? = null
    /** Raised when the create screen is left: an open-ahead still under way then closes what it opened. */
    @Volatile private var preloadGeneration = 0
    /** False while the app is off screen: nothing is kept then. */
    @Volatile var foreground = true; private set
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "npu-pool").apply { isDaemon = true } }

    init {
        timer.scheduleWithFixedDelay({ runCatching { closeIdle() } }, 30, 30, TimeUnit.SECONDS)
    }

    private fun init(ctx: Context) { if (app == null) app = ctx.applicationContext }

    private fun memory(): android.app.ActivityManager.MemoryInfo? = app?.getSystemService(android.app.ActivityManager::class.java)
        ?.let { am -> android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) } }
    private fun freeMb() = memory()?.availMem?.shr(20) ?: 0L
    private fun totalMb() = memory()?.totalMem?.shr(20) ?: 0L

    /** A graph's size: the .onnx and its weights next to it. */
    fun sizeMb(model: File): Long = (model.length() + File(model.parentFile, PoolRules.weightsOf(model.name)).length()) shr 20

    /** Kept graphs in MB (they are given back when a run needs the room). */
    @Synchronized fun pooledMb(): Long = idle.values.sumOf { it.mb }

    @Synchronized fun isOpen(file: File) = file.absolutePath in idle

    /** A graph in use. [close] gives it back to the pool (or closes it), [discard] always closes it. */
    class Lease internal constructor(val session: OrtSession, internal val path: String, internal val name: String,
                                     internal val mb: Long, internal val users: Set<String>,
                                     /** Taken from the pool: no open was paid. */
                                     val reused: Boolean, val openSeconds: Double) : AutoCloseable {
        private var done = false
        override fun close() { if (!done) { done = true; giveBack(this) } }
        fun discard() { if (!done) { done = true; session.close() } }
        /** "open 0.62s" or "kept open" for the log. */
        fun openLabel() = if (reused) "kept open" else "open %.2fs".format(Locale.US, openSeconds)
    }

    /**
     * The graph [file], from the pool when it is there, else opened with [open] after closing kept
     * graphs until [wantFreeMb] RAM is free (default: its size plus [Limits.MIN_FREE_MB]).
     * [users]: the engine ids of the models that run this file.
     */
    fun lease(ctx: Context, file: File, users: Set<String>, tag: String, wantFreeMb: Long? = null, open: () -> OrtSession): Lease {
        init(ctx)
        val path = file.absolutePath
        // A preload of this very graph may be on its way: wait for it instead of opening it twice.
        synchronized(this) { inFlight[path] }?.let { latch ->
            CrashLog.log("${tag}: waiting for ${file.name} (opening ahead)")
            latch.await(90, TimeUnit.SECONDS)
        }
        synchronized(this) { idle.remove(path) }?.let { e ->
            CrashLog.log("${tag}: ${file.name} already open (${e.mb} MB${if (e.preloaded) ", opened ahead" else ""}), no open needed")
            return Lease(e.session, path, e.name, e.mb, users + e.users, true, 0.0)
        }
        val mb = sizeMb(file)
        makeRoom(wantFreeMb ?: (mb + Limits.MIN_FREE_MB), tag)
        val t0 = System.nanoTime()
        val s = open()
        return Lease(s, path, file.name, mb, users, false, (System.nanoTime() - t0) / 1e9)
    }

    private fun giveBack(l: Lease) {
        val free = freeMb()
        val total = totalMb()
        // Over the pool's limit, the oldest kept graphs make way for this one (only when RAM allows keeping at all).
        if (foreground && free >= Limits.KEEP_FREE_MB + PoolRules.RESERVE_MB) {
            val drop = synchronized(this) {
                val items = idle.values.filter { it.path != l.path }.map { PoolRules.Item(it.path, it.mb, it.lastUsed, it.users) }
                PoolRules.overCap(items, l.mb, PoolRules.capMb(total)).mapNotNull { idle.remove(it.key) }
            }
            if (drop.isNotEmpty()) {
                drop.forEach { it.session.close() }
                CrashLog.log("NPU pool: closed ${drop.joinToString { it.name }} (${drop.sumOf { it.mb }} MB) to keep ${l.name}")
            }
        }
        val pooled = pooledMb()
        val keep = PoolRules.keep(foreground, free, l.mb, pooled, total)
        if (keep) {
            val old = synchronized(this) {
                val prev = idle.remove(l.path)
                idle[l.path] = Entry(l.path, l.name, l.session, l.mb, l.users, System.currentTimeMillis(), false)
                prev
            }
            old?.takeIf { it.session !== l.session }?.session?.close()
        } else {
            l.session.close()
            CrashLog.log("NPU pool: closed ${l.name} (${l.mb} MB) · free ${free} MB, kept ${pooled} MB of ${PoolRules.capMb(total)}" +
                (if (!foreground) ", app off screen" else ""))
        }
    }

    /** Closes kept graphs until [wantFreeMb] RAM is free (other models' and the oldest first). */
    fun makeRoom(wantFreeMb: Long, tag: String, model: String? = null) {
        val free = freeMb()
        val drop = synchronized(this) {
            val items = idle.values.map { PoolRules.Item(it.path, it.mb, it.lastUsed, it.users) }
            PoolRules.toFree(items, free, wantFreeMb, model).mapNotNull { idle.remove(it.key) }
        }
        if (drop.isEmpty()) return
        drop.forEach { it.session.close() }
        CrashLog.log("${tag}: closed kept ${drop.joinToString { it.name }} (${drop.sumOf { it.mb }} MB) for room; " +
            "free was ${free} MB, wanted ${wantFreeMb} MB")
    }

    private fun closeWhere(why: String, pick: (Entry) -> Boolean) {
        val drop = synchronized(this) {
            idle.values.filter(pick).also { d -> d.forEach { idle.remove(it.path) } }
        }
        if (drop.isEmpty()) return
        drop.forEach { runCatching { it.session.close() } }
        CrashLog.log("NPU pool: closed ${drop.size} graphs (${drop.sumOf { it.mb }} MB): ${why}")
    }

    /** Every kept graph. */
    fun closeAll(why: String) = closeWhere(why) { true }

    /** Before [model] runs: the graphs it does not use (another model's DiT, DINO, encoder). */
    fun closeOthers(model: Generator, why: String = "before ${model.label}") =
        closeWhere(why) { PoolRules.foreign(it.users, model.id) }

    /** Graphs opened ahead on the create screen and never used (the user left it). */
    fun dropPreloaded() { preloadGeneration++; closeWhere("left the create screen") { it.preloaded } }

    private fun closeIdle() {
        val now = System.currentTimeMillis()
        closeWhere("unused for ${PoolRules.IDLE_MS / 60000} minutes") { PoolRules.expired(it.lastUsed, now) }
    }

    /** Android's memory signals (TripoApp.onTrimMemory): off screen or short of memory, everything goes. */
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) { foreground = false; closeAll("app off screen (level ${level})") }
        else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) closeAll("phone low on memory (level ${level})")
    }

    fun onForeground() { foreground = true }

    /**
     * Opens [file] ahead, on the calling (background) thread, when [PoolRules.canPreload] allows. A run
     * that wants it meanwhile waits for it ([lease]). Returns whether it opened it.
     */
    fun preload(ctx: Context, file: File, users: Set<String>, tag: String, running: Boolean, cached: Boolean, open: () -> OrtSession): Boolean {
        init(ctx)
        val path = file.absolutePath
        val mb = sizeMb(file)
        val free = freeMb()
        val latch = synchronized(this) {
            if (!PoolRules.canPreload(running, cached, path in idle || path in inFlight, free, mb)) null
            else CountDownLatch(1).also { inFlight[path] = it }
        }
        if (latch == null) {
            CrashLog.log("${tag}: not opening ${file.name} ahead (running=${running}, cached=${cached}, free ${free} MB, needs ${mb} MB)")
            return false
        }
        val generation = preloadGeneration
        try {
            val t0 = System.nanoTime()
            val s = open()
            if (generation != preloadGeneration) {
                s.close()
                CrashLog.log("${tag}: opened ${file.name} ahead, but the create screen was left: closed")
                return false
            }
            val old = synchronized(this) { idle.put(path, Entry(path, file.name, s, mb, users, System.currentTimeMillis(), true)) }
            old?.session?.close()
            CrashLog.log("${tag}: opened ${file.name} ahead in %.2fs (${mb} MB, free ${freeMb()} MB)".format(Locale.US, (System.nanoTime() - t0) / 1e9))
            return true
        } catch (e: Throwable) {
            CrashLog.log("${tag}: opening ${file.name} ahead failed: ${e.message?.take(120)}")
            return false
        } finally {
            synchronized(this) { inFlight.remove(path) }
            latch.countDown()
        }
    }

    fun describe(): String = synchronized(this) {
        if (idle.isEmpty()) "NPU pool empty" else "NPU pool: ${idle.values.joinToString { "${it.name} ${it.mb}MB" }} (${idle.values.sumOf { it.mb }} MB)"
    }
}

/**
 * Runs [block] on the leased graph, then gives it back (also when [block] returns from the calling
 * function); a graph whose run threw is closed instead.
 */
inline fun <T> NpuPool.Lease.useSession(block: (OrtSession) -> T): T {
    var failed = false
    try {
        return block(session)
    } catch (e: Throwable) {
        failed = true
        discard()
        throw e
    } finally {
        if (!failed) close()
    }
}
