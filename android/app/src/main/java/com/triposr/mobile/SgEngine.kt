package com.triposr.mobile

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.util.Random
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * TripoSG (VAST-AI, MIT weights) on the NPU: the graphs exported by convert/export_triposg.py and
 * compiled in CI for this chip. DINOv2 encodes the picture, the DiT turns noise into 2048 shape
 * tokens over [steps] flow-matching steps (with and without the image, for guidance), and the
 * VAE's occupancy field is sampled coarse-to-fine: a 64³ grid, then only near the surface at
 * 128³ and 256³. Geometry only, no colors.
 *
 * Other models built the same way (DINOv2-style encoder, DiT in parts, VAE kv + query) run here too
 * ([model], e.g. Hunyuan3D-2mini): their graphs are named "<engine id>_dino", "<id>_dit0".."<id>_ditN",
 * "<id>_vae_kv", "<id>_vae_query" and their config is "<id>_config.json" (see [Config]).
 */
class SgEngine(private val context: Context, val model: Generator = Generator.TRIPOSG) : AutoCloseable {
    companion object {
        const val CONFIG = "sg_config.json"
        /** The DiT is split into this many parts (3 blocks each), see DIT_PARTS in export_triposg.py. */
        const val DIT_PARTS = 7
        val GRAPHS = listOf("sg_dino") + (0 until DIT_PARTS).map { "sg_dit${it}" } + listOf("sg_vae_kv", "sg_vae_query")
        /** Probe variants (batch x blocks, h = fp16 weights), see triposg-probe.yml. */
        val PROBES = listOf("b1x1", "b2x1", "b1x3", "b1x3h")
        /**
         * Hunyuan3D-2 ConsistencyFlowMatchEulerDiscreteScheduler, as convert/export_hunyuan_mini.py
         * sigmas_for: pcm points of linspace(0, 1, 1000) (index 0, then k·1000/pcm − 1), the
         * floor(i·pcm/steps)-th of them for step i, then 1. 5 steps, pcm 100: 0, 199/999, 399/999,
         * 599/999, 799/999, 1. Every step is a denoiser call (nothing to skip).
         */
        fun consistencySigmas(steps: Int, pcm: Int, train: Int = 1000): DoubleArray {
            val ratio = train / pcm
            val euler = IntArray(pcm) { k -> if (k == 0) 0 else Math.round((k * ratio).toDouble()).toInt() - 1 }
            return DoubleArray(steps + 1) { i ->
                if (i == steps) 1.0
                else (euler[Math.floorDiv(i * pcm, steps)].toDouble() / (train - 1)).toFloat().toDouble()
            }
        }

        const val COARSE = 64
        const val MAX_TRIANGLES = Limits.REF_MAX_TRIANGLES
        /** RAM that must stay free after loading a part (below this Android may kill the app). */
        const val MIN_FREE_MB = Limits.MIN_FREE_MB
        /** A part is only kept loaded across steps while this much RAM stays free. Was 2600 for the
         *  float parts (3x larger); the int8 load test opened all 7 with 1.5 GB still free. */
        const val KEEP_FREE_MB = Limits.KEEP_FREE_MB
        const val LEVELS = 2

        fun filePrefix(model: Generator) = when (model) {
            Generator.TRIPOSG -> "sg"
            Generator.HUNYUAN_MINI, Generator.HUNYUAN_TURBO -> "hn"
            else -> model.id
        }

        fun files(chip: String) = listOf(CONFIG) + GRAPHS.flatMap { listOf("${it}_${chip}_ctx.onnx", "${it}_${chip}_ctx_qnn.bin") }
    }

    /**
     * The pack's config. Required: tokens, latent_channels, width, cond_dim, guidance_scale,
     * default_steps, scheduler.shift, dino.{resize_shortest, crop, rescale, mean, std},
     * vae.{query_chunk, embed_freqs, bounds}, preprocess.padding_ratio, dit_parts[{inputs, outputs}].
     * Optional (TripoSG's value when missing): batch (2), guidance_interval ([0.1, 0.8]),
     * velocity_sign (1: latents += dt·v, with dt = sigma_i − sigma_i+1 > 0; −1 for the opposite sign),
     * scheduler.timestep_scale (1000: the DiT gets sigma·1000), scheduler.flip_sin_to_cos (false),
     * vae.embed_include_pi (false: sin(2^k·x), true: sin(2^k·π·x)), vae.inside_positive (false: the
     * query graph is positive outside, as TripoSG's), vae.latent_scale (1: latents are divided by it
     * before vae_kv).
     */
    class Config(o: JSONObject) {
        val tokens = o.getInt("tokens")
        val channels = o.getInt("latent_channels")
        val width = o.getInt("width")
        val condDim = o.getInt("cond_dim")
        val guidance = o.getDouble("guidance_scale").toFloat()
        /** 2 = both guidance branches in one call; 1 = one branch per call (fits the NPU's memory). */
        val batch = o.optInt("batch", 2)
        /** Sigma range in which the guidance pass runs when the "smart guidance" option is on. */
        val guidanceInterval = o.optJSONArray("guidance_interval")?.let { it.getDouble(0) to it.getDouble(1) } ?: (0.1 to 0.8)
        val defaultSteps = o.getInt("default_steps")
        private val sched = o.getJSONObject("scheduler")
        val shift = sched.getDouble("shift")
        /**
         * Time runs from 0 (noise) up to 1 (shape), as in Hunyuan3D-2 (hn_config.json): sigmas are
         * linspace(0, 1, steps) then 1, and latents += (sigma_i+1 − sigma_i)·v.
         */
        val ascending = sched.optBoolean("ascending", sched.optString("sigmas").startsWith("linspace(0, 1"))
        /** The schedule's last step does nothing (1 → 1): steps − 1 denoiser calls. */
        val skipLast = sched.optBoolean("skip_last_step", false)
        /** Optional "time_embedding" block (Hunyuan): its own size, factor and [cos, sin] order. */
        private val te = o.optJSONObject("time_embedding")
        val timeDim = te?.optInt("dim", 0)?.takeIf { it > 0 } ?: o.getInt("width")
        val timestepScale = te?.optDouble("factor", Double.NaN)?.takeUnless { it.isNaN() } ?: sched.optDouble("timestep_scale", 1000.0)
        val flipSinCos = te?.optString("order")?.trim()?.startsWith("cos") ?: sched.optBoolean("flip_sin_to_cos", false)
        /** Base of the frequencies: 10000 as usual (TripoSG); Hunyuan3D-2's weights use 1000. */
        val maxPeriod = te?.optDouble("max_period", Double.NaN)?.takeUnless { it.isNaN() || it <= 1.0 } ?: 10000.0
        val velocitySign = o.optDouble("velocity_sign", if (ascending) -1.0 else 1.0).toFloat()
        /** "cfg": with and without the image, mixed by guidance_scale. "embedded": one call, the scale goes in as gemb. */
        val embeddedGuidance = o.optString("guidance_mode", "cfg") == "embedded"
        /** DINOv2 split into parts (Hunyuan): graph names in order; empty = one "<prefix>_dino" graph. */
        val dinoParts = o.optJSONArray("dino_parts")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("file") } } ?: emptyList()
        private val dino = o.getJSONObject("dino")
        val resize = dino.getInt("resize_shortest")
        val crop = dino.getInt("crop")
        val rescale = dino.getDouble("rescale").toFloat()
        val mean = FloatArray(3) { dino.getJSONArray("mean").getDouble(it).toFloat() }
        val std = FloatArray(3) { dino.getJSONArray("std").getDouble(it).toFloat() }
        private val vae = o.getJSONObject("vae")
        val chunk = vae.getInt("query_chunk")
        val freqs = vae.getInt("embed_freqs")
        val bounds = vae.getDouble("bounds").toFloat()
        val includePi = vae.optBoolean("embed_include_pi", false)
        val insidePositive = vae.optBoolean("inside_positive", false)
        val latentScale = vae.optDouble("latent_scale", 1.0).toFloat()
        /** Margin on each side of the object, as a fraction of its longer side. Hunyuan gives border_ratio
         *  instead: the object fills (1 − border) of the square, so the margin is border / (2·(1 − border)). */
        val padding = o.getJSONObject("preprocess").let { p ->
            if (p.has("padding_ratio")) p.getDouble("padding_ratio").toFloat()
            else p.getDouble("border_ratio").let { b -> (b / (2 * (1 - b))).toFloat() }
        }
        /** Per DiT part: input and output names in order. */
        val parts = o.getJSONArray("dit_parts").let { a ->
            (0 until a.length()).map { i ->
                val p = a.getJSONObject(i)
                fun names(k: String) = p.getJSONArray(k).let { n -> (0 until n.length()).map { n.getString(it) } }
                names("inputs") to names("outputs")
            }
        }

        /** A schedule given point by point (Hunyuan Turbo's consistency schedule): steps + 1 values. */
        val sigmaList: DoubleArray? = sched.optJSONArray("sigma_list")?.let { a -> DoubleArray(a.length()) { a.getDouble(it) } }

        /** Turbo's consistency schedule (pcm_timesteps of 1000 training steps): any step count, see [consistencySigmas]. */
        val pcmTimesteps = sched.optInt("pcm_timesteps", 0)
        /**
         * Flow-matching sigmas for [steps] steps (shifted linear schedule), plus a final 0; ascending: linspace(0, 1, steps) plus 1.
         * A pack with [sigmaList] runs that schedule at its own step count; other counts follow [pcmTimesteps] when given.
         */
        fun sigmas(steps: Int): DoubleArray = sigmaList?.let { l ->
            if (l.size == steps + 1) return@let l.copyOf()
            if (pcmTimesteps > 0) return@let consistencySigmas(steps, pcmTimesteps)
            throw IllegalStateException("schedule has ${l.size - 1} steps, asked for ${steps}")
        } ?: if (ascending) DoubleArray(steps + 1) { i -> if (i >= steps - 1) 1.0 else i.toDouble() / (steps - 1) }
        else DoubleArray(steps + 1) { i ->
            if (i == steps) 0.0 else (1.0 - i.toDouble() / steps).let { t -> shift * t / (1 + (shift - 1) * t) }
        }

        /** Denoiser evaluations per run. */
        fun calls(steps: Int) = if (skipLast) steps - 1 else steps
    }

    private val env = OrtEnvironment.getEnvironment()
    /** Name in logs and messages ("TripoSG" for TripoSG, so its logs read as before). */
    private val tag = model.label
    /** File prefix: "sg" for TripoSG, "hn" for Hunyuan3D-2mini (export_hunyuan_mini.py), the engine id for the others. */
    private val prefix = filePrefix(model)
    private fun g(name: String) = "${prefix}_${name}"
    private val chip = NpuPack.packChip(model.id) ?: throw IllegalStateException(
        if (BuildConfig.LAB) model.unavailableReason(context) ?: tr("{0} צריך מעבד Snapdragon 8 Elite", tag) else tr("{0} צריך מעבד Snapdragon 8 Elite", tag))
    val config = Config(JSONObject(ModelStore.file(context, model.pack, if (model == Generator.TRIPOSG) CONFIG else g("config.json")).readText()))
    /** DiT parts in this pack (TripoSG: always [DIT_PARTS]). */
    private val nParts = config.parts.size
    private val dinoGraphs = config.dinoParts.ifEmpty { listOf(g("dino")) }
    private val graphs = dinoGraphs + (0 until nParts).map { g("dit${it}") } + listOf(g("vae_kv"), g("vae_query"))
    /** Inputs some exports take besides temb: the raw timestep and the guidance scale. */
    private val ditInputs = config.parts.flatMap { it.first }.toSet()
    /** Guidance strength for this run: the pack's guidance_scale unless the user set another (Turbo). */
    var guidance: Float = config.guidance

    private fun checkParts() {
        if (nParts == 0 || (model == Generator.TRIPOSG && nParts != DIT_PARTS))
            throw IllegalStateException(tr("חבילת {0} לא תואמת לגרסת האפליקציה, עדכן אחד מהם", tag))
    }

    /** "timestep" ([batch]: sigma·timestep_scale), "guidance" ([batch]) and "gemb" (the guidance scale's
     *  time embedding, [batch, timeDim]) feeds, for the exports that take them. */
    private fun extraFeeds(sigma: Double, batch: Int): Map<String, OnnxTensor> {
        val m = HashMap<String, OnnxTensor>()
        if ("gemb" in ditInputs) m["gemb"] = tensor(timestepEmbedding(guidance * config.timestepScale).copyOf(batch * config.timeDim),
            batch.toLong(), config.timeDim.toLong())
        if ("timestep" in ditInputs) m["timestep"] = tensor(FloatArray(batch) { (sigma * config.timestepScale).toFloat() }, batch.toLong())
        if ("guidance" in ditInputs) m["guidance"] = tensor(FloatArray(batch) { guidance }, batch.toLong())
        return m
    }

    private val activity = context.getSystemService(android.app.ActivityManager::class.java)
    private fun freeMb() = android.app.ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }.availMem shr 20
    private fun partMb(graph: String) = ModelStore.file(context, model.pack, "${graph}_${chip}_ctx_qnn.bin").length() shr 20

    private fun open(graph: String): OrtSession {
        val f = ModelStore.file(context, model.pack, "${graph}_${chip}_ctx.onnx")
        if (!f.exists()) throw IllegalStateException(tr("חבילת {0} לא הורדה ({1})", tag, f.name))
        val opts = OrtSession.SessionOptions()
        opts.addQnn(TripoEngine.qnnOptions(Backend.NPU))
        val t0 = System.nanoTime()
        return env.createSession(f.absolutePath, opts).also {
            CrashLog.log("${tag}: opened ${graph} in %.1fs".format((System.nanoTime() - t0) / 1e9))
        }
    }

    private fun graphFile(graph: String) = ModelStore.file(context, model.pack, "${graph}_${chip}_ctx.onnx")

    /** The models that run [fileName]: this one, and for a shared file (hn_dino*) the packs that share it. */
    private fun usersOf(fileName: String): Set<String> = setOf(model.id) +
        (if (model.pack.shared(fileName)) Generator.entries.filter { it.pack in model.pack.sharesWith() }.map { it.id } else emptyList())

    /** [graph] through the warm pool ([NpuPool]): kept open between runs while RAM allows. */
    private fun lease(graph: String, wantFreeMb: Long? = null): NpuPool.Lease {
        val f = graphFile(graph)
        if (!f.exists()) throw IllegalStateException(tr("חבילת {0} לא הורדה ({1})", tag, f.name))
        return NpuPool.lease(context, f, usersOf(f.name), tag, wantFreeMb) { open(graph) }
    }

    /**
     * The [EncoderCache] key of the prepared picture [input]: the DINO graphs' files and the exact input.
     * Hunyuan and Turbo run the same hn_dino files, so they share an entry when their inputs match.
     */
    fun encoderCacheKey(input: FloatArray): String =
        EncoderCacheKey.of("dino", dinoGraphs.flatMap { listOf(graphFile(it), ModelStore.file(context, model.pack, "${it}_${chip}_ctx_qnn.bin")) }
            .map(EncoderCacheKey::fingerprint), input, longArrayOf(1, 3, config.crop.toLong(), config.crop.toLong()))

    /** Opens the first DINO graph ahead into the pool (create screen), unless [cut] is cached or RAM is short. */
    fun preload(cut: Bitmap, running: Boolean): Boolean {
        val first = dinoGraphs.first()
        val f = graphFile(first).takeIf { it.exists() } ?: return false
        val cached = EncoderCache.has(context, encoderCacheKey(prepare(cut)))
        return NpuPool.preload(context, f, usersOf(f.name), tag, running, cached) { open(first) }
    }

    /** Per DiT part: opens, seconds opening, seconds running, calls (for the log after denoising). */
    private val ditOpens by lazy { IntArray(nParts) }
    private val ditOpenS by lazy { DoubleArray(nParts) }
    private val ditRunNs by lazy { LongArray(nParts) }
    private val ditCalls by lazy { IntArray(nParts) }

    private fun logDitParts() = CrashLog.log("${tag} DiT parts: " + (0 until nParts).joinToString("; ") { i ->
        "dit${i} open ${ditOpens[i]}x %.2fs run %.2fs (%d calls)".format(java.util.Locale.US, ditOpenS[i], ditRunNs[i] / 1e9, ditCalls[i])
    })

    /**
     * Diagnostic: opens the NPU graphs one after another and keeps them open, to find how many
     * fit at once, then retries a failed one alone. Each line goes to the report.
     */
    fun loadTest(): String {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        fun freeMb() = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem shr 20
        val lines = ArrayList<String>()
        fun line(t: String) { lines += t; CrashLog.log("${tag} load test: ${t}") }
        NpuPool.closeAll("load test")
        line("free RAM ${freeMb()} MB")
        val open = ArrayList<OrtSession>()
        var failed: String? = null
        try {
            for (g in graphs) {
                val size = ModelStore.file(context, model.pack, "${g}_${chip}_ctx_qnn.bin").length() shr 20
                if (freeMb() - size < MIN_FREE_MB) { line("${g} (${size} MB): not tried, only ${freeMb()} MB RAM free"); break }
                val r = runCatching { open(g) }
                r.onSuccess { open += it; line("${g} (${size} MB): OK, ${open.size} open, free ${freeMb()} MB") }
                r.onFailure { line("${g} (${size} MB): FAILED with ${open.size} open: ${it.message?.take(160)}") }
                if (r.isFailure) { failed = g; break }
            }
        } finally {
            open.forEach { it.close() }
        }
        failed?.let { g ->
            line("free after closing ${freeMb()} MB")
            runCatching { open(g).close() }
                .onSuccess { line("${g} alone: OK") }
                .onFailure { line("${g} alone: FAILED: ${it.message?.take(160)}") }
        }
        if (model == Generator.TRIPOSG && ModelStore.isReady(context, ModelStore.SG_PROBE)) for (p in PROBES) {
            val g = "sg_probe_${p}"
            val size = ModelStore.file(context, "${g}_${chip}_ctx_qnn.bin").length() shr 20
            runCatching { open(g).close() }
                .onSuccess { line("${g} (${size} MB): OK") }
                .onFailure { line("${g} (${size} MB): FAILED: ${it.message?.substringAfterLast("Error code:")?.take(60)}") }
        }
        return lines.joinToString("\n")
    }

    /** Summary of a tensor for the report: NaNs, range, mean of |x|. */
    private fun stats(a: FloatArray): String {
        var nan = 0; var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE; var sum = 0.0
        for (v in a) if (v.isNaN() || v.isInfinite()) nan++ else { if (v < lo) lo = v; if (v > hi) hi = v; sum += abs(v) }
        return "n=${a.size} bad=${nan} min=%.3g max=%.3g mean|x|=%.3g".format(lo, hi, sum / maxOf(1, a.size - nan))
    }

    private fun tensor(data: FloatArray, vararg shape: Long) = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    private fun OrtSession.Result.floats(i: Int = 0): FloatArray =
        (get(i) as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }

    // ------------------------------------------------------------------ image

    /**
     * Like TripoSG's prepare_image: crop to the object (alpha), white background, pad 10% and
     * to a square, then the DINOv2 processor's resize + centre crop and normalisation. CHW floats.
     */
    fun prepare(cut: Bitmap): FloatArray {
        val c = config
        val w = cut.width; val h = cut.height
        val px = IntArray(w * h).also { cut.getPixels(it, 0, w, 0, 0, w, h) }
        var x1 = w; var y1 = h; var x2 = -1; var y2 = -1
        for (y in 0 until h) for (x in 0 until w) if (Color.alpha(px[y * w + x]) > 127) {
            if (x < x1) x1 = x; if (x > x2) x2 = x; if (y < y1) y1 = y; if (y > y2) y2 = y
        }
        if (x2 < 0) { x1 = 0; y1 = 0; x2 = w - 1; y2 = h - 1 }
        val bw = x2 - x1 + 1; val bh = y2 - y1 + 1
        val side = (maxOf(bw, bh) * (1 + 2 * c.padding)).toInt()
        val square = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        Canvas(square).apply {
            drawColor(Color.WHITE)
            drawBitmap(Bitmap.createBitmap(cut, x1, y1, bw, bh), ((side - bw) / 2).toFloat(), ((side - bh) / 2).toFloat(),
                Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val scaled = Bitmap.createScaledBitmap(square, c.resize, c.resize, true)
        val o = (c.resize - c.crop) / 2
        val img = Bitmap.createBitmap(scaled, o, o, c.crop, c.crop)
        val n = c.crop * c.crop
        val p = IntArray(n).also { img.getPixels(it, 0, c.crop, 0, 0, c.crop, c.crop) }
        val out = FloatArray(3 * n)
        for (i in 0 until n) {
            out[i] = (Color.red(p[i]) * c.rescale - c.mean[0]) / c.std[0]
            out[n + i] = (Color.green(p[i]) * c.rescale - c.mean[1]) / c.std[1]
            out[2 * n + i] = (Color.blue(p[i]) * c.rescale - c.mean[2]) / c.std[2]
        }
        return out
    }

    // ------------------------------------------------------------------ embeddings (fp32 on the CPU)

    /** diffusers Timesteps(width, flip_sin_to_cos=False, shift 0): [sin, cos], twice (batch 2). */
    private fun timestepEmbedding(t: Double): FloatArray {
        val dim = config.timeDim; val half = dim / 2
        val out = FloatArray(2 * dim)
        for (i in 0 until half) {
            val a = t * exp(-ln(config.maxPeriod) * i / half)
            if (config.flipSinCos) { out[i] = cos(a).toFloat(); out[half + i] = sin(a).toFloat() }
            else { out[i] = sin(a).toFloat(); out[half + i] = cos(a).toFloat() }
        }
        System.arraycopy(out, 0, out, dim, dim)
        return out
    }

    /** [x, sin(2^k x), cos(2^k x)] per point, as in FrequencyPositionalEmbedding. */
    private fun embedPoint(x: Float, y: Float, z: Float, out: FloatArray, at: Int) {
        val f = config.freqs
        val pi = if (config.includePi) Math.PI else 1.0
        out[at] = x; out[at + 1] = y; out[at + 2] = z
        var o = at + 3
        for (k in 0..2) {
            val p = (if (k == 0) x else if (k == 1) y else z).toDouble()
            for (j in 0 until f) out[o++] = sin(p * (1 shl j) * pi).toFloat()
        }
        for (k in 0..2) {
            val p = (if (k == 0) x else if (k == 1) y else z).toDouble()
            for (j in 0 until f) out[o++] = cos(p * (1 shl j) * pi).toFloat()
        }
    }

    // ------------------------------------------------------------------ pipeline

    /** [maxTriangles] and [maxTexture]: the device profile's limits (DeviceProfile.plan); the defaults are the S25 Ultra's. */
    fun generate(cut: Bitmap, steps: Int, seed: Long, smoothIterations: Int, guidanceInterval: Boolean = false, texture: Boolean = true, progress: (Stage, Float) -> Unit,
                 cancelled: () -> Boolean, maxTriangles: Int = MAX_TRIANGLES, maxTexture: Int = 3072): TripoEngine.Output {
        val c = config
        val timings = LinkedHashMap<Stage, Double>()
        fun <T> timed(stage: Stage, block: () -> T): T {
            if (cancelled()) throw CancellationException()
            progress(stage, 0f)
            val t0 = System.nanoTime()
            val r = block()
            timings[stage] = (System.nanoTime() - t0) / 1e9
            CrashLog.log("${tag} ${stage.name} done in %.2fs".format(timings[stage]))
            return r
        }

        val cond = timed(Stage.ENCODE) {
            // One graph (TripoSG) or a chain of parts (Hunyuan: "image" -> "hidden" -> "hidden_in" ... -> "cond").
            var x = prepare(cut)
            // The same picture again (another seed, step count, sharpness): DINO's output from the cache.
            val key = runCatching { encoderCacheKey(x) }.onFailure { CrashLog.log("${tag}: encoder cache key: ${it.message}") }.getOrNull()
            key?.let { EncoderCache.get(context, it, tag) }?.let { hit -> progress(Stage.ENCODE, 1f); return@timed hit.data }
            var shape = longArrayOf(1, 3, c.crop.toLong(), c.crop.toLong())
            for ((k, name) in dinoGraphs.withIndex()) {
                val lease = lease(name)
                val t1 = System.nanoTime()
                lease.useSession { s ->
                    tensor(x, *shape).use { t ->
                        s.run(mapOf((if (k == 0) "image" else "hidden_in") to t)).use { r ->
                            val o = r.get(0) as OnnxTensor
                            shape = o.info.shape
                            x = o.floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
                        }
                    }
                }
                CrashLog.log("${tag} ${name}: ${lease.openLabel()} run %.2fs".format(java.util.Locale.US, (System.nanoTime() - t1) / 1e9))
                progress(Stage.ENCODE, (k + 1f) / dinoGraphs.size)
            }
            key?.let { EncoderCache.put(context, it, x, shape, tag) }
            x
        }

        val latents = timed(Stage.DENOISE) {
            if (c.batch == 1) denoiseSingle(cond, steps, seed, guidanceInterval, progress, cancelled)
            else denoise(cond, steps, seed, progress, cancelled)
        }

        CrashLog.log("${tag} cond ${stats(cond)}; latents ${stats(latents)}")
        val res = COARSE shl LEVELS
        val field = timed(Stage.FIELD) { field(latents, progress, cancelled) }
        CrashLog.log("${tag} field ${stats(field)}, inside ${"%.1f".format(field.count { it > 0 } * 100.0 / field.size)}%")

        var mesh = timed(Stage.SURFACE) { SurfaceNets.extract(field, res + 1, c.bounds) }
        if (mesh.vertexCount == 0) throw IllegalStateException(tr("{0} לא מצא צורה. נסה תמונה אחרת.", tag))
        CrashLog.log("${tag} surface: ${mesh.vertexCount} vertices, ${mesh.triangleCount} triangles")
        var projection: MeshColor.Projection? = null
        mesh = timed(Stage.COLOR) {
            var m = if (smoothIterations > 0) MeshTools.smooth(mesh, smoothIterations) else mesh
            // Above ~600k triangles the viewer and the print check run out of Java heap.
            if (m.triangleCount > maxTriangles) {
                CrashLog.log("${tag}: ${m.triangleCount} triangles, simplified to the limit ${maxTriangles}")
                m = MeshTools.simplify(m, 1f - maxTriangles.toFloat() / m.triangleCount)
            }
            m.colors = runCatching { MeshColor.project(m, cut).also { projection = it }.let { MeshColor.paint(m, it) } }
                .onFailure { CrashLog.error("${tag} colors", it) }
                .getOrElse { FloatArray(m.positions.size) { 0.82f } }
            m
        }
        // Sharp colors: a texture sampled from the full-size picture.
        val proj = projection
        if (texture && proj != null) mesh = timed(Stage.TEXTURE) {
            runCatching { MeshColor.bake(mesh, proj, maxTexture) }.onFailure { CrashLog.error("${tag} texture", it) }.getOrNull()
                ?: mesh.also { CrashLog.log("${tag} texture skipped: mesh too dense") }
        }
        return TripoEngine.Output(mesh, timings)
    }

    private fun denoise(cond: FloatArray, steps: Int, seed: Long, progress: (Stage, Float) -> Unit,
                        cancelled: () -> Boolean): FloatArray {
        val c = config
        val n = c.tokens * c.channels
        val rnd = Random(seed)
        val lat = FloatArray(n) { rnd.nextGaussian().toFloat() }
        val sig = c.sigmas(steps)
        val condTokens = cond.size / c.condDim
        // Batch 2: [no image, image]. The unconditional branch sees zeros.
        val cond2 = FloatArray(2 * cond.size).also { System.arraycopy(cond, 0, it, cond.size, cond.size) }
        checkParts()
        val leases = ArrayList<NpuPool.Lease>()
        try { for (i in 0 until nParts) leases += lease(g("dit${i}")) } catch (e: Throwable) { leases.forEach { it.discard() }; throw e }
        val sessions = leases.map { it.session }
        try {
            tensor(cond2, 2, condTokens.toLong(), c.condDim.toLong()).use { condT ->
                val both = FloatArray(2 * n)
                val calls = c.calls(steps)
                for (i in 0 until calls) {
                    if (cancelled()) throw CancellationException()
                    val t0 = System.nanoTime()
                    System.arraycopy(lat, 0, both, 0, n); System.arraycopy(lat, 0, both, n, n)
                    val v = tensor(both, 2, c.tokens.toLong(), c.channels.toLong()).use { latT ->
                        tensor(timestepEmbedding(sig[i] * c.timestepScale), 2, c.timeDim.toLong()).use { tembT ->
                            val extra = extraFeeds(sig[i], 2)
                            try { runDit(sessions, latT, tembT, condT, extra) } finally { extra.values.forEach { it.close() } }
                        }
                    }
                    // Guidance, then one Euler step along the predicted flow.
                    val dt = (sig[i] - sig[i + 1]).toFloat() * c.velocitySign
                    for (k in 0 until n) lat[k] += dt * (v[k] + guidance * (v[n + k] - v[k]))
                    if (i == 0) CrashLog.log("${tag} step 1 in %.2fs".format((System.nanoTime() - t0) / 1e9))
                    progress(Stage.DENOISE, (i + 1f) / calls)
                }
            }
        } finally {
            leases.forEach { it.close() }
        }
        return lat
    }

    /**
     * Denoising with batch-1 parts: every part runs twice per step (without and with the image).
     * A batch-2 part does not fit in the NPU's memory, and neither do all seven parts at once, so
     * as many parts as fit stay loaded and the rest are loaded for each step and closed again.
     */
    private fun denoiseSingle(cond: FloatArray, steps: Int, seed: Long, guidanceInterval: Boolean, progress: (Stage, Float) -> Unit,
                              cancelled: () -> Boolean): FloatArray {
        val c = config
        val n = c.tokens * c.channels
        val rnd = Random(seed)
        val lat = FloatArray(n) { rnd.nextGaussian().toFloat() }
        val sig = c.sigmas(steps)
        val condTokens = (cond.size / c.condDim).toLong()
        checkParts()
        val parts = nParts
        val cached = arrayOfNulls<NpuPool.Lease>(parts)
        var budget = parts
        var guidedSteps = 0
        /** The session for part i and whether it must be closed after use. */
        fun session(i: Int): Pair<OrtSession, Boolean> {
            cached[i]?.let { return it.session to false }
            // Kept open from the last run (NpuPool): no RAM needed for it.
            val pooled = NpuPool.isOpen(graphFile(g("dit${i}")))
            val need = if (pooled) 0L else partMb(g("dit${i}"))
            // Graphs kept from earlier (this run's DINO, another run's parts) give way before a DiT part is left out.
            if (!pooled) NpuPool.makeRoom(need + KEEP_FREE_MB, tag, model.id)
            // Each loaded part also takes its size in RAM, and Android kills the app when free
            // memory runs low: drop kept parts until this one fits with a margin.
            while (freeMb() - need < MIN_FREE_MB && cached.any { it != null }) {
                val j = cached.indexOfLast { it != null }
                cached[j]!!.discard(); cached[j] = null
                budget = minOf(budget, cached.count { it != null } + 1)
                CrashLog.log("${tag}: RAM low (${freeMb()} MB free), unloaded part ${j}, keeping ${budget - 1}")
            }
            while (true) {
                val open = cached.count { it != null }
                val roomy = freeMb() - need >= KEEP_FREE_MB
                try {
                    val l = lease(g("dit${i}"), wantFreeMb = need + MIN_FREE_MB)
                    if (!l.reused) { ditOpens[i]++; ditOpenS[i] += l.openSeconds }
                    val s = l.session
                    // Keep it if there is room, leaving one slot for the parts loaded per step.
                    val keep = roomy && (open < budget - 1 || (budget == parts && open < budget))
                    if (!keep && budget > open + 1) {
                        budget = open + 1
                        CrashLog.log("${tag}: keeping ${open} parts loaded (${freeMb()} MB RAM free), the rest per step")
                    }
                    return if (keep) { cached[i] = l; s to false } else s to true
                } catch (e: Throwable) {
                    if (open == 0) throw e
                    budget = open
                    CrashLog.log("${tag}: NPU full with ${open} parts loaded, keeping ${budget - 1}")
                    for (j in cached.indices.reversed()) if (cached[j] != null && cached.count { it != null } > budget - 1) {
                        cached[j]!!.discard(); cached[j] = null
                    }
                }
            }
        }
        try {
            tensor(FloatArray(cond.size), 1, condTokens, c.condDim.toLong()).use { uncondT ->
                tensor(cond, 1, condTokens, c.condDim.toLong()).use { condT ->
                    val calls = c.calls(steps)
                    for (i in 0 until calls) {
                        if (cancelled()) throw CancellationException()
                        val t0 = System.nanoTime()
                        // Outside the interval only the image branch runs (no guidance on this step).
                        // Embedded guidance (gemb): one call per step, never a second branch.
                        val guided = !c.embeddedGuidance && (!guidanceInterval || sig[i] in c.guidanceInterval.first..c.guidanceInterval.second)
                        if (guided) guidedSteps++
                        val v = tensor(lat.copyOf(), 1, c.tokens.toLong(), c.channels.toLong()).use { latT ->
                            tensor(timestepEmbedding(sig[i] * c.timestepScale).copyOf(c.timeDim), 1, c.timeDim.toLong()).use { tembT ->
                                val extra = extraFeeds(sig[i], 1)
                                try { runDitSingle(::session, latT, tembT, if (guided) listOf(uncondT, condT) else listOf(condT), extra) }
                                finally { extra.values.forEach { it.close() } }
                            }
                        }
                        val dt = (sig[i] - sig[i + 1]).toFloat() * c.velocitySign
                        if (guided) {
                            val (vu, vc) = v
                            for (k in 0 until n) lat[k] += dt * (vu[k] + guidance * (vc[k] - vu[k]))
                        } else {
                            val vc = v[0]
                            for (k in 0 until n) lat[k] += dt * vc[k]
                        }
                        if (i == 0) CrashLog.log("${tag} step 1 velocity ${stats(v.last())}")
                        if (i == 0) CrashLog.log("${tag} step 1 in %.2fs, %d of %d parts kept loaded".format(
                            (System.nanoTime() - t0) / 1e9, cached.count { it != null }, parts))
                        progress(Stage.DENOISE, (i + 1f) / calls)
                    }
                }
            }
        } finally {
            // The kept parts go back to the pool: the next run (another seed, the variants) finds them open.
            cached.forEach { it?.close() }
        }
        logDitParts()
        CrashLog.log("${tag}: guidance on ${guidedSteps} of ${c.calls(steps)} denoiser steps")
        return lat
    }

    /** One DiT evaluation per condition, part by part; each part runs all conditions while loaded. */
    private fun runDitSingle(session: (Int) -> Pair<OrtSession, Boolean>, latT: OnnxTensor, tembT: OnnxTensor,
                             conds: List<OnnxTensor>, extra: Map<String, OnnxTensor> = emptyMap()): List<FloatArray> {
        val results = ArrayList<OrtSession.Result>()
        val named = conds.map { HashMap<String, OnnxTensor>() }
        val hidden = arrayOfNulls<OnnxTensor>(conds.size)
        val out = arrayOfNulls<FloatArray>(conds.size)
        try {
            for (i in 0 until nParts) {
                val (sess, temporary) = session(i)
                try {
                    val (inputs, outputs) = config.parts[i]
                    for (b in conds.indices) {
                        val feeds = HashMap<String, OnnxTensor>()
                        for (name in inputs) feeds[name] = when (name) {
                            "latents" -> latT
                            "temb" -> tembT
                            "cond" -> conds[b]
                            "hidden_in" -> hidden[b] ?: throw IllegalStateException("no hidden state for part ${i}")
                            else -> named[b][name] ?: extra[name] ?: throw IllegalStateException("missing ${name} for part ${i}")
                        }
                        val tr0 = System.nanoTime()
                        val r = sess.run(feeds)
                        ditRunNs[i] += System.nanoTime() - tr0; ditCalls[i]++
                        if (i == nParts - 1) { out[b] = r.use { it.floats() }; continue }
                        // Outputs are ORT-owned CPU buffers, independent of the session, so they stay
                        // valid after a per-step part is closed (copying them ran out of Java heap).
                        results += r
                        for ((k, name) in outputs.withIndex()) {
                            if (name == "hidden") hidden[b] = r[k] as OnnxTensor
                            else { named[b][name] = r[k] as OnnxTensor; named[b]["${name}_in"] = r[k] as OnnxTensor }
                        }
                    }
                } finally {
                    if (temporary) sess.close()
                }
            }
        } finally {
            results.forEach { it.close() }
        }
        return out.map { it ?: throw IllegalStateException("DiT has no final part") }
    }

    /**
     * One DiT evaluation through the parts in order. Each part's outputs stay open until the end
     * (U-Net skips made early are consumed by late parts), and are fed by name.
     */
    private fun runDit(s: List<OrtSession>, latT: OnnxTensor, tembT: OnnxTensor, condT: OnnxTensor,
                       extra: Map<String, OnnxTensor> = emptyMap()): FloatArray {
        val results = ArrayList<OrtSession.Result>()
        try {
            val named = HashMap<String, OnnxTensor>()
            var hidden: OnnxTensor? = null
            for ((i, sess) in s.withIndex()) {
                val (inputs, outputs) = config.parts[i]
                val feeds = HashMap<String, OnnxTensor>()
                for (name in inputs) feeds[name] = when (name) {
                    "latents" -> latT
                    "temb" -> tembT
                    "cond" -> condT
                    "hidden_in" -> hidden ?: throw IllegalStateException("no hidden state for part ${i}")
                    else -> named[name] ?: extra[name] ?: throw IllegalStateException("missing ${name} for part ${i}")
                }
                val r = sess.run(feeds)
                if (i == s.size - 1) return r.use { it.floats() }
                results += r
                for ((k, name) in outputs.withIndex()) {
                    if (name == "hidden") hidden = r[k] as OnnxTensor
                    else { named[name] = r[k] as OnnxTensor; named["${name}_in"] = r[k] as OnnxTensor }
                }
            }
            throw IllegalStateException("DiT has no final part")
        } finally {
            results.forEach { it.close() }
        }
    }

    /** Occupancy logits on a (res+1)³ grid over [-bounds, bounds]³, positive inside. */
    private fun field(latents: FloatArray, progress: (Stage, Float) -> Unit, cancelled: () -> Boolean): FloatArray {
        val c = config
        val scaled = if (c.latentScale == 1f) latents else FloatArray(latents.size) { latents[it] / c.latentScale }
        val kvLease = lease(g("vae_kv"))
        val tKv = System.nanoTime()
        val kv = kvLease.useSession { s ->
            tensor(scaled, 1, c.tokens.toLong(), c.channels.toLong()).use { t -> s.run(mapOf("latents" to t)).use { it.floats() } }
        }
        CrashLog.log("${tag} vae_kv: ${kvLease.openLabel()} run %.2fs".format(java.util.Locale.US, (System.nanoTime() - tKv) / 1e9))
        val queryLease = lease(g("vae_query"))
        CrashLog.log("${tag} vae_query: ${queryLease.openLabel()}")
        queryLease.useSession { s ->
            tensor(kv, 1, c.tokens.toLong(), (kv.size / c.tokens).toLong()).use { kvT ->
                val dim = 3 * (2 * c.freqs + 1)
                // Two buffers: the next chunk's points are embedded on the CPU while the NPU runs this one.
                val bufs = arrayOf(FloatArray(c.chunk * dim), FloatArray(c.chunk * dim))
                val embedder = java.util.concurrent.Executors.newSingleThreadExecutor()
                var done = 0L; var total = 0L; var shown = 0f
                var embedNs = 0L; var waitNs = 0L; var runNs = 0L; var chunks = 0
                /** Evaluates [count] points of a (r+1)³ grid given by flat indices. */
                fun query(r: Int, idx: IntArray, count: Int, out: FloatArray) {
                    val g = r + 1; val step = 2f * c.bounds / r
                    fun embed(start: Int, buf: FloatArray) = embedder.submit(java.util.concurrent.Callable {
                        val t0 = System.nanoTime()
                        val m = minOf(c.chunk, count - start)
                        for (q in 0 until m) {
                            val id = idx[start + q]
                            embedPoint(-c.bounds + id / (g * g) * step, -c.bounds + id / g % g * step,
                                -c.bounds + id % g * step, buf, q * dim)
                        }
                        if (m < c.chunk) java.util.Arrays.fill(buf, m * dim, buf.size, 0f)
                        embedNs += System.nanoTime() - t0
                    })
                    var start = 0
                    var cur = 0
                    var pending = embed(0, bufs[0])
                    while (start < count) {
                        if (cancelled()) throw CancellationException()
                        val m = minOf(c.chunk, count - start)
                        val t0 = System.nanoTime()
                        pending.get()
                        val t1 = System.nanoTime()
                        if (start + m < count) pending = embed(start + m, bufs[1 - cur])
                        val logits = tensor(bufs[cur], 1, c.chunk.toLong(), dim.toLong()).use { p ->
                            s.run(mapOf("kv" to kvT, "points" to p)).use { it.floats() }
                        }
                        waitNs += t1 - t0; runNs += System.nanoTime() - t1; chunks++
                        // The exported decoder is positive outside: a mug came out 83% "inside" (a
                        // closed box around it). Flipped so that inside is > 0 for SurfaceNets.
                        if (c.insidePositive) for (q in 0 until m) out[idx[start + q]] = logits[q]
                        else for (q in 0 until m) out[idx[start + q]] = -logits[q]
                        start += m; done += m; cur = 1 - cur
                        // Each level's size is known only when it starts: never let the bar go back.
                        shown = maxOf(shown, (done.toFloat() / total.coerceAtLeast(1)).coerceAtMost(0.99f))
                        progress(Stage.FIELD, shown)
                    }
                }

                try {
                    var r = COARSE
                    var g = r + 1
                    var vals = FloatArray(g * g * g)
                    total = vals.size.toLong() * 5  // rough: measured 1.0-1.8M points in all after a 275k first level
                    query(r, IntArray(vals.size) { it }, vals.size, vals)
                    val counts = arrayListOf(vals.size)
                    repeat(LEVELS) { level ->
                        // The last level only needs the cells the surface crosses: no extra coarse margin
                        // (checked against the full shell by sg_eval.py field).
                        val near = nearSurface(vals, g, grow = level < LEVELS - 1)
                        val r2 = r * 2; val g2 = r2 + 1
                        val fine = upsample(vals, g)
                        val mask = BooleanArray(g2 * g2 * g2)
                        for (i in 0 until g2) for (j in 0 until g2) for (k in 0 until g2)
                            if (near[((i / 2) * g + j / 2) * g + k / 2]) mask[(i * g2 + j) * g2 + k] = true
                        val grown = dilate(mask, g2)
                        val idx = IntArray(grown.count { it }).also { a -> var n = 0; for (q in grown.indices) if (grown[q]) a[n++] = q }
                        counts += idx.size
                        if (level == LEVELS - 1) total = done + idx.size
                        query(r2, idx, idx.size, fine)
                        vals = fine; r = r2; g = g2
                    }
                    CrashLog.log("${tag} field: query points per level ${counts}, ${chunks} chunks: NPU %.1fs, ".format(runNs / 1e9) +
                        "embedding %.1fs (waited %.1fs)".format(embedNs / 1e9, waitNs / 1e9))
                    // Outer layer counts as outside, so the surface is always closed.
                    for (i in 0 until g) for (j in 0 until g) for (k in 0 until g)
                        if (i == 0 || j == 0 || k == 0 || i == g - 1 || j == g - 1 || k == g - 1) {
                            val q = (i * g + j) * g + k
                            if (vals[q] > 0f) vals[q] = -1e-3f
                        }
                    return vals
                } finally {
                    embedder.shutdown()
                }
            }
        }
    }

    /** Points whose value is small or whose sign differs from a neighbour, grown by one if [grow]. */
    private fun nearSurface(v: FloatArray, g: Int, grow: Boolean = true): BooleanArray {
        val near = BooleanArray(v.size)
        for (i in 0 until g) for (j in 0 until g) for (k in 0 until g) {
            val q = (i * g + j) * g + k
            val s = v[q] > 0f
            near[q] = abs(v[q]) < 0.95f ||
                (i > 0 && (v[q - g * g] > 0f) != s) || (i < g - 1 && (v[q + g * g] > 0f) != s) ||
                (j > 0 && (v[q - g] > 0f) != s) || (j < g - 1 && (v[q + g] > 0f) != s) ||
                (k > 0 && (v[q - 1] > 0f) != s) || (k < g - 1 && (v[q + 1] > 0f) != s)
        }
        return if (grow) dilate(near, g) else near
    }

    /** 6-neighbour dilation by one. */
    private fun dilate(m: BooleanArray, g: Int): BooleanArray {
        val out = m.copyOf()
        for (i in 0 until g) for (j in 0 until g) for (k in 0 until g) {
            val q = (i * g + j) * g + k
            if (!m[q]) continue
            if (i > 0) out[q - g * g] = true; if (i < g - 1) out[q + g * g] = true
            if (j > 0) out[q - g] = true; if (j < g - 1) out[q + g] = true
            if (k > 0) out[q - 1] = true; if (k < g - 1) out[q + 1] = true
        }
        return out
    }

    /** Trilinear 2x upsampling of a g³ grid to (2g-1)³, corners aligned. */
    private fun upsample(v: FloatArray, g: Int): FloatArray {
        val g2 = 2 * g - 1
        val out = FloatArray(g2 * g2 * g2)
        for (i in 0 until g2) for (j in 0 until g2) for (k in 0 until g2) {
            val i0 = i / 2; val j0 = j / 2; val k0 = k / 2
            val i1 = i0 + i % 2; val j1 = j0 + j % 2; val k1 = k0 + k % 2
            out[(i * g2 + j) * g2 + k] = 0.125f * (
                v[(i0 * g + j0) * g + k0] + v[(i0 * g + j0) * g + k1] + v[(i0 * g + j1) * g + k0] + v[(i0 * g + j1) * g + k1] +
                v[(i1 * g + j0) * g + k0] + v[(i1 * g + j0) * g + k1] + v[(i1 * g + j1) * g + k0] + v[(i1 * g + j1) * g + k1])
        }
        return out
    }

    override fun close() {}
}
