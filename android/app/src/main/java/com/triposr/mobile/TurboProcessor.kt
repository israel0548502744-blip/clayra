package com.triposr.mobile

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtEpDevice
import ai.onnxruntime.OrtSession
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Which processor Hunyuan Turbo runs on. The NPU graphs exist only for some Snapdragon chips; the
 * pack of convert/turbo_portable.py runs on any phone's GPU (Vulkan) or CPU. Pure (TurboProcessorTest).
 */
object ProcessorRules {
    /**
     * [choice]: the user's, null = automatic. Automatic: the NPU where this chip has a pack, else the GPU
     * when it passed ([gpu]), else the CPU. [cpuFaster]: this phone's own runs were faster on the CPU.
     */
    fun pick(choice: Backend?, npuPack: Boolean, gpu: Boolean, cpuFaster: Boolean = false): Backend = when {
        choice == Backend.GPU || choice == Backend.CPU -> choice
        npuPack -> Backend.NPU
        gpu && !cpuFaster -> Backend.GPU
        else -> Backend.CPU
    }

    /** The processors a run tries in order: automatic goes on to the CPU (same files) when the GPU fails. */
    fun chain(choice: Backend?, current: Backend): List<Backend> =
        if (current == Backend.GPU && choice == null) listOf(Backend.GPU, Backend.CPU) else listOf(current)

    /** This phone finished Turbo runs with [steps] on both, and the CPU's median is the shorter one. */
    fun cpuFaster(runs: List<PastRun>, steps: Int): Boolean {
        fun median(b: Backend) = RunTimes.median(RunTimes.matching(runs, Generator.HUNYUAN_TURBO, steps, processor = b).map { it.total })
        val cpu = median(Backend.CPU) ?: return false
        return cpu < (median(Backend.GPU) ?: return false)
    }

    /**
     * Threads for the CPU: the cores whose top speed is at least 65% of the fastest one's. The small
     * cores of a big.LITTLE chip make every matrix product wait for them. [maxKhz]: per core, empty
     * or zeros when Android doesn't say; then half of [cores], at least 2.
     */
    fun cpuThreads(maxKhz: List<Long>, cores: Int): Int {
        val top = maxKhz.maxOrNull() ?: 0L
        if (top <= 0L) return (cores / 2).coerceIn(2, 8)
        return maxKhz.count { it * 100 >= top * 65 }.coerceIn(2, 8)
    }

    /** ‖got − want‖ / ‖want‖; infinite when a value is not a number. */
    fun relativeError(want: FloatArray, got: FloatArray): Double {
        if (want.size != got.size || want.isEmpty()) return Double.POSITIVE_INFINITY
        var d = 0.0; var n = 0.0
        for (i in want.indices) {
            if (got[i].isNaN() || got[i].isInfinite()) return Double.POSITIVE_INFINITY
            val e = (got[i] - want[i]).toDouble()
            d += e * e; n += want[i].toDouble() * want[i]
        }
        return if (n == 0.0) (if (d == 0.0) 0.0 else Double.POSITIVE_INFINITY) else sqrt(d / n)
    }

    /**
     * How far the GPU's results may be from the CPU's in the check, per output of turbo_check_*.onnx: the
     * attention, the whole chain, and the packed products (turbo_portable.py CHECK_LIMITS; a right GPU
     * measured 0.003, 0.004 and 0.012).
     */
    val CHECK_LIMITS = doubleArrayOf(0.01, 0.02, 0.03)
}

/** The user's choice and what it comes to on this phone; Compose state, so the screens follow it. */
object TurboProcessor {
    /** Null = automatic. */
    var choice by mutableStateOf<Backend?>(null); internal set
    /** What Turbo runs on now. The NPU until [init] has read the phone (as before this choice existed). */
    var current by mutableStateOf(Backend.NPU); internal set
    /** This chip has Turbo's NPU graphs. */
    var hasNpu by mutableStateOf(true); internal set
    /** The phone's Vulkan is new enough to try the GPU. */
    var hasGpu by mutableStateOf(false); internal set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun init(ctx: Context) {
        hasNpu = NpuPack.packChip(Generator.HUNYUAN_TURBO.id) != null
        // Vulkan 1.1 (0x401000): what ONNX Runtime's GPU engine (Dawn) needs.
        hasGpu = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x401000)
        choice = prefs(ctx).getString("turbo_processor", null)?.let { n -> Backend.entries.firstOrNull { it.name == n } }
        refresh(ctx)
        CrashLog.log("Turbo processor: ${describe(ctx)}")
    }

    /** Works out [current] again (after a choice, a failed check or a finished run). */
    fun refresh(ctx: Context) {
        val gpu = hasGpu && !AppState.crashedBefore(Backend.GPU) && GpuRuntime.verdict(ctx) != false
        val cpuFaster = runCatching { ProcessorRules.cpuFaster(RunTimes.parseAll(Engines.recentRuns(ctx)), Goals.turboSteps(ctx)) }.getOrDefault(false)
        current = ProcessorRules.pick(choice, hasNpu, gpu, cpuFaster)
    }

    fun choose(ctx: Context, b: Backend?) {
        if (AppState.isRunning) return
        choice = b
        prefs(ctx).edit().apply { if (b == null) remove("turbo_processor") else putString("turbo_processor", b.name) }.apply()
        // Asked for the GPU by name: an old crash or failed check doesn't stand in the way of another try.
        if (b == Backend.GPU) { AppState.clearCrashed(Backend.GPU); GpuRuntime.forget(ctx) }
        val was = current
        refresh(ctx)
        if (was != current) NpuPool.closeAll("Turbo moves from ${was.short} to ${current.short}")
        CrashLog.log("Turbo processor: ${describe(ctx)}")
    }

    /** The app died while the GPU worked: back to automatic, which now skips it. */
    fun afterCrash(ctx: Context, b: Backend) {
        if (b == Backend.GPU && prefs(ctx).getString("turbo_processor", null) == b.name) prefs(ctx).edit().remove("turbo_processor").apply()
    }

    fun describe(ctx: Context) = "${current} (choice ${choice ?: "AUTO"}, NPU pack ${if (hasNpu) "yes" else "no"}, " +
        "Vulkan 1.1 ${if (hasGpu) "yes" else "no"}, GPU check ${GpuRuntime.verdict(ctx)?.let { if (it) "ok, ${GpuRuntime.flavor(ctx)} graphs" else "failed" } ?: "not run"})"
}

/** The GPU can't run Turbo here (its own message for the user); automatic goes on with the CPU. */
class GpuFailed(message: String) : IllegalStateException(message)

/**
 * ONNX Runtime's WebGPU engine on Android: a plugin library built in CI (webgpu-ep-android.yml) that
 * drives the phone's GPU through Vulkan, on any maker's chip.
 */
object GpuRuntime {
    private const val LIB = "libonnxruntime_providers_webgpu.so"
    private const val NAME = "clayra-webgpu"
    private var devices: List<OrtEpDevice>? = null

    private fun lib(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, LIB)
    fun shipped(ctx: Context) = lib(ctx).exists()

    @Synchronized private fun devices(ctx: Context): List<OrtEpDevice> {
        devices?.let { return it }
        if (!shipped(ctx)) throw GpuFailed(tr("ספריית ה-GPU חסרה בגרסה הזאת של האפליקציה"))
        val env = OrtEnvironment.getEnvironment()
        env.registerExecutionProviderLibrary(NAME, lib(ctx).absolutePath)
        val found = env.epDevices.filter { "webgpu" in it.epName.lowercase(Locale.US) }.take(1)
        if (found.isEmpty()) throw GpuFailed(tr("לא נמצא GPU מתאים בטלפון הזה. בחר אוטומטי או CPU ונסה שוב."))
        CrashLog.log("GPU engine registered: ${found.joinToString { "${it.epName} ${it.device}" }}")
        return found.also { devices = it }
    }

    /** Options for a session that runs whole on the GPU: a silent move of some steps to the CPU would only copy back and forth. */
    fun options(ctx: Context): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        addExecutionProvider(devices(ctx), emptyMap())
        addConfigEntry("session.disable_cpu_ep_fallback", "1")
    }

    fun cpuOptions(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        // Every open part would otherwise keep its working memory (~220 MB) after a run; no slower without (measured).
        setCPUArenaAllocator(false)
        // Several parts stay open, each with its own threads: idle ones must not spin on the cores in use.
        addConfigEntry("session.force_spinning_stop", "1")
    }

    val threads: Int by lazy {
        val khz = (0 until 16).mapNotNull { i ->
            runCatching { File("/sys/devices/system/cpu/cpu${i}/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }
        ProcessorRules.cpuThreads(khz, Runtime.getRuntime().availableProcessors())
            .also { CrashLog.log("CPU threads for Turbo: ${it} (core speeds ${khz.map { k -> k / 1000 }} MHz)") }
    }

    // ---- the check before the first use

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("gpu_check", Context.MODE_PRIVATE)
    /** Checked again after an app update or an Android update (a new driver). */
    private fun stamp() = "${BuildConfig.VERSION_CODE}/${android.os.Build.FINGERPRINT}"

    /**
     * The graphs the GPU runs: "gpu" (half precision), or "cpu" (the full-precision graphs, also fine on a GPU:
     * slower, more memory) where the driver has no 16-bit arithmetic or gets it wrong.
     */
    fun flavor(ctx: Context): String = prefs(ctx).getString("flavor", null) ?: "gpu"

    /** true = the GPU computed the check right, false = wrong or refused, null = not checked yet. */
    fun verdict(ctx: Context): Boolean? = prefs(ctx).takeIf { it.getString("stamp", null) == stamp() && it.contains("ok") }?.getBoolean("ok", false)
    fun forget(ctx: Context) = prefs(ctx).edit().clear().apply()
    fun fail(ctx: Context) = prefs(ctx).edit().putString("stamp", stamp()).putBoolean("ok", false).apply()

    /**
     * Runs a small graph with every kind of step Turbo has (assets/turbo_check_*.onnx, made by
     * convert/turbo_portable.py --self-check) on the GPU and on the CPU and compares. Throws when the
     * GPU can't run it or gets it wrong; the answer is kept, so this runs once per app version.
     */
    fun check(ctx: Context) {
        if (verdict(ctx) == true) return
        try {
            val x = FloatArray(CHECK_TOKENS * CHECK_WIDTH) { i -> sin(i * 0.7310585 + (i / CHECK_WIDTH) * 0.137).toFloat() }
            val env = OrtEnvironment.getEnvironment()
            fun run(asset: String, o: OrtSession.SessionOptions): List<FloatArray> =
                env.createSession(ctx.assets.open(asset).use { it.readBytes() }, o).use { s ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, CHECK_TOKENS.toLong(), CHECK_WIDTH.toLong())).use { t ->
                        s.run(mapOf("x" to t)).use { r ->
                            r.map { (_, v) -> (v as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } } }
                        }
                    }
                }
            val want = run("turbo_check_cpu.onnx", cpuOptions())
            /** Whether the GPU gets [flavor]'s graph right; the reason it could not run goes to the log. */
            fun right(flavor: String): Boolean = runCatching {
                val t0 = System.nanoTime()
                val got = run("turbo_check_${flavor}.onnx", options(ctx))
                val errors = want.indices.map { ProcessorRules.relativeError(want[it], got[it]) }
                CrashLog.log("GPU check (${flavor} graph): errors ${errors.joinToString { "%.5f".format(Locale.US, it) }} in %.1fs"
                    .format(Locale.US, (System.nanoTime() - t0) / 1e9))
                errors.withIndex().all { (i, e) -> e <= ProcessorRules.CHECK_LIMITS[i] }
            }.onFailure { CrashLog.error("GPU check (${flavor} graph)", it) }.getOrDefault(false)
            devices(ctx)  // no library or no GPU: that reason, not a wrong result
            val flavor = listOf("gpu", "cpu").firstOrNull { right(it) } ?: throw GpuFailed(tr("ה-GPU בטלפון הזה לא מחשב את המודל נכון. בחר אוטומטי או CPU ונסה שוב."))
            prefs(ctx).edit().putString("stamp", stamp()).putString("flavor", flavor).putBoolean("ok", true).apply()
        } catch (e: Exception) {
            CrashLog.error("GPU check", e)
            fail(ctx)
            throw e
        }
    }

    const val CHECK_TOKENS = 700
    const val CHECK_WIDTH = 64
}
