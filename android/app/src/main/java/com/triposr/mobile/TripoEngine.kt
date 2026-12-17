package com.triposr.mobile

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.ln

enum class Backend(val label: String, val short: String) {
    NPU("NPU (Hexagon)", "NPU"),
    GPU("GPU (Adreno)", "GPU"),
    CPU("CPU", "CPU"),
}

/** Pipeline steps, with their rough share of the total time (for the progress ring). */
enum class Stage(val label: String, val weight: Float) {
    LOAD(tr("טעינת המודל"), 0.10f),
    SEGMENT(tr("הסרת רקע"), 0.05f),
    ENCODE(tr("ניתוח התמונה"), 0.20f),
    DENOISE(tr("בניית הצורה (TripoSG)"), 0.70f),
    FIELD(tr("בניית שדה תלת־ממד"), 0.35f),
    SURFACE(tr("יצירת רשת פוליגונים"), 0.08f),
    COLOR(tr("צביעה והחלקה"), 0.07f),
    TEXTURE(tr("צביעה חדה (טקסטורה)"), 0.15f),
}

/**
 * What differs between triplane models exported like TripoSR (an encoder from the picture to
 * scene codes, and a decoder from scene codes and points to density and color): file names,
 * input size, triplane shape, field scale. The defaults are TripoSR's; other models read theirs
 * from "<engine id>_config.json" in their pack ([read]).
 */
class TriplaneConfig(
    val encoder: String = TripoEngine.ENCODER,
    val decoder: String = TripoEngine.DECODER,
    /** Side of the square RGB input (CHW, 0..1, grey background), before [mean]/[std]. */
    val imageSize: Int = TripoEngine.IMAGE_SIZE,
    /** Points per decoder call; must match the export. */
    val chunk: Int = TripoEngine.CHUNK,
    val sceneShape: LongArray = longArrayOf(3, 40, 64, 64),
    /** Half the side of the sampled cube. */
    val radius: Float = TripoEngine.RADIUS,
    /** The surface level; null = the user's setting (TripoSR's "thickness" slider). */
    val densityThreshold: Float? = null,
    /** The decoder's first output is log density (TripoSR) rather than density. */
    val logDensity: Boolean = true,
    /** The model's space is z-up (TripoSR) and is turned y-up for the viewer. */
    val zUp: Boolean = true,
    /** Optional per-channel normalisation of the input: (x - mean) / std. */
    val mean: FloatArray? = null,
    val std: FloatArray? = null,
    /** The encoder as a chain of graphs (Stable Fast 3D); empty = the one [encoder] graph. */
    val encoderParts: List<EncoderPart> = emptyList(),
    /** Tensors the chain starts with besides "image", read from files in the pack. */
    val constants: List<Constant> = emptyList(),
    /** Positions of the density and color outputs of the decoder. */
    val densityOutput: Int = 0,
    /** Coarse-to-fine sampling of the field ([FieldSampler]); null = every grid point (TripoSR). */
    val sampler: FieldSampler.Params? = null,
    val colorOutput: Int = 1,
    /** Pre-compiled NPU graphs (encoder, decoder) for this phone, or null when there are none.
     *  With [encoderParts], the first is the first part (the others sit next to it). */
    val npu: (Context) -> Pair<File, File>? = { c ->
        if (NpuPack.isReady(c)) NpuPack.encoder(c)!! to NpuPack.decoder(c)!! else null
    },
    /** The chip the NPU graphs of [encoderParts] were compiled for (NpuPack.packChip), null = none here. */
    val npuChip: String? = null,
) {
    /**
     * One graph of an encoder chain. Its inputs are read from the chain's name -> tensor map by name,
     * and its outputs ([outputs]: graph output name to map name) written back. With [sliceInput], the
     * graph runs once per equal slice of that input along [sliceAxis], and each output is joined
     * from the slices' outputs along the same axis.
     */
    class EncoderPart(val file: String, val inputs: List<String>, val outputs: List<Pair<String, String>>,
                      val sliceInput: String? = null, val sliceCount: Int = 1, val sliceAxis: Int = 1) {
        val stem get() = file.removeSuffix(".onnx")
    }

    /** A float32 little-endian tensor stored as a file in the pack. */
    class Constant(val name: String, val file: String, val shape: LongArray)

    companion object {
        /** encoder_parts / encoder_constants as written by convert/export_sf3d.py. */
        private fun parts(o: JSONObject): List<EncoderPart> = o.optJSONArray("encoder_parts")?.let { a ->
            (0 until a.length()).map { i ->
                val p = a.getJSONObject(i)
                val ins = p.getJSONArray("inputs").let { n -> (0 until n.length()).map { n.getString(it) } }
                val outs = p.getJSONObject("outputs").let { m -> m.keys().asSequence().map { it to m.getString(it) }.toList() }
                val sl = p.optJSONObject("slices")
                EncoderPart(p.getString("file"), ins, outs, sl?.getString("input"), sl?.optInt("count", 1) ?: 1, sl?.optInt("axis", 1) ?: 1)
            }
        } ?: emptyList()

        private fun constants(o: JSONObject): List<Constant> = o.optJSONArray("encoder_constants")?.let { a ->
            (0 until a.length()).map { i ->
                val c = a.getJSONObject(i)
                Constant(c.getString("name"), c.getString("file"), c.getJSONArray("shape").let { s -> LongArray(s.length()) { s.getLong(it) } })
            }
        } ?: emptyList()

        /**
         * The config of [g]'s pack. Every field is optional; missing ones take TripoSR's value:
         * encoder, decoder (file names), image_size, query_chunk, scene_codes_shape, radius,
         * density_threshold, density_output ("log" or "linear"), up_axis ("z" or "y"),
         * image_mean, image_std. NPU graphs are used when the pack has
         * "<id>_encoder_<chip>_ctx.onnx" and "<id>_decoder_<chip>_ctx.onnx" (each with its _qnn.bin).
         */
        fun read(ctx: Context, g: Generator): TriplaneConfig {
            val prefix = g.id
            val o = JSONObject(ModelStore.file(ctx, "${prefix}_config.json").readText())
            fun floats(k: String) = o.optJSONArray(k)?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
            val chip = NpuPack.packChip(g.id)
            val encParts = parts(o)
            // Stable Fast 3D: "decoder" is an object (file, chunk, outputs), "image" holds the size,
            // "density" the surface level (on the logit when the graph stops before the activation).
            val dec = o.optJSONObject("decoder")
            val decNames = dec?.optJSONArray("outputs")?.let { n -> (0 until n.length()).map { n.getString(it) } } ?: emptyList()
            val dens = o.optJSONObject("density")
            val densLogit = dens?.optBoolean("exported_before_activation", false) == true
            return TriplaneConfig(
                encoder = o.optString("encoder", "${prefix}_encoder.onnx"),
                decoder = dec?.optString("file")?.takeIf { it.isNotEmpty() } ?: o.optString("decoder", "${prefix}_decoder.onnx"),
                imageSize = o.optJSONObject("image")?.optInt("size", 0)?.takeIf { it > 0 } ?: o.optInt("image_size", TripoEngine.IMAGE_SIZE),
                chunk = dec?.optInt("chunk", 0)?.takeIf { it > 0 } ?: o.optInt("query_chunk", TripoEngine.CHUNK),
                sceneShape = o.optJSONArray("scene_codes_shape")?.let { a -> LongArray(a.length()) { a.getLong(it) } }
                    ?: longArrayOf(3, 40, 64, 64),
                radius = o.optDouble("radius", TripoEngine.RADIUS.toDouble()).toFloat(),
                densityThreshold = (if (dens == null) o.optDouble("density_threshold", TripoEngine.DENSITY_THRESHOLD.toDouble())
                    else if (densLogit) dens.getDouble("threshold_logit") else dens.getDouble("threshold")).toFloat(),
                logDensity = dens == null && o.optString("density_output", "log") != "linear",
                zUp = o.optString("up_axis", "z") != "y",
                mean = floats("image_mean"),
                std = floats("image_std"),
                encoderParts = encParts,
                constants = constants(o),
                densityOutput = decNames.indexOfFirst { it.startsWith("density") }.takeIf { it >= 0 } ?: 0,
                colorOutput = decNames.indexOf("color").takeIf { it >= 0 } ?: 1,
                // Stable Fast 3D's pack format (a "decoder" object): checked to give the same mesh as
                // dense sampling (convert/sf3d_field_check.py).
                sampler = if (dec != null) TripoEngine.SF3D_SAMPLER else null,
                npu = { c ->
                    chip?.let { ch ->
                        val names = g.pack.files()
                        fun ctx(stem: String) = "${stem}_${ch}_ctx.onnx"
                        val d = ctx((dec?.optString("file")?.takeIf { it.isNotEmpty() } ?: "${prefix}_decoder.onnx").removeSuffix(".onnx"))
                        if (encParts.isNotEmpty()) {
                            val es = encParts.map { ctx(it.stem) }
                            if (es.all { it in names } && d in names) ModelStore.file(c, es.first()) to ModelStore.file(c, d) else null
                        } else {
                            val e = ctx("${prefix}_encoder")
                            if (e in names && d in names) ModelStore.file(c, e) to ModelStore.file(c, d) else null
                        }
                    }
                },
                npuChip = chip,
            )
        }
    }
}

/**
 * Runs the two TripoSR graphs exported by convert/export_onnx.py with ONNX Runtime.
 * NPU/GPU go through the Qualcomm QNN execution provider; any operator QNN cannot take
 * falls back to the CPU automatically.
 */
class TripoEngine(private val context: Context, val cfg: TriplaneConfig = TriplaneConfig()) : AutoCloseable {
    companion object {
        const val ENCODER = "triposr_encoder.onnx"
        const val DECODER = "triposr_decoder.onnx"
        const val SEGMENTER = "u2netp.onnx"
        const val IMAGE_SIZE = 512
        const val CHUNK = 32768          // must match DECODER_CHUNK in export_onnx.py
        const val RADIUS = 0.87f
        const val DENSITY_THRESHOLD = 25f

        /**
         * Stable Fast 3D's field: a first lattice every 8 grid steps, a band of 0.25 per grid step
         * around the surface level and one box of margin. Gave a mesh identical to dense sampling on
         * every test image at 192 and 320, as did settings several times leaner (the margin).
         */
        val SF3D_SAMPLER = FieldSampler.Params(stride = 8, band = 0.25f, dilate = 1)
        /** Rough share of the grid it queries, for the progress bar only. */
        private const val SAMPLER_SHARE = 0.06

        /** QNN execution provider options for the NPU (HTP) or GPU backend. */
        fun qnnOptions(b: Backend): Map<String, String> = when (b) {
            Backend.NPU -> mapOf(
                "backend_path" to "libQnnHtp.so",
                "htp_performance_mode" to "burst",
                "enable_htp_fp16_precision" to "1",
            )
            Backend.GPU -> mapOf("backend_path" to "libQnnGpu.so")
            Backend.CPU -> emptyMap()
        }
    }

    private val env = OrtEnvironment.getEnvironment()
    private var encoder: OrtSession? = null
    private var decoder: OrtSession? = null
    private var segmenter: OrtSession? = null
    var backend: Backend? = null; private set
    var encoderBackend: Backend = Backend.CPU; private set

    /**
     * Opens the models on the first backend in [chain] that works (CPU is always last).
     * [onAttempt] is called before each try, so a native crash can be traced to the backend.
     */
    fun load(chain: List<Backend>, onStatus: (String) -> Unit, onAttempt: (Backend) -> Unit) {
        // Already open from the last run: still report where it runs, or the progress screen keeps its first guess.
        if (backend == chain.first() && decoder != null) { onAttempt(encoderBackend); return }
        closeSessions()
        var last: Throwable? = null
        for (b in chain) {
            onAttempt(b)
            val t0 = System.nanoTime()
            try {
                onStatus(tr("טוען את המודל ל-{0}", b.label))
                if (b == Backend.NPU) {
                    // Compiling the 1.6 GB encoder for the NPU on the phone takes too long and too much
                    // memory (the system kills the app), so the NPU only uses the pack compiled in CI.
                    val npu = cfg.npu(context) ?: throw IllegalStateException("NPU pack not installed")
                    // An encoder in parts is opened part by part in encode(), so they never all sit in memory.
                    if (cfg.encoderParts.isEmpty()) encoder = npuSession(npu.first)
                    decoder = npuSession(npu.second)
                } else {
                    if (cfg.encoderParts.isNotEmpty()) throw IllegalStateException(tr("המודל הזה רץ רק על ה-NPU"))
                    encoder = createSession(ModelStore.file(context, cfg.encoder), b, "encoder")
                    decoder = createSession(ModelStore.file(context, cfg.decoder), b, "decoder")
                }
                encoderBackend = b
                backend = chain.first()
                CrashLog.log("Sessions ready on ${b.label} in %.1fs".format((System.nanoTime() - t0) / 1e9))
                return
            } catch (e: Throwable) {
                last = e
                CrashLog.error("loading model on ${b.label}", e)
                closeSessions()
                if (e is OutOfMemoryError) System.gc()
            }
        }
        throw IllegalStateException(tr("לא הצלחתי לטעון את המודל על אף מעבד: {0}", last?.message), last)
    }

    @Synchronized
    fun segmenter(): OrtSession = segmenter ?: run {
        val f = File(context.filesDir, SEGMENTER)
        if (!f.exists()) context.assets.open(SEGMENTER).use { i -> f.outputStream().use { i.copyTo(it) } }
        cpuSession(f).also { segmenter = it }
    }

    /** A tensor of the encoder chain: values and shape. */
    private class Tens(val data: FloatArray, val shape: LongArray)

    /**
     * The encoder as a chain of NPU graphs ([TriplaneConfig.encoderParts]): each part is opened,
     * run (once per slice when it has slices) and closed. Returns the "scene_codes" tensor.
     */
    private fun encodeParts(image: FloatArray): FloatArray {
        val chip = cfg.npuChip ?: throw IllegalStateException(tr("המודל הזה רץ רק על ה-NPU"))
        val m = HashMap<String, Tens>()
        m["image"] = Tens(image, longArrayOf(1, 3, cfg.imageSize.toLong(), cfg.imageSize.toLong()))
        for (c in cfg.constants) {
            val f = ModelStore.file(context, c.file)
            val bb = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            m[c.name] = Tens(FloatArray(bb.remaining()).also { bb.get(it) }, c.shape)
        }
        for (p in cfg.encoderParts) {
            val t0 = System.nanoTime()
            npuSession(ModelStore.file(context, "${p.stem}_${chip}_ctx.onnx")).use { s ->
                val slices = if (p.sliceInput == null) 1 else p.sliceCount
                val got = p.outputs.associate { it.second to ArrayList<Tens>() }
                for (k in 0 until slices) {
                    val feeds = HashMap<String, OnnxTensor>()
                    try {
                        for (name in p.inputs) {
                            val t = m[name] ?: throw IllegalStateException("${p.file}: no input ${name}")
                            val v = if (name == p.sliceInput) slice(t, p.sliceAxis, k, slices) else t
                            feeds[name] = OnnxTensor.createTensor(env, FloatBuffer.wrap(v.data), v.shape)
                        }
                        s.run(feeds).use { r ->
                            for ((graphName, mapName) in p.outputs) {
                                val o = r.get(graphName).orElseThrow { IllegalStateException("${p.file}: no output ${graphName}") } as OnnxTensor
                                val fb = o.floatBuffer
                                got[mapName]!! += Tens(FloatArray(fb.remaining()).also { fb.get(it) }, o.info.shape)
                            }
                        }
                    } finally {
                        feeds.values.forEach { it.close() }
                    }
                }
                for ((name, list) in got) m[name] = if (list.size == 1) list[0] else join(list, p.sliceAxis)
            }
            CrashLog.log("Encoder part ${p.file} in %.2fs".format((System.nanoTime() - t0) / 1e9))
        }
        return (m["scene_codes"] ?: throw IllegalStateException("encoder chain made no scene_codes")).data
    }

    /** Slice [k] of [n] equal slices of [t] along [axis]. */
    private fun slice(t: Tens, axis: Int, k: Int, n: Int): Tens {
        val outer = (0 until axis).fold(1L) { a, i -> a * t.shape[i] }.toInt()
        val len = t.shape[axis].toInt()
        val inner = (axis + 1 until t.shape.size).fold(1L) { a, i -> a * t.shape[i] }.toInt()
        require(len % n == 0) { "axis ${axis} of ${len} does not split in ${n}" }
        val part = len / n
        val out = FloatArray(outer * part * inner)
        for (o in 0 until outer) System.arraycopy(t.data, (o * len + k * part) * inner, out, o * part * inner, part * inner)
        return Tens(out, t.shape.copyOf().also { it[axis] = part.toLong() })
    }

    /** Joins tensors along [axis] (the inverse of [slice]). */
    private fun join(ts: List<Tens>, axis: Int): Tens {
        val shape = ts[0].shape.copyOf().also { s -> s[axis] = ts.sumOf { it.shape[axis] } }
        val outer = (0 until axis).fold(1L) { a, i -> a * shape[i] }.toInt()
        val inner = (axis + 1 until shape.size).fold(1L) { a, i -> a * shape[i] }.toInt()
        val len = shape[axis].toInt()
        val out = FloatArray(outer * len * inner)
        for (o in 0 until outer) {
            var at = 0
            for (t in ts) {
                val l = t.shape[axis].toInt()
                System.arraycopy(t.data, o * l * inner, out, (o * len + at) * inner, l * inner)
                at += l
            }
        }
        return Tens(out, shape)
    }

    /** image: CHW float RGB in 0..1, 3 x 512 x 512, background already grey. Returns scene codes [3,40,64,64]. */
    fun encode(image: FloatArray): FloatArray {
        if (cfg.encoderParts.isNotEmpty()) return encodeParts(image)
        val shape = longArrayOf(1, 3, cfg.imageSize.toLong(), cfg.imageSize.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(image), shape).use { input ->
            encoder!!.run(mapOf("image" to input)).use { out ->
                val fb = (out[0] as OnnxTensor).floatBuffer
                return FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
    }

    /**
     * Evaluates the triplane NeRF at [count] points produced by [pointAt] (writes xyz into the array).
     * Calls [sink] with (start index, count, density logits, colors) for every chunk.
     */
    fun query(
        sceneCodes: FloatArray,
        count: Int,
        pointAt: (Int, FloatArray) -> Unit,
        sink: (Int, Int, FloatBuffer, FloatBuffer) -> Unit,
        onProgress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ) = codesTensor(sceneCodes).use { query(it, count, pointAt, sink, onProgress, cancelled) }

    /** The scene codes as one tensor, to share between [query] calls (Stable Fast 3D's are 70 MB). */
    fun codesTensor(sceneCodes: FloatArray): OnnxTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(sceneCodes), cfg.sceneShape)

    /** [query] with the scene codes already in a tensor ([codesTensor]); the caller closes it. */
    fun query(
        codes: OnnxTensor,
        count: Int,
        pointAt: (Int, FloatArray) -> Unit,
        sink: (Int, Int, FloatBuffer, FloatBuffer) -> Unit,
        onProgress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ) {
        val chunk = cfg.chunk
        val pts = ByteBuffer.allocateDirect(chunk * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val p = FloatArray(3)
        run {
            var start = 0
            while (start < count) {
                if (cancelled()) throw CancellationException()
                val n = minOf(chunk, count - start)
                pts.clear()
                for (q in 0 until chunk) {
                    if (q < n) pointAt(start + q, p) else { p[0] = 0f; p[1] = 0f; p[2] = 0f }
                    pts.put(p)
                }
                pts.rewind()
                OnnxTensor.createTensor(env, pts, longArrayOf(chunk.toLong(), 3)).use { pt ->
                    decoder!!.run(mapOf("scene_codes" to codes, "points" to pt)).use { out ->
                        sink(start, n, (out[cfg.densityOutput] as OnnxTensor).floatBuffer, (out[cfg.colorOutput] as OnnxTensor).floatBuffer)
                    }
                }
                start += n
                onProgress(start.toFloat() / count)
            }
        }
    }

    /** [fieldCheck]: the result of the dense-sampling check, when it ran. */
    class Output(val mesh: Mesh, val timings: Map<Stage, Double>, val fieldCheck: String? = null)

    /**
     * Triplane -> density grid -> surface -> vertex colors -> optional baked texture of
     * [textureSize]² texels (0 = no texture). [progress] gets (stage, 0..1 within it).
     */
    fun reconstruct(
        image: FloatArray,
        resolution: Int,
        smooth: Boolean,
        textureSize: Int,
        smoothIterations: Int = 3,
        densityThreshold: Float = DENSITY_THRESHOLD,
        /** Diagnostics: also sample every grid point and log whether the surface is the same. */
        checkField: Boolean = false,
        progress: (Stage, Float) -> Unit,
        cancelled: () -> Boolean,
    ): Output {
        val timings = LinkedHashMap<Stage, Double>()
        fun <T> timed(stage: Stage, block: () -> T): T {
            if (cancelled()) throw CancellationException()
            progress(stage, 0f)
            CrashLog.log("Stage ${stage.name} start")
            val t0 = System.nanoTime()
            val r = block()
            timings[stage] = (System.nanoTime() - t0) / 1e9
            CrashLog.log("Stage ${stage.name} done in %.2fs".format(timings[stage]))
            return r
        }

        val sceneCodes = timed(Stage.ENCODE) { encode(image) }
        // One tensor for every decoder call of this run (FIELD can take a few dozen calls).
        return codesTensor(sceneCodes).use { codes ->
            val res = resolution
            val radius = cfg.radius
            val step = 2f * radius / (res - 1)
            val iso = if (cfg.logDensity) ln(densityThreshold) else densityThreshold
            fun gridPoint(idx: Int, p: FloatArray) {
                p[0] = -radius + (idx / (res * res)) * step
                p[1] = -radius + (idx / res % res) * step
                p[2] = -radius + (idx % res) * step
            }
            var check: String? = null
            val field = timed(Stage.FIELD) {
                val field = FloatArray(res * res * res)
                val sampler = cfg.sampler
                if (sampler == null) {
                    query(codes, field.size,
                        pointAt = ::gridPoint,
                        sink = { start, n, density, _ -> for (q in 0 until n) field[start + q] = density.get(q) - iso },
                        onProgress = { progress(Stage.FIELD, it) },
                        cancelled = cancelled)
                } else {
                    // How many points each level takes is known only when it starts: the bar follows an
                    // estimate and never goes back.
                    val estimate = (field.size * SAMPLER_SHARE).toLong()
                    var done = 0L; var shown = 0f
                    val stats = FieldSampler.sample(field, res, sampler) { idx, count ->
                        query(codes, count,
                            pointAt = { q, p -> gridPoint(idx[q], p) },
                            sink = { start, n, density, _ -> for (q in 0 until n) field[idx[start + q]] = density.get(q) - iso },
                            onProgress = { f ->
                                shown = maxOf(shown, ((done + f * count) / maxOf(estimate, done + count)).toFloat().coerceAtMost(0.99f))
                                progress(Stage.FIELD, shown)
                            },
                            cancelled = cancelled)
                        done += count
                    }
                    CrashLog.log("Field ${res}: ${stats} (%.1f%% of the grid's ${field.size})".format(100.0 * stats.points / field.size))
                    if (checkField) check = checkAgainstDense(codes, field, res, stats, iso, ::gridPoint, cancelled)
                }
                field
            }

            // Treat the grid's outer layer as empty space so an object touching the bounding box
            // still gets a closed (watertight) surface instead of a hole.
            closeBoundary(field, res)
            var mesh = timed(Stage.SURFACE) { SurfaceNets.extract(field, res, radius) }
            if (mesh.vertexCount == 0) throw IllegalStateException(tr("לא נמצא אובייקט בתמונה. נסה תמונה עם אובייקט ברור במרכז."))
            CrashLog.log("Surface: ${mesh.vertexCount} vertices, ${mesh.triangleCount} triangles, fingerprint ${fingerprint(mesh)}")

            mesh = timed(Stage.COLOR) {
                val m = if (smooth) MeshTools.smooth(mesh, smoothIterations) else mesh
                val colors = FloatArray(m.positions.size)
                query(codes, m.vertexCount,
                    pointAt = { idx, p -> System.arraycopy(m.positions, idx * 3, p, 0, 3) },
                    sink = { start, n, _, color -> color.position(0); color.get(colors, start * 3, n * 3) },
                    onProgress = { progress(Stage.COLOR, it) },
                    cancelled = cancelled)
                m.colors = colors
                m
            }

            if (textureSize > 0) TextureAtlas.build(mesh, textureSize)?.let { atlas ->
                mesh = timed(Stage.TEXTURE) {
                    val px = IntArray(textureSize * textureSize)
                    val pixelOf = IntArray(cfg.chunk)
                    val src = mesh.positions
                    query(codes, atlas.texelCount,
                        pointAt = { idx, p -> pixelOf[idx % cfg.chunk] = atlas.texel(idx, src, p) },
                        sink = { _, n, _, color ->
                            for (q in 0 until n) {
                                fun ch(k: Int) = (color.get(q * 3 + k).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                                px[pixelOf[q]] = (0xFF shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
                            }
                        },
                        onProgress = { progress(Stage.TEXTURE, it) },
                        cancelled = cancelled)
                    Mesh(mesh.positions, mesh.normals, mesh.colors, atlas.indices).apply {
                        uvs = atlas.uvs
                        texture = Texture(textureSize, px)
                    }
                }
            } ?: CrashLog.log("Texture skipped: mesh too dense for ${textureSize}px")
            Output(if (cfg.zUp) mesh.toYUp() else mesh, timings, check)
        }
    }

    /**
     * Diagnostics: samples every grid point as well and checks that the coarse-to-fine [field]
     * gives the same surface: every queried point has the very same value, and every other point
     * the same sign (the condition under which SurfaceNets gives the same mesh). Uses no second grid.
     */
    private fun checkAgainstDense(codes: OnnxTensor, field: FloatArray, res: Int, stats: FieldSampler.Stats, iso: Float,
                                  gridPoint: (Int, FloatArray) -> Unit, cancelled: () -> Boolean): String {
        val t0 = System.nanoTime()
        val last = res - 1
        fun inside(q: Int, v: Float): Boolean {
            if (v <= 0f) return false
            val i = q / (res * res); val j = q / res % res; val k = q % res
            return i != 0 && j != 0 && k != 0 && i != last && j != last && k != last
        }
        var values = 0; var signs = 0
        query(codes, field.size, pointAt = gridPoint,
            sink = { start, n, density, _ ->
                for (q in 0 until n) {
                    val idx = start + q
                    val d = density.get(q) - iso
                    if (stats.isKnown(idx)) { if (d.toRawBits() != field[idx].toRawBits()) values++ }
                    else if (inside(idx, d) != inside(idx, field[idx])) signs++
                }
            },
            onProgress = {}, cancelled = cancelled)
        val ok = values == 0 && signs == 0
        CrashLog.log("FIELD CHECK ${res}: ${if (ok) "same surface as dense sampling" else "DIFFERS"}: " +
            "${values} queried points with another value, ${signs} other points with another sign (%.1fs)".format((System.nanoTime() - t0) / 1e9))
        return if (ok) "field=same" else "field=DIFFERS(${values}v,${signs}s)"
    }

    /** Short hash of a mesh's positions and triangles, to compare runs in the log. */
    private fun fingerprint(m: Mesh): String =
        "%08x".format(31 * m.positions.contentHashCode() + m.indices.contentHashCode())

    private fun closeBoundary(field: FloatArray, res: Int) {
        val last = res - 1
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res) {
            if (i == 0 || j == 0 || k == 0 || i == last || j == last || k == last) {
                val n = (i * res + j) * res + k
                if (field[n] > 0f) field[n] = -1e-3f
            }
        }
    }

    private fun createSession(model: File, b: Backend, cacheName: String): OrtSession {
        if (!model.exists()) throw IllegalStateException(tr("המודל לא הורד עדיין ({0})", model.name))
        if (b == Backend.CPU) return cpuSession(model)
        val opts = OrtSession.SessionOptions()
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.addQnn(qnnOptions(b))
        CrashLog.log("Creating ${b.short} session for ${model.name} (${cacheName})")
        return env.createSession(model.absolutePath, opts)
    }

    /** Loads a pre-compiled QNN context model (its .bin file sits next to it). */
    private fun npuSession(ctxModel: File): OrtSession {
        CrashLog.log("Loading NPU context ${ctxModel.name} (${ctxModel.parentFile?.listFiles()?.filter {
            it.name.startsWith(ctxModel.nameWithoutExtension) }?.sumOf { it.length() }?.shr(20)} MB)")
        val opts = OrtSession.SessionOptions()
        opts.addQnn(qnnOptions(Backend.NPU))
        return env.createSession(ctxModel.absolutePath, opts)
    }

    private fun cpuSession(model: File): OrtSession {
        val opts = OrtSession.SessionOptions()
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors())
        return env.createSession(model.absolutePath, opts)
    }

    private fun closeSessions() {
        encoder?.close(); decoder?.close()
        encoder = null; decoder = null; backend = null
    }

    override fun close() {
        closeSessions()
        segmenter?.close()
        segmenter = null
    }
}
