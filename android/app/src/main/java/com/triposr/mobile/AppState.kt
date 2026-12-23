package com.triposr.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface Screen {
    data object Home : Screen
    data object Create : Screen
    data object Processing : Screen
    data object Result : Screen
    data object Projects : Screen
    data object Settings : Screen
    data object Diagnostics : Screen
    data object Extra : Screen
    data object Models : Screen
    data object Legal : Screen
    /** Everything that can be made, in groups. */
    data object Make : Screen
    /** One group of products ([AppState.category]). */
    data object Category : Screen
    data object More : Screen
    /** Drawing and sculpting from a plain shape. */
    data object Sculpt : Screen
}

data class JobState(
    val stage: Stage = Stage.LOAD,
    val stageProgress: Float = 0f,
    val status: String = "",
    val error: String? = null,
    /** The failure's exception classes and causes (Failures.techOf), for the plain-words reason; or Failures.START_CHECK. */
    val errorTech: String? = null,
    val done: Boolean = false,
    val startedAt: Long = System.currentTimeMillis(),
    val backend: Backend = Backend.GPU,
    /** Stages this job goes through (they differ per generator). */
    val plan: List<Stage> = Generator.TRIPOSR.stages,
    /** A setting the device profile lowered for this run, shown on the progress screen (lab app). */
    val note: String? = null,
    /** The model's name, shown with the shape-building step (that step is shared by the diffusion models). */
    val model: String = "",
    /** Several results of one photo (Variants.kt): which one runs now; null for a single result. */
    val batch: Batch? = null,
) {
    /** What the user sees for [s]: the shape step names the model that runs it. */
    fun label(s: Stage): String = if (s == Stage.DENOISE && model.isNotEmpty()) tr("בניית הצורה ({0})", model) else s.label

    /** 0..1 over the whole pipeline, weighted by how long each stage usually takes (over every run of a [batch]). */
    val overall: Float
        get() {
            if (done) return 1f
            var sum = 0f
            for (s in plan) {
                if (s.ordinal < stage.ordinal) sum += s.weight
                else if (s == stage) sum += s.weight * stageProgress
            }
            val one = (sum / plan.sumOf { it.weight.toDouble() }.toFloat()).coerceIn(0f, 1f)
            return batch?.let { ((it.index + one) / it.total).coerceIn(0f, 1f) } ?: one
        }
}

/** What the model will be given: the 512 px frame after background removal, and warnings about it. */
class Preview(
    val source: Bitmap,
    val removeBackground: Boolean,
    val framed: Bitmap,
    val issues: List<ImageIssue>,
    /** The image actually processed: [source], or its 4x upscale when that extra is on. */
    val work: Bitmap = source,
    /** Tap-to-select points in [work] pixels; when set they decide the object instead of background removal. */
    val points: List<Pair<Float, Float>> = emptyList(),
    /** [work] with everything outside the selection dimmed, shown while tapping. */
    val selection: Bitmap? = null,
    /** [work] with the foreground as alpha, before framing (TripoSG frames it its own way). */
    val cut: Bitmap? = null,
    /** Background removal failed or it is a screenshot, so MobileSAM picked the object by itself (shown as a suggestion). */
    val autoPicked: Boolean = false,
)

data class Project(
    val id: String,
    val name: String,
    val created: Long,
    val backend: String,
    val quality: String,
    val seconds: Double,
    val vertices: Int,
    val triangles: Int,
    /** Seconds per pipeline stage (Stage names), for the result screen and diagnostics. */
    val timings: Map<String, Double> = emptyMap(),
    /** TRIPOSR, TRIPOSG or a Creations.Kind name; inferred for projects saved before it existed. */
    val kind: String = "",
    /** A print product's text and options (JSON), so it can be opened again and changed. */
    val params: String = "",
    /** Liked by the user: listed under its own tab and never cleared away. */
    val favorite: Boolean = false,
    /** Several results of the same photo (Variants.kt), main first; empty for a project with one result. */
    val variants: List<Variant> = emptyList(),
) {
    /** Gallery tab: "sr" (fast, triplane models), "sg" (accurate, diffusion models) or "craft". */
    val group: String get() {
        val g = Generator.ofKind(kind)
        return when {
            g != null -> if (g.family == Family.DIFFUSION) "sg" else "sr"
            kind.isEmpty() && Stage.DENOISE.name in timings -> "sg"
            kind.isEmpty() && backend != "—" -> "sr"
            else -> "craft"
        }
    }
    /** The picture the model was made from, for "create again" (thumbnail only for older projects). */
    fun source(ctx: Context): Bitmap? = (File(dir(ctx), "source.jpg").takeIf { it.exists() } ?: File(dir(ctx), "thumb.png")
        .takeIf { it.exists() })?.let { BitmapFactory.decodeFile(it.absolutePath) }

    /** Image -> mesh with vertex colors (encode, density field, surface, colors). */
    val geometrySeconds: Double get() = listOf(Stage.ENCODE, Stage.DENOISE, Stage.FIELD, Stage.SURFACE, Stage.COLOR).sumOf { timings[it.name] ?: 0.0 }
    val textureSeconds: Double? get() = timings[Stage.TEXTURE.name]

    fun dir(ctx: Context) = File(File(ctx.filesDir, "projects"), id)
    fun thumb(ctx: Context): Bitmap? = File(dir(ctx), "thumb.png").takeIf { it.exists() }
        ?.let { BitmapFactory.decodeFile(it.absolutePath) }
    /** The model itself, drawn from the front-right ([MeshRender]); null until drawn. */
    fun render(ctx: Context): Bitmap? = File(dir(ctx), "render.png").takeIf { it.exists() }
        ?.let { BitmapFactory.decodeFile(it.absolutePath) }
    val date: String get() = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(Date(created))
}

/**
 * App-wide state. It lives in the Application (not the Activity) so a running reconstruction
 * keeps going when the user leaves the app; ProcessingService keeps the process alive meanwhile.
 */
object AppState {
    lateinit var app: Context; private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var engine: TripoEngine? = null
    private var runningJob: Job? = null
    @Volatile private var cancelRequested = false

    val backStack = mutableStateListOf<Screen>(Screen.Home)

    /** The "what do you want to make?" sheet opened by the + button. */
    var createMenu by mutableStateOf(false)
    /** Which printable the creations screen opens on. */
    var extraKind by mutableStateOf(Creations.Kind.LITHOPHANE)
    /** 0 = terms, 1 = privacy, 2 = open-source licenses. */
    var legalTab by mutableIntStateOf(0)

    /** The group the Category screen shows (a ui Category name). */
    var category by mutableStateOf("PHOTO")

    fun openCategory(name: String) { category = name; navigate(Screen.Category) }

    /** What the product screen opens with: a saved product being changed, or a preset. Taken once. */
    class Draft(val kind: Creations.Kind, val text: String, val options: Creations.Options, val image: Bitmap?)
    var draft: Draft? = null

    /** Opens a saved print product in its screen again, with the text, picture and options it was made with. */
    fun editAgain(p: Project) {
        scope.launch {
            val kind = runCatching { Creations.Kind.valueOf(p.kind) }.getOrNull() ?: return@launch
            val (text, options) = Creations.decode(p.params) ?: return@launch
            val image = withContext(Dispatchers.IO) { File(p.dir(app), "source.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) } }
            withContext(Dispatchers.Main) { draft = Draft(kind, text, options, image); openExtra(kind) }
        }
    }

    /** Counts how often each thing is made, for "used lately" on the home screen. */
    fun used(id: String) { prefs().edit().putInt("used_$id", prefs().getInt("used_$id", 0) + 1).putLong("usedAt_$id", System.currentTimeMillis()).apply() }

    /** Ids made most often (latest first among equals). */
    fun mostUsed(n: Int): List<String> = prefs().all.keys.filter { it.startsWith("used_") }.map { it.removePrefix("used_") }
        .sortedWith(compareByDescending<String> { prefs().getInt("used_$it", 0) }.thenByDescending { prefs().getLong("usedAt_$it", 0) }).take(n)

    /** The print format the export button offers: the one used last. */
    var printFormat: String
        get() = prefs().getString("print_format", ExportFormat.THREE_MF.name)!!
        set(v) { prefs().edit().putString("print_format", v).apply() }

    fun openExtra(kind: Creations.Kind) {
        createMenu = false
        extraKind = kind
        navigate(Screen.Extra)
    }

    fun openLegal(tab: Int) {
        legalTab = tab
        navigate(Screen.Legal)
    }
    val screen: Screen get() = backStack.last()

    var input by mutableStateOf<Bitmap?>(null)
    var framed by mutableStateOf<Bitmap?>(null)
    var preview by mutableStateOf<Preview?>(null)
    var previewBusy by mutableStateOf(false)
    private var sourceInfo = SourceInfo()
    private var previewJob: Job? = null
    var job by mutableStateOf<JobState?>(null)
    var project by mutableStateOf<Project?>(null)
    var mesh by mutableStateOf<Mesh?>(null)
    var originalMesh: Mesh? = null
    val projects = mutableStateListOf<Project>()
    var update by mutableStateOf<Updater.Update?>(null)
    /** Shown once on the home screen, e.g. "NPU crashed, switched to GPU". */
    var notice by mutableStateOf<String?>(null)
    /** The next model shown opens straight in touch editing (a shape made to be sculpted). */
    var editOnOpen = false

    private fun prefs() = app.getSharedPreferences("state", Context.MODE_PRIVATE)

    fun init(context: Context) {
        app = context.applicationContext
        // The previous run died while a backend was in use. Only count it against the backend when
        // Android reports an abnormal exit (crash / native crash / ANR / low memory), not a force-stop.
        prefs().getString("active_backend", null)?.let { name ->
            prefs().edit().remove("active_backend").commit()
            if (!CrashLog.previousSessionCrashed) return@let
            val crashed = Backend.valueOf(name)
            prefs().edit().putBoolean("crashed_${name}", true).commit()
            CrashLog.log("Previous run died while using ${name}")
            if (crashed != Backend.CPU) {
                if (Settings.backendChoice(app) == crashed) Settings.setBackendChoice(app, null)
                TurboProcessor.afterCrash(app, crashed)
                notice = tr("בהפעלה הקודמת האפליקציה נסגרה בזמן עבודה על {0}. ", crashed.label) +
                    tr("מעכשיו המצב האוטומטי ידלג עליו. אפשר לאפס בהגדרות, ודוח הקריסה זמין להעתקה.")
            }
        }
        TurboProcessor.init(app)
        scope.launch { reloadProjects(); drawMissingRenders() }
        scope.launch(Dispatchers.IO) { Health.runStartupChecks(app) }
    }

    fun crashedBefore(b: Backend) = prefs().getBoolean("crashed_${b.name}", false)
    fun clearCrashed(b: Backend) = prefs().edit().remove("crashed_${b.name}").apply()

    fun navigate(s: Screen) {
        if (screen != s) { backStack.add(s); CrashLog.log("Screen: ${s} · ${CrashLog.mem()}") }
    }

    fun navigateRoot(s: Screen) {
        CrashLog.log("Screen: ${s} (from the bottom bar or a shortcut) · ${CrashLog.mem()}")
        backStack.clear()
        backStack.add(Screen.Home)
        if (s != Screen.Home) backStack.add(s)
    }

    /** Returns false when there is nothing to go back to. */
    fun back(): Boolean {
        if (backStack.size <= 1) return false
        backStack.removeAt(backStack.lastIndex)
        CrashLog.log("Back to ${screen}")
        return true
    }

    fun setImage(bmp: Bitmap, info: SourceInfo = SourceInfo()) {
        input = bmp
        framed = null
        preview = null
        sourceInfo = info
        tapPoints = emptyList()
        refreshPreview(Settings.removeBackground(app))
    }

    /** Tap-to-select points (in the preview's work-image pixels). */
    var tapPoints by mutableStateOf<List<Pair<Float, Float>>>(emptyList()); private set
    private var sam: Pair<Bitmap, Enhance.SamImage>? = null
    private var upscaled: Pair<Bitmap, Bitmap>? = null

    fun tap(x: Float, y: Float) {
        tapPoints = tapPoints + (x to y)
        refreshPreview(Settings.removeBackground(app))
    }

    fun clearTaps() {
        tapPoints = emptyList()
        refreshPreview(Settings.removeBackground(app))
    }

    @Synchronized
    private fun engine(): TripoEngine = engine ?: TripoEngine(app).also { engine = it }

    /** The last other triplane model used, kept open between runs like TripoSR's sessions. */
    private var otherEngine: ModelEngine? = null

    /** The engine that runs [g] (see Engines.kt). */
    @Synchronized
    private fun modelEngine(g: Generator): ModelEngine {
        // Graphs another model kept open (NpuPool) go first: the SF3D-after-Turbo memory crash.
        NpuPool.closeOthers(g)
        if (g == Generator.TRIPOSR) return Engines.create(app, g) { engine() }
        // One model in memory at a time: a diffusion model needs the room the open triplane model holds.
        if (g.family != Family.TRIPLANE) { closeOtherEngine(); return Engines.create(app, g) { engine() } }
        otherEngine?.takeIf { it.model == g }?.let { return it }
        otherEngine?.close()
        return Engines.create(app, g) { engine() }.also { otherEngine = it }
    }

    @Synchronized
    private fun closeOtherEngine() {
        otherEngine?.close()
        otherEngine = null
    }

    /** The built-in background-removal model (u2netp, shipped in the APK). */
    fun segmenter() = engine().segmenter()

    /**
     * Runs background removal and framing for the current image in the background, so the user
     * sees what the model will get (and any warnings) before starting. [start] reuses the result.
     */
    fun refreshPreview(removeBackground: Boolean) {
        val img = input ?: return
        val current = preview
        val points = tapPoints
        if (current != null && current.source === img && current.removeBackground == removeBackground && current.points == points) return
        previewJob?.cancel()
        previewBusy = true
        previewJob = scope.launch {
            val p = runCatching { makePreview(img, removeBackground, points) }
                .onFailure { if (it !is kotlinx.coroutines.CancellationException) CrashLog.error("preview", it) }
                .getOrNull()
            withContext(Dispatchers.Main) {
                if (input === img && p != null) preview = p
                if (input === img) previewBusy = false
            }
        }
    }

    private fun makePreview(img: Bitmap, removeBackground: Boolean, points: List<Pair<Float, Float>>): Preview {
        val t0 = System.nanoTime()
        // Optional extras, each only if installed and switched on in Settings.
        val work = when {
            !Enhance.shouldUpscale(app, img) -> img
            upscaled?.first === img -> upscaled!!.second
            else -> Enhance.upscale(app, img).also { upscaled = img to it; CrashLog.log("Upscaled ${img.width}x${img.height} -> ${it.width}x${it.height}") }
        }
        var selection: Bitmap? = null
        fun samOf(work: Bitmap) = sam?.takeIf { it.first === work }?.second ?: Enhance.samEncode(app, work).also { sam = work to it }
        var cut = when {
            points.isNotEmpty() && Extras.ready(app, Extras.TAP) -> {
                val mask = Enhance.samMask(app, samOf(work), points)
                selection = dimOutside(work, mask)
                Enhance.applyMask(work, mask)
            }
            removeBackground -> Enhance.removeBackground(app, work) { engine().segmenter() }
            else -> work.copy(Bitmap.Config.ARGB_8888, false)
        }
        val masked = removeBackground || points.isNotEmpty()
        // Suggest the upscale extra for a tiny object only when it would run on this image.
        val upscaleOffered = !Extras.active(app, Extras.UPSCALE) && maxOf(img.width, img.height) <= Enhance.UPSCALE_MAX_INPUT
        var check = Preprocess.check(work, cut, masked, sourceInfo, upscaleOffered)
        // The cut-out looks wrong (or it's a screenshot) and MobileSAM is installed: pick the object by itself.
        var auto = false
        if (points.isEmpty() && removeBackground && Extras.ready(app, Extras.TAP) && AutoPick.wanted(check)) {
            CrashLog.log("Auto pick wanted: issues=${check.issues} ${check.score?.describe() ?: ""}")
            runCatching { AutoPick.run(app, work, check) { samOf(work) } }
                .onFailure { CrashLog.error("auto pick", it) }.getOrNull()?.let { pick ->
                    selection = dimOutside(work, pick.mask)
                    cut = Enhance.applyMask(work, pick.mask)
                    check = Preprocess.check(work, cut, true, sourceInfo, upscaleOffered)
                    auto = true
                }
        }
        if (masked) cut = runCatching { Preprocess.cleanCut(cut) }.onFailure { CrashLog.error("mask cleanup", it) }.getOrDefault(cut)
        val framed = Preprocess.frameForeground(cut)
        CrashLog.log("Preview in %.2fs: removeBg=${removeBackground} taps=${points.size} auto=${auto} extras=${Extras.describe(app)} issues=${check.issues} ".format((System.nanoTime() - t0) / 1e9) +
            check.stats.entries.joinToString { "%s=%.3f".format(it.key, it.value) })
        return Preview(img, removeBackground, framed, check.issues, work, points, selection, cut, auto)
    }

    private fun dimOutside(src: Bitmap, mask: IntArray): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
        for (i in px.indices) if (mask[i] < 128) {
            val c = px[i]
            px[i] = android.graphics.Color.rgb(android.graphics.Color.red(c) / 4, android.graphics.Color.green(c) / 4, android.graphics.Color.blue(c) / 4 + 20)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Starts a generation with [model], or the model chosen in Settings when null. Returns why it
     * did not start (the lab app's memory and storage check), or null.
     */
    fun start(choice: Backend?, requested: Quality, removeBackground: Boolean, smooth: Boolean, model: Generator? = null,
              newSeed: Boolean = false): String? {
        val image = input ?: return null
        if (runningJob?.isActive == true) return null
        val generator = model ?: Settings.generator(app)
        lastStart = LastStart(choice, requested, removeBackground, smooth, generator, newSeed)
        // The lab app checks RAM, Java heap and storage first (DeviceProfile.startCheck): it refuses instead of
        // being killed halfway, and lowers the detail level only when the finer grid can't fit the heap.
        var quality = requested
        var note: String? = null
        // Another model's graphs kept open (NpuPool) are closed before the memory check; this model's count as free.
        NpuPool.closeOthers(generator)
        if (BuildConfig.LAB) DeviceReader.spec(generator)?.let { spec ->
            val prof = DeviceReader.profile(app, gc = true)
            val i = prof.info
            val check = prof.startCheck(spec, requested.resolution, i.availRamMb + NpuPool.pooledMb(), i.heapUsedMb, i.freeStorageMb,
                DeviceReader.largestGraphMb(app, generator))
            CrashLog.log("Start check ${generator.id}: ok=${check.ok} grid=${check.grid} ${check.notes.joinToString()} ${check.message ?: ""}")
            if (!check.ok) return check.message ?: tr("אי אפשר להתחיל עכשיו")
            if (generator.family == Family.TRIPLANE && check.grid != requested.resolution) {
                quality = Quality.entries.firstOrNull { it.resolution == check.grid } ?: requested
                note = check.message
            }
        }
        cancelRequested = false
        // The lab app's models run on the NPU (Turbo where TurboProcessor says); the processor test (TripoSR's graphs) never runs there, so its guess would say CPU.
        job = JobState(backend = Engines.expected(app, generator, choice),
            status = tr("מתחיל..."), plan = generator.stages, note = note, model = generator.label)
        navigate(Screen.Processing)
        ProcessingService.start(app)
        CrashLog.log("Job start: generator=${generator} backend=${choice ?: "AUTO"} quality=${quality} removeBg=${removeBackground} smooth=${smooth} " +
            "image=${image.width}x${image.height}")

        runningJob = scope.launch {
            var loadSeconds = 0.0
            var segSeconds = 0.0
            val jobStart = System.nanoTime()
            try {
                fun stage(s: Stage, p: Float, status: String = s.label) {
                    job = job?.copy(stage = s, stageProgress = p, status = if (status == s.label) job?.label(s) ?: status else status)
                }
                val eng = modelEngine(generator)
                val ej = EngineJob(choice, quality, smooth, newSeed = newSeed,
                    stage = { s, p, status -> stage(s, p, status) },
                    cancelled = { cancelRequested },
                    onAttempt = { b ->
                        // Written synchronously: if the process dies inside native code we find it on next launch.
                        prefs().edit().putString("active_backend", b.name).commit()
                        job = job?.copy(backend = b)
                    })
                val loadStart = System.nanoTime()
                eng.load(ej)
                loadSeconds = (System.nanoTime() - loadStart) / 1e9

                stage(Stage.SEGMENT, 0f)
                val segStart = System.nanoTime()
                val ready = preview?.takeIf { it.source === image && (generator.family == Family.TRIPLANE || it.cut != null) && (it.points.isNotEmpty() || it.removeBackground == removeBackground) }
                val pv = ready ?: makePreview(image, removeBackground, tapPoints)
                framed = pv.framed
                segSeconds = (System.nanoTime() - segStart) / 1e9
                CrashLog.log("Frame ${if (ready != null) "from preview" else "computed"} in %.2fs, warnings=${ready?.issues}".format(segSeconds))

                val t0 = System.nanoTime()
                val raw = eng.generate(ej, pv)
                // Stable Fast 3D rebuilds the object as the camera saw it, so a photo from above leans: stand it on its base.
                val out = if (generator == Generator.SF3D || generator == Generator.SPAR3D) EngineResult(Upright.stand(raw.mesh, CaptureTilt.pitchFor(image)), raw.timings, raw.backend, raw.quality) else raw
                val seconds = (System.nanoTime() - t0) / 1e9

                val timings = LinkedHashMap<String, Double>()
                if (generator.family == Family.TRIPLANE) timings[Stage.LOAD.name] = loadSeconds
                timings[Stage.SEGMENT.name] = segSeconds
                for ((s, t) in out.timings) timings[s.name] = t
                Engines.record(app, generator, out.backend, timings, (System.nanoTime() - jobStart) / 1e9,
                    out.mesh.triangleCount, out.quality)
                finish(out.mesh, pv.framed, out.backend.short, out.quality, timings, seconds, image, generator.name)
            } catch (e: kotlinx.coroutines.CancellationException) {
                CrashLog.log("Job cancelled")
                job = null
                withContext(Dispatchers.Main) { if (screen == Screen.Processing) back() }
            } catch (e: Throwable) {
                // Includes OutOfMemoryError: report it instead of crashing the app.
                CrashLog.error("reconstruction", e)
                job = job?.copy(error = (e.message ?: e.javaClass.simpleName).take(300), errorTech = Failures.techOf(e).take(600))
                runCatching {
                    Engines.record(app, generator, job?.backend, mapOf(Stage.LOAD.name to loadSeconds, Stage.SEGMENT.name to segSeconds),
                        (System.nanoTime() - jobStart) / 1e9, 0, "", error = e.message ?: e.javaClass.simpleName)
                }
                if (e is OutOfMemoryError) { engine?.close(); engine = null; closeOtherEngine(); NpuPool.closeAll("out of memory") }
            } finally {
                prefs().edit().remove("active_backend").commit()
                ProcessingService.finished(app)
            }
        }
        return null
    }

    private suspend fun finish(m: Mesh, thumb: Bitmap, backend: String, quality: String, timings: Map<String, Double>, seconds: Double,
                               source: Bitmap, kind: String) {
        val p = saveProject(m, thumb, backend, quality, (System.currentTimeMillis() - job!!.startedAt) / 1000.0, timings,
            source = source, kind = kind)
        CrashLog.log(("Job done in %.1fs (pipeline %.1fs): geometry %.2fs, texture %s, ${m.triangleCount} triangles, " +
            "texture ${m.texture?.size ?: 0}px").format(p.seconds, seconds, p.geometrySeconds,
            p.textureSeconds?.let { "%.2fs".format(it) } ?: "off"))
        withContext(Dispatchers.Main) {
            originalMesh = m
            mesh = m
            project = p
            variantIndex = 0
            input = null // the next "create" starts from a fresh image
            preview = null
            job = job?.copy(done = true, stageProgress = 1f, status = tr("המודל מוכן!"))
            freshId = p.id; spinFor = p.id
            if (screen == Screen.Processing) showResult()
        }
    }

    /** "Create again": the project's picture goes back to the create screen, with today's settings. */
    fun recreate(p: Project) {
        if (isRunning) { navigate(Screen.Processing); return }
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { p.source(app) }
            withContext(Dispatchers.Main) {
                if (bmp == null) { notice = tr("התמונה המקורית של המודל הזה לא נשמרה"); return@withContext }
                if (job?.done == true) job = null
                setImage(bmp)
                navigate(Screen.Create)
            }
        }
    }

    /** The "+" / "create" entry point: shows the running job, or a fresh create screen. */
    fun startNew() {
        if (isRunning) navigate(Screen.Processing)
        else {
            if (job?.done == true) job = null
            navigate(Screen.Create)
        }
    }

    /** Opens the finished job's model (from the processing screen, the home card or the notification). */
    fun showResult() {
        if (mesh == null) return
        // Back from a fresh model goes to the gallery, not to the create screen it came from.
        navigateRoot(Screen.Projects)
        navigate(Screen.Result)
        if (job?.done == true) job = null
    }

    /**
     * The processing screen found no job. It leaves only while it is still the screen on show: during
     * the screen change its old copy stays composed for a moment (AnimatedContent fading it out), and
     * [showResult] clearing the job made it go back from the fresh Result to Projects (build 146).
     */
    fun processingWithoutJob() {
        if (screen == Screen.Processing) back()
    }

    /** "Back" under a failed job. */
    fun leaveFailed() {
        job = null
        if (screen == Screen.Processing) back()
    }

    // ---- trying again (Failures, and the "thin result" card)
    private class LastStart(val choice: Backend?, val quality: Quality, val removeBackground: Boolean, val smooth: Boolean,
                            val model: Generator, val newSeed: Boolean)
    private var lastStart: LastStart? = null

    /** The project made by the last generation in this session (the result screen's hints are for it only). */
    var freshId by mutableStateOf<String?>(null)
    /** The project whose result screen turns the model once when it opens; taken by [takeSpin]. */
    private var spinFor: String? = null

    /** True once for a freshly made model: its viewer turns around once. */
    fun takeSpin(projectId: String): Boolean = (spinFor == projectId).also { if (it) spinFor = null }

    /**
     * Runs the failed job again with the same picture and settings; [freeFirst] closes every model
     * session first (memory or NPU failures). A start-check refusal shows as the job's error.
     */
    fun retry(freeFirst: Boolean) {
        val a = lastStart ?: return
        if (isRunning) return
        if (input == null) { leaveFailed(); return }
        if (freeFirst) {
            CrashLog.log("Retry: closing model sessions first · ${CrashLog.mem()}")
            resetEngine()
            System.gc()
        }
        CrashLog.log("Retry ${a.model.id} (same picture and settings)")
        start(a.choice, a.quality, a.removeBackground, a.smooth, a.model, a.newSeed)?.let { refused ->
            job = JobState(error = refused, errorTech = Failures.START_CHECK, plan = a.model.stages, model = a.model.label,
                backend = job?.backend ?: Backend.NPU)
        }
    }

    /**
     * The "thin result" card: makes [p] again from its saved picture with another random seed, for
     * this run only (the random-seed setting stays as it is). [refused] gets why it did not start.
     */
    fun rerunWithNewSeed(p: Project, refused: (String) -> Unit) {
        if (isRunning) { navigate(Screen.Processing); return }
        val g = Generator.ofKind(p.kind) ?: return
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { p.source(app) }
            withContext(Dispatchers.Main) {
                if (bmp == null) { refused(tr("התמונה המקורית של המודל הזה לא נשמרה")); return@withContext }
                if (job?.done == true) job = null
                previewJob?.cancel(); previewBusy = false
                input = bmp; framed = null; preview = null; tapPoints = emptyList(); sourceInfo = SourceInfo()
                val a = lastStart?.takeIf { it.model == g }
                CrashLog.log("Again with another seed: ${g.id} from project ${p.id} (${p.triangles} triangles)")
                start(a?.choice ?: Settings.backendChoice(app), a?.quality ?: Settings.quality(app),
                    a?.removeBackground ?: Settings.removeBackground(app), a?.smooth ?: Settings.smooth(app), g, newSeed = true)
                    ?.let(refused)
            }
        }
    }

    /** Closes the model sessions, e.g. before the model files are deleted. */
    fun resetEngine() {
        if (isRunning) return
        engine?.close()
        engine = null
        closeOtherEngine()
        NpuPool.closeAll("model files changing")
    }

    fun cancel() {
        cancelRequested = true
    }

    private var preloadJob: Job? = null
    private var preloaded: Generator? = null

    /** Create screen: opens [g]'s first encoder graph ahead while the user decides (Engines.preload). */
    fun preload(g: Generator) {
        val pv = preview ?: return
        if (!::app.isInitialized || isRunning) return
        preloadJob?.cancel()
        // Another model picked: what was opened ahead for the last one goes (also one still opening).
        if (preloaded != null && preloaded != g) NpuPool.dropPreloaded()
        preloaded = g
        preloadJob = scope.launch(Dispatchers.IO) {
            runCatching { Engines.preload(app, g, pv, isRunning) }.onFailure { CrashLog.log("Opening ahead failed: ${it.message}") }
        }
    }

    /** The create screen was left: what was opened ahead and not used is closed (not when a run took over). */
    fun cancelPreload() {
        preloadJob?.cancel()
        preloaded = null
        if (!isRunning) NpuPool.dropPreloaded()
    }

    val isRunning get() = runningJob?.isActive == true

    private fun projectsDir() = File(app.filesDir, "projects").apply { mkdirs() }

    fun saveProject(mesh: Mesh, thumb: Bitmap, backend: String, quality: String, seconds: Double,
                    timings: Map<String, Double>, name: String = tr("מודל {0}", projects.size + 1),
                    source: Bitmap? = null, kind: String = "", params: String = ""): Project {
        val id = System.currentTimeMillis().toString()
        val p = Project(id, name, System.currentTimeMillis(), backend, quality,
            seconds, mesh.vertexCount, mesh.triangleCount, timings, kind, params)
        val dir = p.dir(app).apply { mkdirs() }
        source?.let { src ->
            val s = minOf(1f, 1536f / maxOf(src.width, src.height))
            val b = if (s < 1f) Bitmap.createScaledBitmap(src, (src.width * s).toInt(), (src.height * s).toInt(), true) else src
            File(dir, "source.jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            CaptureTilt.save(dir, CaptureTilt.pitchFor(src))
        }
        MeshTools.save(mesh, File(dir, "mesh.bin"))
        File(dir, "thumb.png").outputStream().use {
            Bitmap.createScaledBitmap(thumb, 256, 256, true).compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        writeMeta(p)
        scope.launch { drawRender(p, mesh) }
        scope.launch(Dispatchers.Main) { projects.add(0, p); prune(p) }
        CreateWidget.refresh(app)
        return p
    }

    private fun writeMeta(p: Project) {
        File(p.dir(app), "meta.json").writeText(Variants.toJson(p).toString())
    }

    /** Reads saved projects from disk (blocking; snapshot state lists are safe to update from any thread). */
    fun reloadProjects() {
        val list = projectsDir().listFiles()?.mapNotNull { dir ->
            runCatching { Variants.fromJson(dir.name, JSONObject(File(dir, "meta.json").readText())) }.getOrNull()
        }?.sortedByDescending { it.created } ?: emptyList()
        synchronized(projects) { projects.clear(); projects.addAll(list) }
    }

    /** Shows a freshly made model (from [start] or [Creations]) with back leading to the gallery. */
    fun showNew(m: Mesh, p: Project) {
        originalMesh = m; mesh = m; project = p; variantIndex = 0
        if (!editOnOpen) spinFor = p.id
        navigateRoot(Screen.Projects)
        navigate(Screen.Result)
    }

    private var openJob: Job? = null

    fun open(p: Project) {
        // A second tap (or another project) while one is still loading replaces it: two dense
        // models loading at once is how memory ran out.
        openJob?.cancel()
        val file = File(p.dir(app), "mesh.bin")
        CrashLog.log("Open project ${p.id} \"${p.name}\" kind=${p.kind.ifBlank { "photo" }} ${p.triangles} triangles, " +
            "file ${file.length() shr 10} KB · ${CrashLog.mem()}")
        openJob = scope.launch {
            try {
                val t0 = System.nanoTime()
                val m = MeshTools.load(file)
                ensureActive()
                withContext(Dispatchers.Main) {
                    originalMesh = m; mesh = m; project = p; variantIndex = 0
                    navigate(Screen.Result)
                }
                CrashLog.log("Project loaded in %d ms (texture: %s) · %s".format((System.nanoTime() - t0) / 1_000_000,
                    if (m.texture != null) "${m.texture!!.size}px" else "none", CrashLog.memFull()))
            } catch (e: kotlinx.coroutines.CancellationException) {
                CrashLog.log("Opening ${p.id} replaced by a newer tap")
            } catch (e: Throwable) {
                CrashLog.error("open project ${p.id}", e)
                notice = tr("לא הצלחתי לפתוח את הפרויקט: {0}", e.message)
            }
        }
    }

    fun delete(p: Project) {
        p.dir(app).deleteRecursively()
        projects.remove(p)
        if (project?.id == p.id) { project = null; mesh = null }
        CreateWidget.refresh(app)
    }

    /**
     * Clears the oldest projects beyond the number kept (Settings). Liked projects, the one just
     * made and the one open never go.
     */
    private fun prune(fresh: Project) {
        val keep = Settings.keepProjects(app)
        if (keep <= 0) return
        val old = projects.filter { !it.favorite && it.id != fresh.id && it.id != project?.id }.drop(keep - 1)
        if (old.isEmpty()) return
        CrashLog.log("Cleared ${old.size} old project(s): the newest ${keep} are kept")
        old.forEach { delete(it) }
    }

    fun toggleFavorite(p: Project) {
        val n = p.copy(favorite = !p.favorite)
        writeMeta(n)
        val i = projects.indexOfFirst { it.id == p.id }
        if (i >= 0) projects[i] = n
        if (project?.id == p.id) project = n
    }

    fun rename(p: Project, name: String) {
        val n = p.copy(name = name)
        writeMeta(n)
        val i = projects.indexOfFirst { it.id == p.id }
        if (i >= 0) projects[i] = n
        if (project?.id == p.id) project = n
    }

    /** Saves an edited mesh over the project's stored mesh. */
    fun saveEdits(m: Mesh) {
        val p = project ?: return
        // A project with several results: the edit goes to the one open (Variants.kt).
        val v = p.allVariants.getOrNull(variantIndex) ?: p.allVariants[0]
        MeshTools.save(m, File(p.dir(app), v.file))
        val n = if (p.variants.isEmpty()) p.copy(vertices = m.vertexCount, triangles = m.triangleCount)
            else p.withVariants(p.variants.map { if (it === v) it.copy(vertices = m.vertexCount, triangles = m.triangleCount) else it })
        writeMeta(n)
        val i = projects.indexOfFirst { it.id == p.id }
        if (i >= 0) projects[i] = n
        project = n
        originalMesh = m
        scope.launch { drawRender(n, m, v.renderFile) }
    }

    /** Bumped when a project card's picture of the model is (re)drawn. */
    var renders by mutableIntStateOf(0)

    /** Draws the card picture of [p]'s model; TripoSG models stay clay-colored, as they open. */
    fun drawRender(p: Project, m: Mesh, file: String = "render.png") {
        runCatching {
            val b = MeshRender.render(m, colors = p.group != "sg")
            File(p.dir(app), file).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            renders++
        }.onFailure { CrashLog.error("render ${p.id}", it) }
    }

    /** Projects saved before cards showed the model: draw them once, newest first, in the background. */
    private fun drawMissingRenders() {
        for (p in projects.toList()) {
            if (File(p.dir(app), "render.png").exists()) continue
            CrashLog.log("Drawing the card picture of ${p.id} (${p.triangles} triangles)")
            runCatching { drawRender(p, MeshTools.load(File(p.dir(app), "mesh.bin"))) }
        }
    }

    // ---------------------------------------------------------------- several results of one photo (Variants.kt)

    /** Which result of [project] the result screen shows (0 = the main one, mesh.bin). */
    var variantIndex by mutableIntStateOf(0)
    private var variantLoad: Job? = null

    /** Models this phone can run now (installed, and DeviceProfile offers them), for "compare all models". */
    fun compareModels(): List<Generator> = Generator.entries.filter { it.ready(app) && it.unavailableReason(app) == null }

    /** [n] versions of [g] from the current picture, each from another seed (one run for a model without seeds). */
    fun startVersions(g: Generator, n: Int, choice: Backend?, quality: Quality, removeBackground: Boolean, smooth: Boolean): String? {
        val image = input ?: return null
        return runBatch(Variants.versionsPlan(g, n, Settings.randomSeed(app)), image, choice, quality, removeBackground, smooth, null)
    }

    /** The current picture through every model this phone can run, fastest first, in one project. */
    fun startCompare(choice: Backend?, quality: Quality, removeBackground: Boolean, smooth: Boolean): String? {
        val image = input ?: return null
        val plan = Variants.comparePlan(compareModels(), Settings.randomSeed(app))
        if (plan.isEmpty()) return tr("אין מודל מותקן שהטלפון הזה יכול להריץ")
        return runBatch(plan, image, choice, quality, removeBackground, smooth, null)
    }

    /** "עוד גרסה": the open result's model again with a new seed, added to the same project. Errors go to [onError]. */
    fun moreVariant(onError: (String) -> Unit) {
        if (isRunning) { navigate(Screen.Processing); return }
        val p = project ?: return
        val v = p.allVariants.getOrNull(variantIndex) ?: return
        val g = Generator.ofKind(v.kind)
        if (g == null || !Variants.seedable(g)) { onError(tr("המודל הזה נותן תמיד אותה צורה לאותה תמונה, אז אין לו גרסאות אחרות")); return }
        if (!g.ready(app)) { onError(tr("קודם צריך להוריד את {0} (עוד › מודלים ומעבדים)", g.label)); return }
        g.unavailableReason(app)?.let { onError(it); return }
        scope.launch {
            val src = withContext(Dispatchers.IO) { runCatching { File(p.dir(app), "source.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) } }.getOrNull() }
            withContext(Dispatchers.Main) {
                if (src == null) { onError(tr("התמונה המקורית של המודל הזה לא נשמרה")); return@withContext }
                val used = p.allVariants.filter { it.kind == v.kind }.map { it.seed }.toSet()
                val plan = Variants.versionsPlan(g, 1, true, used)
                runBatch(plan, src, if (BuildConfig.LAB) null else Settings.backendChoice(app), Settings.quality(app),
                    Settings.removeBackground(app), Settings.smooth(app), p)?.let(onError)
            }
        }
    }

    /** Shows result [i] of the open project; the viewer keeps its camera, so it is the same angle. */
    fun selectVariant(i: Int) {
        val p = project ?: return
        val v = p.allVariants.getOrNull(i) ?: return
        if (i == variantIndex) return
        variantLoad?.cancel()
        variantLoad = scope.launch {
            try {
                val t0 = System.nanoTime()
                val m = MeshTools.load(File(p.dir(app), v.file))
                ensureActive()
                withContext(Dispatchers.Main) {
                    if (project?.id == p.id) { originalMesh = m; mesh = m; variantIndex = i }
                }
                CrashLog.log("Variant ${i + 1}/${p.variantCount} of ${p.id} (${v.kind} seed=${v.seed}, ${v.triangles} triangles) in %d ms · %s"
                    .format((System.nanoTime() - t0) / 1_000_000, CrashLog.mem()))
            } catch (e: kotlinx.coroutines.CancellationException) {
            } catch (e: Throwable) {
                CrashLog.error("open variant ${v.file}", e)
                notice = tr("לא הצלחתי לפתוח את הגרסה: {0}", e.message)
            }
        }
    }

    /** Makes result [i] the project's main one (its card, mesh.bin); [dropOthers] also deletes every other result. */
    fun keepVariant(i: Int, dropOthers: Boolean) {
        val p = project ?: return
        scope.launch(Dispatchers.IO) {
            val dir = p.dir(app)
            val (list, swaps) = Variants.makeMain(p.allVariants, i)
            runCatching {
                for ((a, b) in swaps) swapFiles(dir, a, b)
                val kept = if (dropOthers) list.take(1).also { _ -> list.drop(1).forEach { File(dir, it.file).delete(); File(dir, it.renderFile).delete() } } else list
                val n = p.withVariants(kept)
                writeMeta(n)
                CrashLog.log("Variant ${i + 1} of ${p.id} is now the main one (${kept[0].kind} seed=${kept[0].seed}), kept ${kept.size} of ${list.size}")
                withContext(Dispatchers.Main) {
                    val k = projects.indexOfFirst { it.id == p.id }
                    if (k >= 0) projects[k] = n
                    if (project?.id == p.id) { project = n; variantIndex = 0 }
                    renders++
                    CreateWidget.refresh(app)
                }
            }.onFailure { CrashLog.error("keep variant", it); notice = tr("השמירה נכשלה: {0}", it.message) }
        }
    }

    private fun swapFiles(dir: File, a: String, b: String) {
        val fa = File(dir, a); val fb = File(dir, b); val tmp = File(dir, "swap.tmp")
        tmp.delete()
        if (fa.exists() && !fa.renameTo(tmp)) throw java.io.IOException("rename $a")
        if (fb.exists() && !fb.renameTo(fa)) throw java.io.IOException("rename $b")
        if (tmp.exists() && !tmp.renameTo(fb)) throw java.io.IOException("rename back $a")
    }

    /** start()'s memory and storage check, for one model of a batch: the detail to use and a note, or why it can't run. */
    private class Checked(val quality: Quality, val note: String?, val error: String?)

    private fun checkStart(g: Generator, requested: Quality): Checked {
        if (!BuildConfig.LAB) return Checked(requested, null, null)
        val spec = DeviceReader.spec(g) ?: return Checked(requested, null, null)
        val prof = DeviceReader.profile(app, gc = true)
        val i = prof.info
        val check = prof.startCheck(spec, requested.resolution, i.availRamMb, i.heapUsedMb, i.freeStorageMb, DeviceReader.largestGraphMb(app, g))
        CrashLog.log("Start check ${g.id}: ok=${check.ok} grid=${check.grid} ${check.notes.joinToString()} ${check.message ?: ""}")
        if (!check.ok) return Checked(requested, null, check.message ?: tr("אי אפשר להתחיל עכשיו"))
        if (g.family == Family.TRIPLANE && check.grid != requested.resolution)
            return Checked(Quality.entries.firstOrNull { it.resolution == check.grid } ?: requested, check.message, null)
        return Checked(requested, null, null)
    }

    /** Closes the previous model's sessions before a batch opens another model (SF3D after Turbo ran out of memory). */
    private fun releaseModels(previous: Generator) {
        closeOtherEngine()
        if (previous == Generator.TRIPOSR) { engine?.close(); engine = null }
        System.gc()
        CrashLog.log("Batch: released ${previous.id} before the next model · ${CrashLog.memFull()}")
    }

    /**
     * Runs [plan] one generation after another, each saved as one result of a single project ([target], or a
     * new one made from the first result). Cancel stops the batch and keeps what is done; a failed run is
     * logged and skipped. Returns why it did not start, or null.
     */
    private fun runBatch(plan: List<Variants.Run>, image: Bitmap, choice: Backend?, requested: Quality, removeBackground: Boolean,
                         smooth: Boolean, target: Project?): String? {
        if (plan.isEmpty() || runningJob?.isActive == true) return null
        if (plan.size == 1 && target == null) return start(choice, requested, removeBackground, smooth, plan[0].generator)
        checkStart(plan[0].generator, requested).error?.let { return it }
        cancelRequested = false
        val first = plan[0].generator
        job = JobState(backend = Engines.expected(app, first, choice),
            status = tr("מתחיל..."), plan = first.stages, model = first.label, batch = Batch(0, plan.size, Variants.progressLine(plan, 0)))
        navigate(Screen.Processing)
        ProcessingService.start(app)
        val estimate = Variants.estimateSeconds(Engines.recentRuns(app), plan)
        CrashLog.log("Batch start: ${plan.joinToString { "${it.generator.id}/seed=${it.seed}" }} target=${target?.id ?: "new"} " +
            "estimate=%.0fs removeBg=${removeBackground} smooth=${smooth} image=${image.width}x${image.height} · ${CrashLog.memFull()}".format(estimate))
        val points = if (image === input) tapPoints else emptyList()
        runningJob = scope.launch {
            val batchStart = System.nanoTime()
            var proj: Project? = target?.let { t -> projects.firstOrNull { it.id == t.id } ?: t }
            var list: List<Variant> = proj?.allVariants ?: emptyList()
            var firstNew = -1
            val failures = ArrayList<String>()
            val done = ArrayList<String>()
            var cancelled = false
            var pv: Preview? = null
            var segSeconds = 0.0
            try {
                for ((k, r) in plan.withIndex()) {
                    if (cancelRequested) { cancelled = true; break }
                    val g = r.generator
                    if (k > 0 && plan[k - 1].generator != g) releaseModels(plan[k - 1].generator)
                    job = job?.copy(stage = Stage.LOAD, stageProgress = 0f, plan = g.stages, model = g.label, note = null,
                        status = tr("מתחיל..."), batch = Batch(k, plan.size, Variants.progressLine(plan, k), done.toList()))
                    val checked = checkStart(g, requested)
                    if (checked.error != null) { failures += "${g.label}: ${checked.error}"; continue }
                    if (checked.note != null) job = job?.copy(note = checked.note)
                    val runStart = System.nanoTime()
                    var loadSeconds = 0.0
                    try {
                        fun stage(s: Stage, p: Float, status: String = s.label) {
                            job = job?.copy(stage = s, stageProgress = p, status = if (status == s.label) job?.label(s) ?: status else status)
                        }
                        val eng = modelEngine(g)
                        val ej = EngineJob(choice, checked.quality, smooth,
                            stage = { s, p, status -> stage(s, p, status) },
                            cancelled = { cancelRequested },
                            onAttempt = { b -> prefs().edit().putString("active_backend", b.name).commit(); job = job?.copy(backend = b) },
                            seed = r.seed)
                        val loadStart = System.nanoTime()
                        eng.load(ej)
                        loadSeconds = (System.nanoTime() - loadStart) / 1e9
                        stage(Stage.SEGMENT, 0f)
                        // One prepared picture for every run, so repeat runs of a model on it can reuse its work.
                        val prepared = pv ?: run {
                            val segStart = System.nanoTime()
                            val ready = preview?.takeIf { it.source === image && it.cut != null && (it.points.isNotEmpty() || it.removeBackground == removeBackground) }
                            (ready ?: makePreview(image, removeBackground, points)).also {
                                segSeconds = (System.nanoTime() - segStart) / 1e9
                                framed = it.framed
                                CrashLog.log("Batch frame ${if (ready != null) "from preview" else "computed"} in %.2fs".format(segSeconds))
                            }
                        }
                        pv = prepared
                        val raw = eng.generate(ej, prepared)
                        val out = if (g == Generator.SF3D || g == Generator.SPAR3D) EngineResult(Upright.stand(raw.mesh, CaptureTilt.pitchFor(image)), raw.timings, raw.backend, raw.quality) else raw
                        val timings = LinkedHashMap<String, Double>()
                        if (g.family == Family.TRIPLANE) timings[Stage.LOAD.name] = loadSeconds
                        timings[Stage.SEGMENT.name] = if (k == 0) segSeconds else 0.0
                        for ((s, t) in out.timings) timings[s.name] = t
                        val seconds = (System.nanoTime() - runStart) / 1e9
                        Engines.record(app, g, out.backend, timings, seconds, out.mesh.triangleCount, out.quality)
                        // Saved at once, so a later failure or a cancel keeps it.
                        val p0 = proj
                        if (p0 == null) {
                            val p = saveProject(out.mesh, prepared.framed, out.backend.short, out.quality, seconds, timings, source = image, kind = g.name)
                            proj = p
                            list = listOf(Variant(Variants.MAIN_FILE, g.name, r.seed, seconds, out.mesh.triangleCount, out.mesh.vertexCount,
                                out.quality, out.backend.short, timings))
                            firstNew = 0
                        } else {
                            if (!p0.dir(app).exists()) throw IllegalStateException(tr("הפרויקט נמחק"))
                            val v = Variant(Variants.newFile(list), g.name, r.seed, seconds, out.mesh.triangleCount, out.mesh.vertexCount,
                                out.quality, out.backend.short, timings)
                            MeshTools.save(out.mesh, File(p0.dir(app), v.file))
                            drawRender(p0, out.mesh, v.renderFile)
                            list = list + v
                            val n = p0.withVariants(list)
                            writeMeta(n)
                            proj = n
                            if (firstNew < 0) firstNew = list.size - 1
                            withContext(Dispatchers.Main) {
                                val i = projects.indexOfFirst { it.id == n.id }
                                if (i >= 0) projects[i] = n
                                if (project?.id == n.id) project = n
                            }
                        }
                        done += Variants.labels(list).last()
                        CrashLog.log("Batch ${k + 1}/${plan.size} done: ${g.id} seed=${r.seed} in %.1fs, ${out.mesh.triangleCount} triangles · ${CrashLog.mem()}".format(seconds))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        cancelled = true
                        break
                    } catch (e: Throwable) {
                        // Includes OutOfMemoryError: this run is lost, the others (done and still to come) are not.
                        CrashLog.error("batch ${g.id}", e)
                        failures += "${g.label}: ${(e.message ?: e.javaClass.simpleName).take(160)}"
                        runCatching {
                            Engines.record(app, g, job?.backend, mapOf(Stage.LOAD.name to loadSeconds), (System.nanoTime() - runStart) / 1e9, 0, "",
                                error = e.message ?: e.javaClass.simpleName)
                        }
                        if (e is OutOfMemoryError) { engine?.close(); engine = null; closeOtherEngine(); System.gc() }
                    } finally {
                        prefs().edit().remove("active_backend").commit()
                    }
                }
                val p = proj
                CrashLog.log("Batch end in %.1fs: ${done.size} of ${plan.size} made, ${failures.size} failed, cancelled=${cancelled}".format((System.nanoTime() - batchStart) / 1e9))
                if (p == null || firstNew < 0) {
                    if (cancelled) {
                        job = null
                        withContext(Dispatchers.Main) { if (screen == Screen.Processing) back() }
                    } else job = job?.copy(error = failures.joinToString("\n").ifEmpty { tr("היצירה נכשלה") }.take(600))
                } else {
                    val shown = if (target == null) 0 else firstNew
                    val m = MeshTools.load(File(p.dir(app), list[shown].file))
                    withContext(Dispatchers.Main) {
                        originalMesh = m; mesh = m; project = p; variantIndex = shown
                        if (target == null) { input = null; preview = null } // the next "create" starts from a fresh image
                        if (failures.isNotEmpty()) notice = tr("{0} מתוך {1} לא נוצרו: {2}", failures.size, plan.size, failures.joinToString("; "))
                        job = job?.copy(done = true, stageProgress = 1f, status = tr("המודלים מוכנים!"),
                            batch = Batch(plan.size - 1, plan.size, Variants.progressLine(plan, plan.size - 1), done.toList()))
                        if (screen == Screen.Processing) showResult()
                    }
                }
            } catch (e: Throwable) {
                CrashLog.error("batch", e)
                job = job?.copy(error = (e.message ?: e.javaClass.simpleName).take(300))
            } finally {
                prefs().edit().remove("active_backend").commit()
                ProcessingService.finished(app)
            }
        }
        return null
    }
}
