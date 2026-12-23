package com.triposr.mobile

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Public repository with only what the app downloads (models, updates, config); the code is private. */
private const val REPO = "israel0548502744-blip/makeo3d-public"
/** Clayra's own public repo: also holds model packs that are not in [REPO] yet (Stable Fast 3D). */
private const val CLAYRA_REPO = "israel0548502744-blip/clayra"

/** The name the user sees: the store app is Sculpzy, the separate github (LAB) app is Clayra. */
val APP_NAME: String get() = if (BuildConfig.LAB) "Clayra" else "Sculpzy"

private suspend fun githubJson(path: String, repo: String = REPO): JSONObject = withContext(Dispatchers.IO) {
    val conn = URL("https://api.github.com/repos/${repo}/${path}").openConnection() as HttpURLConnection
    conn.setRequestProperty("Accept", "application/vnd.github+json")
    conn.connectTimeout = 15000
    conn.readTimeout = 15000
    try {
        if (conn.responseCode != 200) throw IllegalStateException("GitHub API ${conn.responseCode} for ${path}")
        JSONObject(conn.inputStream.bufferedReader().readText())
    } finally {
        conn.disconnect()
    }
}

data class ReleaseAsset(val name: String, val size: Long, val url: String)

private fun JSONObject.assets(): List<ReleaseAsset> {
    val arr = getJSONArray("assets")
    return (0 until arr.length()).map { i ->
        val a = arr.getJSONObject(i)
        ReleaseAsset(a.getString("name"), a.getLong("size"), a.getString("browser_download_url"))
    }
}

/** User preferences that persist between runs. */
object Settings {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Processor chosen by the user; null means automatic (best backend that passed the device test). */
    fun backendChoice(ctx: Context): Backend? = prefs(ctx).getString("backend_choice", null)
        ?.let { runCatching { Backend.valueOf(it) }.getOrNull() }
    fun setBackendChoice(ctx: Context, b: Backend?) = prefs(ctx).edit().putString("backend_choice", b?.name).apply()
    fun quality(ctx: Context) = Quality.entries[prefs(ctx).getInt("quality", Quality.MEDIUM.ordinal)]
    fun setQuality(ctx: Context, q: Quality) = prefs(ctx).edit().putInt("quality", q.ordinal).apply()
    /** How many projects are kept before the oldest are cleared; 0 = keep everything. */
    fun keepProjects(ctx: Context) = prefs(ctx).getInt("keep_projects", 20)
    fun setKeepProjects(ctx: Context, n: Int) = prefs(ctx).edit().putInt("keep_projects", n).apply()
    fun removeBackground(ctx: Context) = prefs(ctx).getBoolean("remove_bg", true)
    fun setRemoveBackground(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("remove_bg", v).apply()
    fun smooth(ctx: Context) = prefs(ctx).getBoolean("smooth", true)
    fun setSmooth(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("smooth", v).apply()

    /**
     * Advanced: smoothing passes (Taubin, keeps volume). 3 is the default; 6-10 removes the
     * contour "rings" that would print as ridges, at the cost of fine detail.
     */
    fun smoothStrength(ctx: Context) = prefs(ctx).getInt("smooth_strength", DEFAULT_SMOOTH)
    fun setSmoothStrength(ctx: Context, v: Int) = prefs(ctx).edit().putInt("smooth_strength", v).apply()

    /**
     * Advanced: density at which the surface is placed (TripoSR default 25). Lower makes the
     * object fuller and thin parts thicker (and drops fewer loose bits); higher makes it slimmer.
     */
    fun densityThreshold(ctx: Context) = prefs(ctx).getFloat("density_threshold", TripoEngine.DENSITY_THRESHOLD)
    fun setDensityThreshold(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("density_threshold", v).apply()

    fun resetAdvanced(ctx: Context) = prefs(ctx).edit().remove("smooth_strength").remove("density_threshold").remove("sg_steps").remove("sg_guidance_interval")
        .remove("turbo_steps").remove("turbo_guidance").remove("random_seed").apply()

    /**
     * Which model generates the shape: the one chosen, else the stronger one (TripoSG) when it is
     * installed, else TripoSR.
     */
    fun generator(ctx: Context): Generator = prefs(ctx).getString("generator", null)
        ?.let { runCatching { Generator.valueOf(it) }.getOrNull() }?.takeIf { it.ready(ctx) }
        ?: if (BuildConfig.LAB) Generator.available(ctx).firstOrNull() ?: Generator.HUNYUAN_MINI
        else Generator.TRIPOSG.takeIf { it.ready(ctx) } ?: Generator.TRIPOSR
    fun setGenerator(ctx: Context, g: Generator) = prefs(ctx).edit().putString("generator", g.name).apply()

    /** Advanced, TripoSG only: denoising steps. 10 is the normal mode (about 1.5 min on the int8
     *  pack, good shapes on the device); 25 is the high-quality mode, close to the original 50. */
    fun sgSteps(ctx: Context) = prefs(ctx).getInt("sg_steps", DEFAULT_SG_STEPS)
    fun setSgSteps(ctx: Context, v: Int) = prefs(ctx).edit().putInt("sg_steps", v).apply()
    const val DEFAULT_SG_STEPS = 10

    /** Advanced, Hunyuan Turbo only: denoising steps. 5 is what the model was distilled for; more
     *  steps follow the same consistency schedule (convert/hn_turbo_compare.py, Dec 20: a little
     *  cleaner up to ~12, about half a second per extra step on the S25 Ultra). */
    fun turboSteps(ctx: Context) = prefs(ctx).getInt("turbo_steps", DEFAULT_TURBO_STEPS).coerceIn(TURBO_STEPS)
    fun setTurboSteps(ctx: Context, v: Int) = prefs(ctx).edit().putInt("turbo_steps", v.coerceIn(TURBO_STEPS)).apply()
    const val DEFAULT_TURBO_STEPS = 5
    /** 3 is the "quick draft" (Tencent's FlashVDM: simple objects still come out well); the consistency
     *  schedule (SgEngine.consistencySigmas) takes any count. */
    const val DRAFT_TURBO_STEPS = 3
    val TURBO_STEPS = DRAFT_TURBO_STEPS..20

    /** Advanced, Hunyuan Turbo only: guidance strength (the model takes it as an input). Higher:
     *  sharper, more pronounced details; lower: softer surface. 5 is Tencent's default. */
    fun turboGuidance(ctx: Context) = prefs(ctx).getFloat("turbo_guidance", DEFAULT_TURBO_GUIDANCE).coerceIn(3f, 8f)
    fun setTurboGuidance(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("turbo_guidance", v.coerceIn(3f, 8f)).apply()
    const val DEFAULT_TURBO_GUIDANCE = 5f

    /** Advanced, Hunyuan models: a new random start for every run (another shape from the same
     *  picture) instead of the fixed seed 0 (the same picture always gives the same shape). */
    fun randomSeed(ctx: Context) = prefs(ctx).getBoolean("random_seed", false)
    fun setRandomSeed(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("random_seed", v).apply()

    /**
     * Advanced, TripoSG only: guidance (the extra "without the image" pass) only on the middle
     * steps. Faster; off until the quality checks (sg_eval.py) and the user's own comparison agree.
     */
    fun sgGuidanceInterval(ctx: Context) = prefs(ctx).getBoolean("sg_guidance_interval", false)
    fun setSgGuidanceInterval(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("sg_guidance_interval", v).apply()

    const val DEFAULT_SMOOTH = 3

    /** Bake a texture (sharp colors) instead of only per-vertex colors. On by default. */
    /** Version of the terms the user accepted (0 = never). Bump TERMS_VERSION when they change. */
    /** Clayra (LAB) added the third-party models section, so its users accept the terms again. */
    val TERMS_VERSION = if (BuildConfig.LAB) 6 else 4
    fun termsAccepted(ctx: Context) = prefs(ctx).getInt("terms_version", 0) >= TERMS_VERSION
    fun acceptTerms(ctx: Context) = prefs(ctx).edit().putInt("terms_version", TERMS_VERSION).apply()

    /** Big model downloads wait for Wi-Fi unless the user lets them use mobile data. */
    fun wifiOnly(ctx: Context) = prefs(ctx).getBoolean("wifi_only", true)
    fun setWifiOnly(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("wifi_only", v).apply()
    /**
     * Diagnostics: with Stable Fast 3D, also sample the whole grid after the fast field and log
     * whether the surface is the same (doubles the field step's time).
     */
    fun checkField(ctx: Context) = prefs(ctx).getBoolean("check_field", false)
    fun setCheckField(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("check_field", v).apply()

    fun bakeTexture(ctx: Context) = prefs(ctx).getBoolean("bake_texture", true)
    fun setBakeTexture(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("bake_texture", v).apply()

    fun describe(ctx: Context) =
        "backend=${backendChoice(ctx) ?: "AUTO"}, quality=${quality(ctx)}, removeBg=${removeBackground(ctx)}, " +
            "smooth=${smooth(ctx)}x${smoothStrength(ctx)}, density=${densityThreshold(ctx)}, texture=${bakeTexture(ctx)}, " +
            "generator=${generator(ctx)}, sgSteps=${sgSteps(ctx)}, sgGuidanceInterval=${sgGuidanceInterval(ctx)}, " +
            "turboProcessor=${TurboProcessor.describe(ctx)}, turboSteps=${turboSteps(ctx)}, turboGuidance=${turboGuidance(ctx)}, randomSeed=${randomSeed(ctx)}"
}

enum class Quality(val label: String, val resolution: Int, val hint: String) {
    LOW(tr("נמוכה"), 128, tr("מהיר, כמה שניות")),
    MEDIUM(tr("בינונית"), 192, tr("מאוזן")),
    HIGH(tr("גבוהה"), 256, tr("מפורט, איטי יותר")),
    /** Twice the samples of HIGH. Surfaces get a little smoother; detail is capped by the model itself. */
    MAX(tr("מקסימלית"), 320, tr("משטח חלק יותר, פי 2 זמן. מומלץ עם NPU/GPU")),
}

/** How a model turns the picture into a shape; the models of one family share one pipeline. */
enum class Family {
    /** Image encoder to a triplane, then a field sampled at points ([TripoEngine]). Any processor. */
    TRIPLANE,
    /** Image features, a DiT denoising shape tokens, then a VAE occupancy field ([SgEngine]). NPU only. */
    DIFFUSION,
}

/**
 * The image-to-3D models (the engine registry, see Engines.kt); each needs its pack downloaded.
 * [id] is the stable engine id (intent extra "model", reports); projects store [name] as their kind.
 */
enum class Generator(
    val id: String,
    val label: String,
    /** In Hebrew; [hint] translates it when shown, so a language change shows at once. */
    private val hintHe: String,
    val family: Family,
    /** The weights' license, shown next to the model. */
    val license: String,
    /** Added for comparison and not yet checked on the phone: marked so, and only in test builds. */
    val experimental: Boolean,
    val stages: List<Stage>,
) {
    TRIPOSR("triposr", "TripoSR", "מהיר, עם צבעים וטקסטורה", Family.TRIPLANE, "MIT · Tripo AI, Stability AI", false,
        listOf(Stage.LOAD, Stage.SEGMENT, Stage.ENCODE, Stage.FIELD, Stage.SURFACE, Stage.COLOR, Stage.TEXTURE)),
    TRIPOSG("triposg", "TripoSG", "צורה מדויקת יותר, צבעים מהתמונה. NPU בלבד", Family.DIFFUSION, "MIT · VAST-AI-Research", false,
        listOf(Stage.SEGMENT, Stage.ENCODE, Stage.DENOISE, Stage.FIELD, Stage.SURFACE, Stage.COLOR, Stage.TEXTURE)),
    HUNYUAN_MINI("hunyuan_mini", "Hunyuan3D-2mini", "ניסיוני: צורה מדויקת ממודל קטן של Tencent, צבעים מהתמונה. NPU בלבד",
        Family.DIFFUSION, "Tencent Hunyuan 3D 2.0 Community License · not affiliated with or endorsed by Tencent", true,
        listOf(Stage.SEGMENT, Stage.ENCODE, Stage.DENOISE, Stage.FIELD, Stage.SURFACE, Stage.COLOR, Stage.TEXTURE)),
    /** The step-distilled Hunyuan3D-2mini (5 denoiser calls instead of 58); the image part is the same files as Hunyuan's. */
    HUNYUAN_TURBO("hunyuan_turbo", "Hunyuan3D-2mini Turbo", "ניסיוני: Hunyuan בגרסה המהירה של Tencent, 5 צעדים במקום 30. רץ על ה-NPU, על ה-GPU או על המעבד הרגיל",
        Family.DIFFUSION, "Tencent Hunyuan 3D 2.0 Community License · not affiliated with or endorsed by Tencent", true,
        listOf(Stage.SEGMENT, Stage.ENCODE, Stage.DENOISE, Stage.FIELD, Stage.SURFACE, Stage.COLOR, Stage.TEXTURE)),
    SF3D("sf3d", "Stable Fast 3D", "ניסיוני: מהיר, עם צבעים, של Stability AI", Family.TRIPLANE,
        "Stability AI Community License · Powered by Stability AI", true,
        listOf(Stage.LOAD, Stage.SEGMENT, Stage.ENCODE, Stage.FIELD, Stage.SURFACE, Stage.COLOR, Stage.TEXTURE)),
    /** Stable Fast 3D's successor: a point cloud of the whole object (back included) first, then SF3D's chain. */
    SPAR3D("spar3d", "SPAR3D", "ניסיוני: היורש של Stable Fast 3D, משלים טוב יותר את הצד האחורי. של Stability AI", Family.TRIPLANE,
        "Stability AI Community License · Powered by Stability AI", true,
        listOf(Stage.LOAD, Stage.SEGMENT, Stage.DENOISE, Stage.ENCODE, Stage.FIELD, Stage.SURFACE, Stage.COLOR, Stage.TEXTURE));

    val hint: String get() = tr(hintHe)

    val pack: Pack get() = when (this) {
        TRIPOSR -> ModelStore.MAIN
        TRIPOSG -> ModelStore.TRIPOSG
        HUNYUAN_MINI -> ModelStore.HUNYUAN_MINI
        HUNYUAN_TURBO -> if (TurboProcessor.current == Backend.NPU) ModelStore.HUNYUAN_TURBO else ModelStore.HUNYUAN_TURBO_ANY
        SF3D -> ModelStore.SF3D
        SPAR3D -> ModelStore.SPAR3D
    }

    /** Runs only on the NPU, with graphs compiled for this chip (Turbo also has a pack for any GPU or CPU). */
    val npuOnly: Boolean get() = family == Family.DIFFUSION && this != HUNYUAN_TURBO

    /** The name with the "experimental" mark where it applies. */
    val displayName: String get() = if (experimental) tr("{0} · ניסיוני", label) else label

    /**
     * Part of this build. The lab app (BuildConfig.LAB) is a separate app that competes with Tripo,
     * so it carries only the other makers' models, never TripoSR or TripoSG.
     */
    val inThisApp: Boolean get() = !BuildConfig.LAB || this == HUNYUAN_MINI || this == HUNYUAN_TURBO || this == SF3D || this == SPAR3D

    /** Installed and usable in this build. */
    fun ready(ctx: Context) = inThisApp && (!experimental || !BuildConfig.STORE) && ModelStore.isReady(ctx, pack)

    /** The lab app's settings for this model on this phone (DeviceProfile), or null for the others. */
    fun plan(ctx: Context): ModelPlan? = if (!BuildConfig.LAB) null else DeviceReader.spec(this)?.let { DeviceReader.profile(ctx).plan(it) }

    /** Why this phone can't run it (shown on its tile in the lab app), or null when it can. */
    fun unavailableReason(ctx: Context): String? = plan(ctx)?.reason ?: when {
        npuOnly && NpuPack.packChip(id) == null -> tr("צריך טלפון עם המעבד העצבי (NPU) של Snapdragon 8 Elite, כמו Galaxy S25")
        family == Family.DIFFUSION && !Region.triposgAllowed(ctx) && !ModelStore.isReady(ctx, pack) -> tr("הרישיון של המודל לא מאפשר שימוש באזור הזה")
        else -> null
    }

    /** Worth showing on this phone (to download or use): the right chip, and a region its license allows. */
    fun offered(ctx: Context): Boolean = when {
        !inThisApp -> false
        experimental && BuildConfig.STORE -> false
        // The lab app: only where this chip has the model's pack and the phone has the memory (DeviceProfile).
        plan(ctx)?.offered == false -> false
        npuOnly && NpuPack.packChip(id) == null -> false
        // Tencent's license (which TripoSG's code partly follows) excludes these regions.
        family == Family.DIFFUSION && !Region.triposgAllowed(ctx) -> ModelStore.isReady(ctx, pack)
        else -> true
    }

    companion object {
        fun available(ctx: Context) = entries.filter { it.ready(ctx) }
        /** By engine id ("triposr", "triposg", "hunyuan_mini", "hunyuan_turbo", "sf3d", "spar3d"), any case. */
        fun byId(id: String?): Generator? = id?.trim()?.let { v -> entries.firstOrNull { it.id.equals(v, ignoreCase = true) || it.name.equals(v, ignoreCase = true) } }
        /** The model a project was made with (its kind), or null for prints and sculpts. */
        fun ofKind(kind: String): Generator? = entries.firstOrNull { it.name == kind }
    }
}

/** A set of files downloaded together from the models release. */
class Pack(val key: String, val title: String, val tag: String = ModelStore.RELEASE_TAG, val reuse: Pack? = null,
           /**
            * For model packs added later, whose file list the app does not fix: picks the pack's files among
            * the release's assets when the download starts; the list is kept with the pack (ModelStore).
            */
           val match: ((String) -> Boolean)? = null,
           /** Public repos whose release [tag] may hold the pack, tried in order (the first that has it wins). */
           val repos: List<String> = listOf(REPO),
           /**
            * A folder of its own under the models folder, for a pack whose file names are the same as another
            * pack's but whose contents differ (Hunyuan Turbo's "hn_dit0…" beside Hunyuan's). Null = the models folder.
            */
           val folder: String? = null,
           /** Files kept in the models folder itself, byte for byte the same as [sharesWith]'s files of that name. */
           val shared: (String) -> Boolean = { false },
           /** Packs that hold the [shared] files too: a finished one's copy is used instead of downloading it again. */
           val sharesWith: () -> List<Pack> = { emptyList() },
           private val fixed: () -> List<String>) {
    /** The repo the pack's release was last found in (for [ModelStore.links]). */
    @Volatile var home: String = repos.first()

    /** A [match] pack's files as listed when its download started; null until read back. */
    @Volatile var listed: List<String>? = null

    fun files(): List<String> = if (match == null) fixed() else listed.orEmpty()
}

/**
 * The TripoSR ONNX models (~1.7 GB) are not inside the APK. They are published once as a
 * GitHub release and downloaded from inside the app with Android's DownloadManager, which keeps
 * going in the background, resumes after network drops and shows a notification.
 *
 * Two packs: MAIN (the ONNX models, needed by everyone) and NPU (models pre-compiled in CI for
 * this phone's Snapdragon chip, optional; see convert/compile_npu.py).
 */
object ModelStore {
    const val RELEASE_TAG = "models-v1"
    val FILES = listOf(TripoEngine.ENCODER, TripoEngine.DECODER)
    val MAIN = Pack("models", tr("TripoSR — מודל תלת־ממד")) { FILES }
    val NPU = Pack("npu", tr("TripoSR — חבילת NPU")) { NpuPack.files() }
    /** Smaller variants of the first TripoSG part, only to find what fits in the NPU's memory. */
    val SG_PROBE = Pack("sg_probe", tr("TripoSG — קבצי בדיקה"), "triposg-probe") {
        NpuPack.packChip("triposg")?.let { c -> SgEngine.PROBES.flatMap { listOf("sg_probe_${it}_${c}_ctx.onnx", "sg_probe_${it}_${c}_ctx_qnn.bin") } } ?: emptyList()
    }
    private val TRIPOSG_V3 = Pack("triposg_v3", "TripoSG", "triposg-v3") { NpuPack.packChip("triposg")?.let { SgEngine.files(it) } ?: emptyList() }
    /**
     * TripoSG compiled for this chip's NPU (experimental, ~2.7 GB): the DiT in int8 weights /
     * 16-bit activations, a third of the float size; shapes 99.4-99.7% the same (sg_eval.py int8).
     * DINOv2 and the VAE are the same files as in v3, so a finished v3 download keeps them.
     */
    val TRIPOSG = Pack("triposg_v4", tr("TripoSG — מודל צורה מדויק"), "triposg-v4-int8", reuse = TRIPOSG_V3) {
        NpuPack.packChip("triposg")?.let { SgEngine.files(it) } ?: emptyList()
    }

    /**
     * Models added for comparison (experimental). A pack is every asset of its release named
     * "<engine id>_…": files without "_ctx" (config, ONNX models) on any phone, and NPU graphs
     * ("…_<chip>_ctx.onnx" / "…_<chip>_ctx_qnn.bin") only for this phone's chip.
     */
    private fun prefixed(prefix: String, modelId: String): (String) -> Boolean = { n ->
        n.startsWith("${prefix}_") && ("_ctx" !in n || NpuPack.packChip(modelId)?.let { "_${it}_ctx" in n } == true)
    }
    /** Hunyuan's graphs are named "hn_…" (export_hunyuan_mini.py); its license files "hunyuan_…" go with them.
     *  The CPU reference outputs ("hn_ref_…") stay in the release. */
    val HUNYUAN_MINI: Pack = Pack("hunyuan_mini", tr("Hunyuan3D-2mini — ניסיוני"), "hunyuan-mini-v1",
        match = { n -> !n.startsWith("hn_ref_") && (prefixed("hn", "hunyuan_mini")(n) || n.startsWith("hunyuan_")) },
        // Clayra's own release first: it has the graphs for more chips (the SM8750 files are the same).
        repos = listOf(CLAYRA_REPO, REPO), sharesWith = { listOf(HUNYUAN_TURBO) }, shared = { it.startsWith("hn_dino") }) { emptyList() }
    /**
     * Hunyuan3D-2mini Turbo (512 latents, 5 steps): its files have Hunyuan's names ("hn_…") with other
     * contents, so they go in a folder of their own; the image encoder (hn_dino0-4) is the same files
     * as Hunyuan's (same weights, checked by sha256) and stays in the models folder for both packs.
     */
    val HUNYUAN_TURBO: Pack = Pack("hunyuan_turbo", tr("Hunyuan3D-2mini Turbo — ניסיוני"), "hunyuan-mini-turbo512-v1",
        match = { n -> !n.startsWith("hn_ref_") && (prefixed("hn", "hunyuan_turbo")(n) || n.startsWith("hunyuan_")) },
        repos = listOf(CLAYRA_REPO), folder = "hunyuan_turbo", shared = { it.startsWith("hn_dino") },
        sharesWith = { listOf(HUNYUAN_MINI) }) { emptyList() }
    /**
     * The same Turbo for phones without an NPU pack (convert/turbo_portable.py): every part as a GPU graph and
     * a CPU graph over one weight file. Its own folder, as the names are the NPU pack's.
     */
    val HUNYUAN_TURBO_ANY: Pack = Pack("hunyuan_turbo_any", tr("Hunyuan3D-2mini Turbo ל-GPU ול-CPU — ניסיוני"), "hunyuan-mini-turbo512-cpu-gpu-v1",
        match = { n -> (n.startsWith("hn_") && !n.startsWith("hn_ref_")) || n.startsWith("hunyuan_") },
        repos = listOf(CLAYRA_REPO), folder = "hunyuan_turbo_any") { emptyList() }
    /** Stable Fast 3D runs only from its NPU graphs: the float ONNX files in the release are left out. */
    val SF3D = Pack("sf3d", tr("Stable Fast 3D — ניסיוני"), "sf3d-v1",
        match = { n -> prefixed("sf3d", "sf3d")(n) && !(n.endsWith(".onnx") && "_ctx" !in n) && !n.endsWith(".onnx.data") },
        repos = listOf(REPO, CLAYRA_REPO)) { emptyList() }
    /** SPAR3D: its NPU graphs and the files the app reads; the float ONNX files and the release's checks stay behind. */
    val SPAR3D = Pack("spar3d", tr("SPAR3D — ניסיוני"), "spar3d-v1",
        match = { n -> prefixed("spar3d", "spar3d")(n) && ("_ctx" in n || n in SPAR3D_FILES) },
        repos = listOf(CLAYRA_REPO)) { emptyList() }
    private val SPAR3D_FILES = setOf("spar3d_config.json", "spar3d_triplane0.bin", "spar3d_uncond.bin", "spar3d_LICENSE.md", "spar3d_NOTICE.txt")

    sealed interface Status {
        data object Missing : Status
        /** [waitingForWifi]: paused until the phone is on Wi-Fi (see [Settings.wifiOnly]). */
        data class Downloading(val done: Long, val total: Long, val waitingForWifi: Boolean = false) : Status
        data object Ready : Status
        data class Failed(val message: String) : Status
    }

    private fun prefs(ctx: Context, pack: Pack) = ctx.getSharedPreferences(pack.key, Context.MODE_PRIVATE)
    private fun dir(ctx: Context) = ctx.getExternalFilesDir("models")!!
    fun file(ctx: Context, name: String) = File(dir(ctx), name)
    /** Where [pack] keeps [name]: its own folder, or the models folder for its [Pack.shared] files. */
    fun file(ctx: Context, pack: Pack, name: String): File =
        if (pack.folder == null || pack.shared(name)) File(dir(ctx), name) else File(File(dir(ctx), pack.folder), name)
    /** [name] relative to the models folder, as DownloadManager wants it. */
    private fun subPath(pack: Pack, name: String) = if (pack.folder == null || pack.shared(name)) name else "${pack.folder}/${name}"

    /** Reads a [Pack.match] pack's file list back from its prefs (once per process). */
    private fun known(ctx: Context, pack: Pack) {
        if (pack.match == null || pack.listed != null) return
        pack.listed = prefs(ctx, pack).getString("files", null)?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
    }

    private fun setListed(ctx: Context, pack: Pack, names: List<String>) {
        pack.listed = names
        prefs(ctx, pack).edit().putString("files", names.joinToString("\n")).apply()
    }

    /** A [Pack.match] pack's files among a release's asset names; null for packs with a fixed list. */
    private fun matching(pack: Pack, names: Collection<String>): List<String>? = pack.match?.let { m -> names.filter(m).sorted() }

    /**
     * Test builds (CI emulator): takes a pack whose files were pushed into the models folder with
     * adb as installed, recording their sizes. Returns false when a file is missing or empty.
     */
    fun adoptLocal(ctx: Context, pack: Pack): Boolean {
        known(ctx, pack)
        // Files only: a pack's own folder ("hunyuan_turbo") also begins like Hunyuan's files.
        fun filesIn(d: File) = d.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
        val here = filesIn(dir(ctx)) + pack.folder?.let { filesIn(File(dir(ctx), it)) }.orEmpty()
        val names = matching(pack, here) ?: pack.files()
        if (names.isEmpty() || names.any { file(ctx, pack, it).length() <= 0 }) {
            CrashLog.log("QA: ${pack.key} not adopted, files missing (${names.size} found)")
            return false
        }
        if (pack.match != null) setListed(ctx, pack, names)
        val edit = prefs(ctx, pack).edit()
        names.forEach { edit.putLong("size_${it}", file(ctx, pack, it).length()).remove("id_${it}") }
        edit.putBoolean("complete", true).apply()
        CrashLog.log("QA: adopted ${pack.key} from ${names.size} local files")
        return true
    }

    /**
     * Ready only after DownloadManager reported success. File size alone is not enough:
     * DownloadManager pre-allocates the full file size before the download finishes.
     */
    fun isReady(ctx: Context, pack: Pack = MAIN): Boolean {
        known(ctx, pack)
        if (pack.files().isEmpty()) return false
        val complete = prefs(ctx, pack).getBoolean("complete", false) || settled(ctx, pack)
        return complete && sizesMatch(ctx, pack)
    }

    /**
     * Marks a pack complete when every one of its downloads has finished, even if the models
     * screen was never open to see it (a download finished in the background stayed "not ready").
     */
    private fun settled(ctx: Context, pack: Pack): Boolean {
        val p = prefs(ctx, pack)
        val ids = pack.files().map { p.getLong("id_${it}", -1) }.filter { it >= 0 }
        if (ids.isEmpty()) return false
        val dm = ctx.getSystemService(DownloadManager::class.java) ?: return false
        val ok = runCatching {
            dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray())).use { c ->
                var n = 0
                while (c.moveToNext()) {
                    if (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) != DownloadManager.STATUS_SUCCESSFUL) return@use false
                    n++
                }
                n == ids.size
            }
        }.getOrDefault(false)
        if (!ok || !sizesMatch(ctx, pack)) return false
        p.edit().putBoolean("complete", true).apply()
        CrashLog.log("Download ${pack.key} complete (found finished)")
        return true
    }

    private fun sizesMatch(ctx: Context, pack: Pack) = pack.files().all { name ->
        val f = file(ctx, pack, name)
        f.exists() && f.length() > 0 && f.length() == prefs(ctx, pack).getLong("size_${name}", -1)
    }

    /** Total size of the pack in the release, or null if the release doesn't have all its files. */
    suspend fun availableSize(pack: Pack): Long? {
        val assets = runCatching { release(pack).assets().associateBy { it.name } }
            // Experimental packs may not be published yet: that is not a problem worth reporting.
            .onFailure { if (it !is kotlinx.coroutines.CancellationException && pack.match == null) Health.report(tr("הורדת מודלים"), tr("{0}: לא הצלחתי לקרוא את רשימת הקבצים: {1}", pack.title, it), Health.Level.WARNING) }
            .getOrThrow()
        val files = matching(pack, assets.keys) ?: pack.files()
        val missing = files.filter { it !in assets }
        if (files.isEmpty() || missing.isNotEmpty()) {
            CrashLog.log("${pack.key}: not available (${if (files.isEmpty()) "no chip" else "missing ${missing.joinToString()}"})")
            return null
        }
        return files.sumOf { assets.getValue(it).size }
    }

    /** A problem the user can fix, worded for them (shown as is, without "failed:"). */
    class UserError(message: String) : IllegalStateException(message)

    private fun gb(bytes: Long) = "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))

    /**
     * Starts downloading [pack]. Waits for Wi-Fi unless [mobile] (by default the user's setting).
     * Refuses up front when the phone lacks the room, instead of failing halfway.
     */
    suspend fun startDownload(ctx: Context, pack: Pack = MAIN, mobile: Boolean = !Settings.wifiOnly(ctx)) {
        CrashLog.log("Download start: ${pack.key} (${pack.tag}), mobile data ${if (mobile) "allowed" else "no"}")
        val assets = try { release(pack).assets().associateBy { it.name } }
            catch (e: java.io.IOException) { throw UserError(tr("אין חיבור לאינטרנט. התחבר ונסה שוב.")) }
        known(ctx, pack)
        val listed = matching(pack, assets.keys)
        if (listed != null && listed.isEmpty()) throw UserError(tr("החבילה עוד לא פורסמה לטלפון הזה"))
        val files = listed ?: pack.files()
        val needed = files.filter { !reusable(ctx, pack, it, assets[it]?.size) }.sumOf { assets[it]?.size ?: 0L }
        val free = android.os.StatFs(dir(ctx).path).availableBytes
        val margin = 300L shl 20  // room left for the app and the phone afterwards
        if (needed + margin > free) {
            CrashLog.log("Download ${pack.key} refused: needs ${needed shr 20} MB, ${free shr 20} MB free")
            throw UserError(tr("אין מספיק מקום בטלפון: צריך {0} ופנוי {1}. פנה מקום (למשל סרטונים או אפליקציות שלא בשימוש) ונסה שוב.", gb(needed + margin), gb(free)))
        }
        val dm = ctx.getSystemService(DownloadManager::class.java)
        cancel(ctx, pack)
        if (listed != null) setListed(ctx, pack, listed)
        val edit = prefs(ctx, pack).edit()
        var kept = 0
        for (name in files) {
            val asset = assets[name] ?: throw IllegalStateException("${name} missing from release ${pack.tag}")
            if (reusable(ctx, pack, name, asset.size)) {
                edit.putLong("size_${name}", asset.size).remove("id_${name}")
                kept++
                continue
            }
            file(ctx, pack, name).delete()
            pack.folder?.let { File(dir(ctx), it).mkdirs() }
            val req = DownloadManager.Request(Uri.parse(asset.url))
                .setTitle(pack.title)
                .setDescription(name)
                // One file of a pack per download: a notice that stays after each one piled up dozens.
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(ctx, "models", subPath(pack, name))
                .setAllowedOverMetered(mobile)
            edit.putLong("size_${name}", asset.size).putLong("id_${name}", dm.enqueue(req))
        }
        edit.putBoolean("complete", kept == files.size).apply()
        CrashLog.log("Download ${pack.key} started: ${files.sumOf { assets[it]?.size ?: 0 } shr 20} MB, ${kept} files kept from ${pack.reuse?.key}")
    }

    /** What went wrong, and what to do about it, from DownloadManager's reason code. */
    private fun failure(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> tr("נגמר המקום בטלפון באמצע ההורדה. פנה מקום ונסה שוב.")
        DownloadManager.ERROR_DEVICE_NOT_FOUND, DownloadManager.ERROR_FILE_ERROR -> tr("לא הצלחתי לשמור את הקובץ בטלפון. בדוק שיש מקום פנוי ונסה שוב.")
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_CANNOT_RESUME, DownloadManager.ERROR_TOO_MANY_REDIRECTS ->
            tr("החיבור לאינטרנט נקטע באמצע. בדוק את החיבור ונסה שוב.")
        in 400..599 -> tr("השרת לא מצא את הקובץ ({0}). עדכן את האפליקציה ונסה שוב.", reason)
        else -> tr("ההורדה נכשלה (קוד {0}). נסה שוב.", reason)
    }

    /** [name] is already on disk from a finished download of the pack this one replaces, with the same size. */
    private fun reusable(ctx: Context, pack: Pack, name: String, size: Long?): Boolean {
        // A shared file (same name, same bytes) that a finished sibling pack already has in the models folder.
        if (size != null && pack.shared(name) && pack.sharesWith().any { o ->
                known(ctx, o)
                prefs(ctx, o).getBoolean("complete", false) && prefs(ctx, o).getLong("size_${name}", -1) == size && file(ctx, o, name).length() == size
            }) return true
        if (pack.folder != null && !pack.shared(name)) return false
        val old = pack.reuse?.takeIf { prefs(ctx, it).getBoolean("complete", false) } ?: return false
        return size != null && size == prefs(ctx, old).getLong("size_${name}", -1) && file(ctx, pack, name).length() == size
    }

    fun status(ctx: Context, pack: Pack = MAIN): Status {
        if (isReady(ctx, pack)) return Status.Ready
        known(ctx, pack)
        val files = pack.files()
        val dm = ctx.getSystemService(DownloadManager::class.java)
        val ids = files.map { prefs(ctx, pack).getLong("id_${it}", -1) }.filter { it >= 0 }
        if (ids.isEmpty()) return Status.Missing
        var done = 0L
        var total = files.sumOf { prefs(ctx, pack).getLong("size_${it}", 0) }
        var running = false
        var wifi = false
        var succeeded = 0
        dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray())).use { c ->
            if (c.count == 0) return Status.Missing
            if (c.count < ids.size) return Status.Failed(tr("ההורדה הופסקה, נסה שוב"))
            while (c.moveToNext()) {
                val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                done += c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                when (st) {
                    DownloadManager.STATUS_FAILED -> {
                        val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        CrashLog.log("Download ${pack.key} failed, reason $reason")
                        return Status.Failed(failure(reason))
                    }
                    DownloadManager.STATUS_PAUSED -> {
                        running = true
                        if (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)) == DownloadManager.PAUSED_QUEUED_FOR_WIFI) wifi = true
                    }
                    DownloadManager.STATUS_SUCCESSFUL -> succeeded++
                    else -> running = true
                }
            }
        }
        if (total <= 0) total = 1
        if (running || succeeded < ids.size) return Status.Downloading(done, total, wifi)
        if (!sizesMatch(ctx, pack)) return Status.Failed(tr("הקובץ שהורד לא תקין, נסה שוב"))
        prefs(ctx, pack).edit().putBoolean("complete", true).apply()
        CrashLog.log("Download ${pack.key} complete")
        return Status.Ready
    }

    /** Direct links of the pack's files, for downloading them with another app. */
    fun links(pack: Pack) = pack.files().map { "https://github.com/${pack.home}/releases/download/${pack.tag}/${it}" }

    /** The pack's release from the first of its repos that has it. A network error is thrown at once. */
    private suspend fun release(pack: Pack): JSONObject {
        var last: Exception? = null
        for (repo in pack.repos) {
            try {
                return githubJson("releases/tags/${pack.tag}", repo).also { pack.home = repo }
            } catch (e: java.io.IOException) {
                throw e
            } catch (e: IllegalStateException) {
                last = e
            }
        }
        throw last ?: IllegalStateException("no repo for ${pack.tag}")
    }

    /**
     * Installs a pack from files the user downloaded themselves (e.g. with a download manager
     * app) into a folder they pick. Each file is copied and checked against the release size.
     * Returns the names that are missing or wrong; empty means the pack is ready.
     */
    suspend fun importFrom(ctx: Context, pack: Pack, tree: Uri, progress: (String) -> Unit): List<String> = withContext(Dispatchers.IO) {
        val expected = runCatching { release(pack).assets().associate { it.name to it.size } }.getOrNull()
        val cr = ctx.contentResolver
        val treeDoc = android.provider.DocumentsContract.getTreeDocumentId(tree)
        val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc)
        val found = HashMap<String, Pair<Uri, Long>>()
        cr.query(children, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            android.provider.DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                found[c.getString(1)] = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)) to c.getLong(2)
            }
        }
        known(ctx, pack)
        matching(pack, expected?.keys ?: found.keys)?.let { names ->
            if (names.isEmpty()) return@withContext listOf(tr("אין בתיקייה קבצים של החבילה"))
            setListed(ctx, pack, names)
        }
        val keep = pack.files().filter { it !in found && reusable(ctx, pack, it, expected?.get(it)) }.toSet()
        val bad = pack.files().filter { name ->
            if (name in keep) return@filter false
            val f = found[name] ?: return@filter true
            val want = expected?.get(name)
            want != null && f.second != want
        }
        CrashLog.log("Import ${pack.key}: ${found.size} files in folder, ${bad.size} missing or wrong: ${bad.joinToString()}")
        if (bad.isNotEmpty()) return@withContext bad
        cancel(ctx, pack)
        val edit = prefs(ctx, pack).edit().putBoolean("complete", false)
        edit.apply()
        val files = pack.files() - keep
        pack.folder?.let { File(dir(ctx), it).mkdirs() }
        keep.forEach { edit.putLong("size_${it}", expected!!.getValue(it)) }
        files.forEachIndexed { i, name ->
            progress(tr("מעתיק {0}/{1}: {2}", i + 1, files.size, name))
            val (uri, size) = found.getValue(name)
            cr.openInputStream(uri)!!.use { input -> file(ctx, pack, name).outputStream().use { input.copyTo(it, 1 shl 20) } }
            if (file(ctx, pack, name).length() != size) {
                file(ctx, pack, name).delete()
                return@withContext listOf(name)
            }
            edit.putLong("size_${name}", size)
        }
        edit.putBoolean("complete", true).apply()
        CrashLog.log("Import ${pack.key} complete")
        emptyList()
    }

    fun cancel(ctx: Context, pack: Pack = MAIN) {
        known(ctx, pack)
        val dm = ctx.getSystemService(DownloadManager::class.java)
        val ready = isReady(ctx, pack)
        val edit = prefs(ctx, pack).edit()
        for (name in pack.files()) {
            val id = prefs(ctx, pack).getLong("id_${name}", -1)
            // remove() also deletes the file, so only for unfinished downloads.
            if (id >= 0 && !ready) dm.remove(id)
            edit.remove("id_${name}")
        }
        edit.apply()
    }

    /** The installed packs that also use [pack]'s shared file [name] (they keep it on disk). */
    private fun keepers(ctx: Context, pack: Pack, name: String): List<Pack> =
        if (!pack.shared(name)) emptyList() else pack.sharesWith().filter { o -> o !== pack && isReady(ctx, o) && name in o.files() }

    /** The packs that keep some of [pack]'s files when it is deleted, for the models screen. */
    fun keptBy(ctx: Context, pack: Pack): List<Pack> { known(ctx, pack); return pack.files().flatMap { keepers(ctx, pack, it) }.distinct() }

    /** Every file of [pack], shared ones included: the model's whole size. */
    fun fullSize(ctx: Context, pack: Pack): Long { known(ctx, pack); return pack.files().sumOf { file(ctx, pack, it).length() } }

    /** What deleting [pack] frees: its files, less the shared ones another installed model still uses. */
    fun freedByDelete(ctx: Context, pack: Pack): Long {
        known(ctx, pack)
        return pack.files().filter { keepers(ctx, pack, it).isEmpty() }.sumOf { file(ctx, pack, it).length() }
    }

    fun delete(ctx: Context, pack: Pack = MAIN) {
        cancel(ctx, pack)
        // Saved encoder outputs of the deleted graphs are useless now, and kept-open graphs must not outlive their files.
        EncoderCache.clear(ctx)
        NpuPool.closeAll("model pack deleted")
        // A shared file stays while a sibling pack that is installed still uses it.
        pack.files().filter { keepers(ctx, pack, it).isEmpty() }.forEach { file(ctx, pack, it).delete() }
        if (pack === MAIN) ctx.filesDir.listFiles { f -> f.name.endsWith("_qnn_ctx.onnx") }?.forEach { it.delete() }
        prefs(ctx, pack).edit().clear().apply()
        if (pack.match != null) pack.listed = emptyList()
    }

    fun sizeOnDisk(ctx: Context, pack: Pack = MAIN): Long {
        known(ctx, pack)
        // A shared file is counted once: by the first sibling (by key) that has it installed.
        return pack.files().filterNot { n -> pack.shared(n) && pack.sharesWith().any { o -> o.key < pack.key && isReady(ctx, o) } }
            .sumOf { file(ctx, pack, it).length() }
    }

    fun describe(ctx: Context) = buildString {
        for (pack in listOf(MAIN, NPU, TRIPOSG, HUNYUAN_MINI, HUNYUAN_TURBO, HUNYUAN_TURBO_ANY, SF3D, SPAR3D) + Extras.all.map { it.pack }) {
            known(ctx, pack)
            append("${pack.key}: ${if (isReady(ctx, pack)) "ready" else "not ready"}")
            pack.files().forEach { append(", ${it}=${file(ctx, pack, it).length() shr 20}MB/${prefs(ctx, pack).getLong("size_${it}", -1) shr 20}MB") }
            append("; ")
        }
    }
}

/**
 * Optional enhancement models (convert/export_extras.py, release "extras-v1"). Nothing here is
 * required: each is downloaded only if the user turns it on in Settings.
 */
object Extras {
    private const val TAG = "extras-v1"

    class Extra(val pack: Pack, val title: String, val detail: String, val license: String, val usesToggle: Boolean)

    val UPSCALE = Extra(Pack("x_upscale", tr("שיפור תמונה (Real-ESRGAN)"), TAG) { listOf("realesrgan_x4v3.onnx") },
        tr("שיפור תמונה"), tr("מחדד ומגדיל פי 4 תמונות קטנות או מטושטשות לפני היצירה"), "BSD-3-Clause · Xintao Wang", true)
    val SEGMENT = Extra(Pack("x_isnet", tr("הסרת רקע מדויקת (ISNet)"), TAG) { listOf("isnet_general.onnx") },
        tr("הסרת רקע מדויקת"), tr("שוליים נקיים וחלקים דקים, במקום המודל הקטן המובנה"), "Apache-2.0 · Xuebin Qin (DIS)", true)
    val TAP = Extra(Pack("x_sam", tr("בחירה בנגיעה (MobileSAM)"), TAG) { listOf("mobilesam_encoder.onnx", "mobilesam_decoder.onnx") },
        tr("בחירת אובייקט בנגיעה"), tr("נוגעים באובייקט בתמונה והוא נבחר, גם כשיש כמה אובייקטים"), "Apache-2.0 · Chaoning Zhang (MobileSAM)", false)
    val DEPTH = Extra(Pack("x_depth", tr("עומק (Depth Anything V2 Small)"), TAG) { listOf("depth_anything_v2s.onnx") },
        tr("מפת עומק לתבליט"), tr("מאפשר ליצור תבליט תלת־ממדי מתמונה"), "Apache-2.0 · Depth Anything V2 Small", false)
    val all = listOf(UPSCALE, SEGMENT, TAP, DEPTH)

    fun ready(ctx: Context, e: Extra) = ModelStore.isReady(ctx, e.pack)
    /** Installed and switched on (extras without a switch are on while installed). */
    fun active(ctx: Context, e: Extra) = ready(ctx, e) &&
        (!e.usesToggle || ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("use_${e.pack.key}", true))
    fun setActive(ctx: Context, e: Extra, on: Boolean) =
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("use_${e.pack.key}", on).apply()
    fun file(ctx: Context, e: Extra, i: Int = 0) = ModelStore.file(ctx, e.pack.files()[i])
    fun describe(ctx: Context) = all.joinToString { "${it.pack.key}=${if (active(ctx, it)) "on" else if (ready(ctx, it)) "off" else "-"}" }
}

/** Models compiled ahead of time for this phone's NPU (convert/compile_npu.py, compile-npu.yml). */
object NpuPack {
    /** This phone's chip id ("sm8750") for any Snapdragon in [SocTable], or null (DeviceProfile). */
    fun chip(): String? = DeviceReader.soc.soc?.chip

    /**
     * The chip id to load [modelId]'s graphs for: only where [NpuPacks] lists a pack for this chip
     * and its Hexagon NPU is one the APK's QNN libraries support. Null = no NPU pack here.
     */
    fun packChip(modelId: String): String? = DeviceReader.soc.soc
        ?.takeIf { it.hexagon >= SocTable.MIN_HEXAGON && NpuPacks.has(modelId, it.chip) }?.chip

    fun files(): List<String> = packChip("triposr")?.let { c ->
        listOf("encoder", "decoder").flatMap { m -> listOf("triposr_${m}_${c}_ctx.onnx", "triposr_${m}_${c}_ctx_qnn.bin") }
    } ?: emptyList()

    fun encoder(ctx: Context): File? = packChip("triposr")?.let { ModelStore.file(ctx, "triposr_encoder_${it}_ctx.onnx") }
    fun decoder(ctx: Context): File? = packChip("triposr")?.let { ModelStore.file(ctx, "triposr_decoder_${it}_ctx.onnx") }
    fun isReady(ctx: Context) = ModelStore.isReady(ctx, ModelStore.NPU)
}

/**
 * Settings the app reads from the public repository on launch. min_build lets builds that are
 * no longer supported (e.g. the free test builds once the app is in the store) be switched off.
 * Store builds read their own key (min_build_store), so retiring the GitHub builds never hits them.
 */
object RemoteConfig {
    data class Retired(val message: String, val url: String)

    suspend fun retired(): Retired? = withContext(Dispatchers.IO) {
        val conn = URL("https://raw.githubusercontent.com/${REPO}/main/config.json").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val json = try {
            if (conn.responseCode != 200) throw IllegalStateException("config ${conn.responseCode}")
            JSONObject(conn.inputStream.bufferedReader().readText())
        } finally {
            conn.disconnect()
        }
        if (BuildConfig.VERSION_CODE >= json.optInt(if (BuildConfig.STORE) "min_build_store" else "min_build", 0)) null
        else Retired(json.optString("message").ifBlank { tr("הגרסה הזו כבר לא נתמכת. כדי להמשיך, יש להתקין את הגרסה העדכנית.") },
            json.optString("url"))
    }
}

/** Checks the repo's latest GitHub release for a newer APK and installs it. */
object Updater {
    data class Update(val build: Int, val sizeMb: Long, val url: String, val notes: String)

    suspend fun check(): Update? {
        if (BuildConfig.STORE) return null  // the store installs updates itself
        if (BuildConfig.LAB) return null  // the separate test app: the latest release is Sculpzy itself
        val rel = githubJson("releases/latest")
        val build = rel.getString("tag_name").removePrefix("apk-").toIntOrNull() ?: return null
        if (build <= BuildConfig.VERSION_CODE) return null
        val apk = rel.assets().firstOrNull { it.name.endsWith(".apk") } ?: return null
        return Update(build, apk.size shr 20, apk.url, rel.optString("body"))
    }

    private fun apkFile(ctx: Context, u: Update) = File(ctx.getExternalFilesDir("updates"), "TripoSR-${u.build}.apk")

    fun download(ctx: Context, u: Update): Long {
        ctx.getExternalFilesDir("updates")?.listFiles()?.forEach { it.delete() }
        val req = DownloadManager.Request(Uri.parse(u.url))
            .setTitle(tr("{0} — עדכון {1}", APP_NAME, u.build))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalFilesDir(ctx, "updates", apkFile(ctx, u).name)
        return ctx.getSystemService(DownloadManager::class.java).enqueue(req)
    }

    /** Returns 0..1 while downloading, 1 when done, -1 on failure. */
    fun progress(ctx: Context, id: Long): Float {
        val dm = ctx.getSystemService(DownloadManager::class.java)
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return -1f
            return when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                DownloadManager.STATUS_SUCCESSFUL -> 1f
                DownloadManager.STATUS_FAILED -> -1f
                else -> {
                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    if (total > 0) (done.toFloat() / total).coerceAtMost(0.99f) else 0f
                }
            }
        }
    }

    fun install(ctx: Context, u: Update) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apkFile(ctx, u))
        ctx.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * Where the phone is, from the SIM / mobile network (falls back to the language setting).
 * TripoSG is not offered in the EU/EEA, the UK and South Korea until a lawyer confirms its
 * weights may be distributed there (docs/LEGAL.md).
 */
object Region {
    private val TRIPOSG_BLOCKED = setOf(
        "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU", "IE", "IT", "LV", "LT",
        "LU", "MT", "NL", "PL", "PT", "RO", "SK", "SI", "ES", "SE", "IS", "LI", "NO", "GB", "KR",
    )

    fun country(ctx: Context): String {
        val tm = ctx.getSystemService(android.telephony.TelephonyManager::class.java)
        return listOfNotNull(tm?.simCountryIso, tm?.networkCountryIso, java.util.Locale.getDefault().country)
            .map { it.uppercase() }.firstOrNull { it.length == 2 } ?: ""
    }

    fun triposgAllowed(ctx: Context) = country(ctx) !in TRIPOSG_BLOCKED
}

/**
 * How strong this phone is, for the model advice on the models screen and in the tour.
 * TripoSG runs only on the chip it was compiled for (NpuPack.chip) and only where its weights
 * may be distributed (Region), so the advice never offers it where it cannot work.
 */
object DeviceTier {
    enum class Tier { WEAK, MEDIUM, STRONG }

    /** What to suggest: the tier, whether TripoSG can run here, and why not when it cannot. */
    class Advice(val tier: Tier, val sgPossible: Boolean, val sgBlockedByRegion: Boolean)

    fun ramGb(ctx: Context): Float {
        val mi = android.app.ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
        return mi.totalMem / (1024f * 1024f * 1024f)
    }

    fun advice(ctx: Context): Advice {
        val ram = ramGb(ctx)
        val chip = NpuPack.packChip("triposg") != null
        val region = Region.triposgAllowed(ctx)
        val sg = chip && region
        // A phone reports a little less than its RAM (a 12 GB phone shows about 10.9 GB).
        val tier = when {
            sg && ram >= 10f -> Tier.STRONG
            ram >= 7f || (ram >= 5.5f && Capabilities.isSnapdragon()) -> Tier.MEDIUM
            else -> Tier.WEAK
        }
        CrashLog.log("Device tier: $tier (RAM %.1f GB, chip ${NpuPack.packChip("triposg") ?: "other"}, TripoSG ${if (sg) "possible" else "not here"})".format(ram))
        return Advice(tier, sg, chip && !region)
    }
}
