package com.triposr.mobile

import android.content.Context
import android.graphics.Bitmap
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The swappable image-to-3D step. Every model in [Generator] (the registry: id, name, license,
 * pack, family) runs through a [ModelEngine]: TRIPLANE models through [TriplaneModel] (TripoEngine),
 * DIFFUSION models through [DiffusionModel] (SgEngine). AppState only talks to this interface.
 */

/** One generation's settings and callbacks, the same for every model. */
class EngineJob(
    /** The processor the user picked; null = automatic. */
    val choice: Backend?,
    val quality: Quality,
    val smooth: Boolean,
    /** (stage, progress within it, status line shown to the user). */
    val stage: (Stage, Float, String) -> Unit,
    val cancelled: () -> Boolean,
    /** Called before a processor is tried, so a native crash can be traced to it. */
    val onAttempt: (Backend) -> Unit,
    /** A diffusion model draws a random seed for this run only ("try another seed"), whatever the setting says. */
    val newSeed: Boolean = false,
    /** The seed for models that start from noise (several versions of one photo, Variants.kt); null = the model's usual one. */
    val seed: Long? = null,
)

/** What a model made, and where it actually ran. */
class EngineResult(val mesh: Mesh, val timings: Map<Stage, Double>, val backend: Backend, val quality: String)

interface ModelEngine : AutoCloseable {
    val model: Generator

    /** Opens what can be opened before the picture is ready (the LOAD stage). Throws a message for the user when it can't. */
    suspend fun load(job: EngineJob) {}

    /** Image (as prepared for the create screen: framed and cut out) to mesh. */
    fun generate(job: EngineJob, input: Preview): EngineResult

    override fun close() {}
}

/** "Download the model first", worded for the model. */
private fun missingPack(g: Generator) =
    if (g == Generator.TRIPOSR) tr("צריך להוריד את המודל קודם (מסך הבית)")
    else tr("צריך להוריד קודם את {0} (הגדרות › מודלים ומעבדים)", g.label)

/**
 * TripoSR and models exported the same way (Stable Fast 3D). TripoSR uses the app's shared
 * [TripoEngine] ([shared], which also holds the background remover, sessions kept between runs);
 * the others open their own, from their pack's config.
 */
class TriplaneModel(private val ctx: Context, override val model: Generator, private val shared: (() -> TripoEngine)? = null) : ModelEngine {
    private var own: TripoEngine? = null

    private fun engine(): TripoEngine = shared?.invoke() ?: own ?: TripoEngine(ctx, TriplaneConfig.read(ctx, model)).also { own = it }

    override suspend fun load(job: EngineJob) {
        job.stage(Stage.LOAD, 0f, Stage.LOAD.label)
        if (!model.ready(ctx)) throw IllegalStateException(missingPack(model))
        val chain = if (model == Generator.TRIPOSR) {
            if (job.choice == null && !Capabilities.probed(ctx)) {
                Capabilities.probe(ctx) { job.stage(Stage.LOAD, 0.2f, it) }
            }
            Capabilities.chain(ctx, job.choice)
        } else if (BuildConfig.LAB) {
            // The lab app has no TripoSR graphs to test the processors with, and Stable Fast 3D's encoder exists
            // only as NPU graphs: the NPU, where this chip has the pack (DeviceProfile), else the reason.
            if (engine().cfg.npu(ctx) == null) throw IllegalStateException(model.unavailableReason(ctx) ?: tr("המודל הזה רץ רק על ה-NPU"))
            listOf(Backend.NPU)
        } else {
            // The processor test ran TripoSR's graphs; this model's NPU graphs are its own pack's.
            val r = Capabilities.results(ctx)
            val choice = job.choice
            val npu = engine().cfg.npu(ctx) != null && Capabilities.isSnapdragon() && !AppState.crashedBefore(Backend.NPU)
            if (choice != null) listOf(choice, Backend.CPU).distinct()
            else ((if (npu) listOf(Backend.NPU) else emptyList()) +
                Backend.entries.filter { it != Backend.NPU && r[it]?.support == Support.OK } + Backend.CPU).distinct()
        }
        CrashLog.log("Backend chain: ${chain} (${Capabilities.describe(ctx)})")
        engine().load(chain, onStatus = { job.stage(Stage.LOAD, 0.5f, it) }, onAttempt = job.onAttempt)
    }

    override fun generate(job: EngineJob, input: Preview): EngineResult {
        val eng = engine()
        val cfg = eng.cfg
        // Texture baking costs one decoder pass per texel: 4M texels on NPU/GPU, 1M on the CPU.
        val textureSize = when {
            !Settings.bakeTexture(ctx) -> 0
            eng.encoderBackend == Backend.CPU -> 1024
            else -> model.plan(ctx)?.textureMax ?: 2048
        }
        val smoothIterations = Settings.smoothStrength(ctx)
        val density = cfg.densityThreshold ?: Settings.densityThreshold(ctx)
        CrashLog.log("Advanced: smooth=${smoothIterations} density=${density}")
        val chw = encoderInput(cfg, input)
        val out = eng.reconstruct(chw, job.quality.resolution, job.smooth, textureSize,
            smoothIterations, density, checkField = cfg.sampler != null && Settings.checkField(ctx), seed = job.seed ?: 0L,
            progress = { s, p -> job.stage(s, p, s.label) },
            cancelled = job.cancelled)
        return EngineResult(out.mesh, out.timings, eng.encoderBackend,
            job.quality.label + (out.fieldCheck?.let { " · ${it}" } ?: "") +
                (if (cfg.pointDiffusion != null && PointSampler.fast(ctx)) tr(" · נקודות מהירות") else "") + (job.seed?.takeIf { it != 0L }?.let { tr(" · וריאציה {0}", it) } ?: ""))
    }

    override fun close() {
        own?.close()
        own = null
    }

    companion object {
        /** The picture as the encoder reads it: framed for the model, at its input size, CHW, normalised. */
        fun encoderInput(cfg: TriplaneConfig, input: Preview): FloatArray {
            // SPAR3D frames the object smaller (crop box 1.3 times the object) than the preview's 0.85.
            val source = input.cut?.takeIf { kotlin.math.abs(cfg.objectShare - 0.85f) > 1e-3f }
                ?.let { Preprocess.frameForeground(it, cfg.imageSize, cfg.objectShare) } ?: input.framed
            val frame = source.let { f ->
                if (f.width == cfg.imageSize && f.height == cfg.imageSize) f else Bitmap.createScaledBitmap(f, cfg.imageSize, cfg.imageSize, true)
            }
            val chw = Preprocess.toChw(frame)
            val mean = cfg.mean; val std = cfg.std
            if (mean != null && std != null && mean.size >= 3 && std.size >= 3) {
                val plane = cfg.imageSize * cfg.imageSize
                for (ch in 0 until 3) for (i in 0 until plane) chw[ch * plane + i] = (chw[ch * plane + i] - mean[ch]) / std[ch]
            }
            return chw
        }
    }
}

/** TripoSG and models built the same way (Hunyuan3D-2mini), on the NPU; Turbo also on the GPU or the CPU (TurboProcessor). Its graphs stay open between runs while RAM allows (NpuPool). */
class DiffusionModel(private val ctx: Context, override val model: Generator) : ModelEngine {
    override suspend fun load(job: EngineJob) {
        // TripoSG is only offered once installed (Settings.generator); the others say what is missing.
        if (model != Generator.TRIPOSG && !model.ready(ctx)) throw IllegalStateException(missingPack(model))
    }

    override fun generate(job: EngineJob, input: Preview): EngineResult {
        if (model != Generator.HUNYUAN_TURBO) return generate(job, input, Backend.NPU)
        val chain = ProcessorRules.chain(TurboProcessor.choice, TurboProcessor.current)
        for ((k, b) in chain.withIndex()) {
            try {
                // A crash inside a GPU driver kills the app: written down first, so the next launch skips the GPU.
                if (b != Backend.NPU) job.onAttempt(b)
                if (b == Backend.GPU) GpuRuntime.check(ctx)
                return generate(job, input, b)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only what the GPU itself did wrong: "no shape in the picture" is the same on every processor.
                if (k == chain.lastIndex || !(e is GpuFailed || e is ai.onnxruntime.OrtException)) throw e
                CrashLog.error("${model.label} on the ${b.short}, trying ${chain[k + 1].short}", e)
                GpuRuntime.fail(ctx)
                NpuPool.closeAll("${b.short} failed")
                TurboProcessor.refresh(ctx)
            }
        }
        throw IllegalStateException("no processor")
    }

    private fun generate(job: EngineJob, input: Preview, backend: Backend): EngineResult {
        val cut = input.cut ?: throw IllegalStateException("no cut-out")
        val tripoSG = model == Generator.TRIPOSG
        // The device profile's limits (lab app); TripoSG keeps SgEngine's defaults.
        val plan = model.plan(ctx)
        plan?.let { CrashLog.log("Profile ${model.id}: max triangles ${it.maxTriangles}, texture ≤${it.textureMax}, kept DiT parts ~${it.keptParts}, lowered ${it.lowered}") }
        return SgEngine(ctx, model, backend).use { sg ->
            val turbo = model == Generator.HUNYUAN_TURBO
            val steps = when {
                tripoSG -> Settings.sgSteps(ctx)
                turbo && sg.config.pcmTimesteps > 0 -> Goals.turboSteps(ctx)
                else -> sg.config.defaultSteps
            }
            if (turbo) sg.guidance = Settings.turboGuidance(ctx)
            // Never 0 when drawn: 0 is the fixed seed, and "another seed" must give another shape.
            val seed = job.seed ?: if (!tripoSG && (Settings.randomSeed(ctx) || job.newSeed)) 1L + java.util.Random().nextInt(999_999) else 0L
            CrashLog.log("${model.label}: steps ${steps}, guidance ${sg.guidance}, seed ${seed}")
            val smart = tripoSG && Settings.sgGuidanceInterval(ctx)
            val out = sg.generate(cut, steps, seed = seed, smoothIterations = if (job.smooth) Settings.smoothStrength(ctx) else 0,
                guidanceInterval = smart, texture = Settings.bakeTexture(ctx),
                progress = { s, p -> job.stage(s, p, s.label) }, cancelled = job.cancelled,
                maxTriangles = plan?.maxTriangles ?: SgEngine.MAX_TRIANGLES, maxTexture = plan?.textureMax ?: 3072)
            val quality = if (tripoSG) tr("TripoSG · {0} צעדים", steps) + (if (smart) tr(" · הכוונה חכמה") else "")
                else tr("{0} · {1} צעדים", model.label, steps) +
                    (if (turbo && sg.guidance != sg.config.guidance) tr(" · חדות {0}", "%.1f".format(Locale.US, sg.guidance)) else "") +
                    (if (seed != 0L) tr(" · וריאציה {0}", seed) else "")
            EngineResult(out.mesh, out.timings, backend, quality)
        }
    }
}

object Engines {
    private const val RUNS = 12

    /** A [ModelEngine] for [g]. TripoSR runs on [shared] (the app's TripoEngine). */
    fun create(ctx: Context, g: Generator, shared: () -> TripoEngine): ModelEngine = when {
        g == Generator.TRIPOSR -> TriplaneModel(ctx, g, shared)
        g.family == Family.TRIPLANE -> TriplaneModel(ctx, g)
        else -> DiffusionModel(ctx, g)
    }

    /** Where a diffusion model runs: the NPU; Turbo where [TurboProcessor] says. */
    fun backendOf(g: Generator): Backend = if (g == Generator.HUNYUAN_TURBO) TurboProcessor.current else Backend.NPU

    /** The processor to show before a run has started. */
    fun expected(ctx: Context, g: Generator, choice: Backend?): Backend =
        if (g.family == Family.DIFFUSION || BuildConfig.LAB) backendOf(g) else choice ?: Capabilities.best(ctx)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("engine_runs", Context.MODE_PRIVATE)

    /**
     * One line per finished (or failed) generation, for the report and the model comparison:
     * engine id, the processor that actually ran, total and per-stage seconds, triangles.
     */
    fun record(ctx: Context, g: Generator, backend: Backend?, timings: Map<String, Double>, seconds: Double,
               triangles: Int, quality: String, error: String? = null): String {
        val stages = timings.entries.joinToString(" ") { "%s=%.2f".format(Locale.US, it.key, it.value) }
        val line = "%s engine=%s backend=%s total=%.1fs %s tri=%d quality=%s%s".format(Locale.US,
            SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date()), g.id, backend?.short ?: "-", seconds, stages,
            triangles, quality, if (error != null) " FAILED: ${error.take(160)}" else "")
        CrashLog.log("ENGINE RUN ${line}")
        val old = prefs(ctx).getString("runs", "").orEmpty().lines().filter { it.isNotBlank() }
        prefs(ctx).edit().putString("runs", (old + line).takeLast(RUNS).joinToString("\n")).apply()
        // Automatic goes by which of the GPU and the CPU was really faster here.
        if (g == Generator.HUNYUAN_TURBO && backend != Backend.NPU) runCatching { TurboProcessor.refresh(ctx) }
        return line
    }

    /**
     * Create screen, with a picture and a model chosen (lab app's NPU models): opens the model's first
     * encoder graph ahead into the warm pool (NpuPool.preload), unless the picture's encoder output is
     * already cached (EncoderCache) or RAM is short. A run then finds it open.
     */
    fun preload(ctx: Context, g: Generator, input: Preview, running: Boolean) {
        if (!BuildConfig.LAB || !g.ready(ctx) || g.unavailableReason(ctx) != null) return
        when (g.family) {
            Family.TRIPLANE -> {
                val cfg = TriplaneConfig.read(ctx, g)
                if (cfg.npuChip == null) return
                // No sessions: only the config, used to find the graph and the cache key.
                TripoEngine(ctx, cfg).preload(TriplaneModel.encoderInput(cfg, input), running)
            }
            Family.DIFFUSION -> {
                val cut = input.cut ?: return
                // The GPU is checked, with the crash guard on, when a run starts: never opened ahead of that.
                if (backendOf(g) == Backend.GPU && GpuRuntime.verdict(ctx) != true) return
                SgEngine(ctx, g, backendOf(g)).use { it.preload(cut, running) }
            }
        }
    }

    /** The last generations, oldest first. */
    fun recentRuns(ctx: Context): List<String> = prefs(ctx).getString("runs", "").orEmpty().lines().filter { it.isNotBlank() }

    fun describe(ctx: Context) = Generator.entries.joinToString(", ") { g ->
        "${g.id}=${when { g.ready(ctx) -> "ready"; g.offered(ctx) -> "missing"; else -> "n/a" }}"
    }
}
