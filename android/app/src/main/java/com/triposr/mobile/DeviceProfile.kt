package com.triposr.mobile

/*
 * The device profile: which chip, NPU, memory and storage this phone has, and from that, for every
 * model, whether it can run here and with which exact settings. Pure Kotlin (no Android classes),
 * so it is tested on the JVM with simulated phones (test/.../DeviceProfileTest.kt). The Android side
 * that fills [DeviceInfo] from the real phone is DeviceReader.kt.
 *
 * Rule: never lower quality on a phone that can run the full setting. A value is lowered only where
 * the memory math below says the full one would run out of memory, and every lowering is logged and
 * shown (see [StartCheck.notes]).
 */

/**
 * A Snapdragon chip that Qualcomm's QNN runtime can target. Values from Qualcomm's QAIRT 2.44
 * "Supported Snapdragon devices" table (SoC model id, Hexagon architecture).
 */
data class Soc(
    /** As Build.SOC_MODEL reports it, e.g. "SM8750". */
    val model: String,
    val name: String,
    /** QNN's soc_model id (compile_npu.py --soc_model). */
    val qnnSocId: Int,
    /** Hexagon HTP architecture (compile_npu.py --htp_arch), e.g. 79 for V79. */
    val hexagon: Int,
    /** Qualcomm platform codenames as Build.BOARD / Build.HARDWARE report them, for phones without SOC_MODEL. */
    val codenames: Set<String> = emptySet(),
    /** A well-known phone with this chip, for messages. */
    val example: String? = null,
) {
    /** Chip id in the NPU pack file names ("<graph>_<chip>_ctx.onnx"). */
    val chip: String get() = model.lowercase()
}

object SocTable {
    /** The oldest Hexagon whose QNN libraries ship in the APK (build.gradle.kts excludes V66/V68/V69). */
    const val MIN_HEXAGON = 73

    /**
     * Phone chips from the QAIRT 2.44 table. Codenames only where they are unambiguous
     * (canoe, sun, pineapple, kalama); 8s Gen 4 (SM8735) and 7 Gen 3 (SM7550) are not in Qualcomm's
     * table, so they are left out until verified.
     */
    val ALL = listOf(
        Soc("SM8850", "Snapdragon 8 Elite Gen 5", 87, 81, setOf("canoe"), "Galaxy S26"),
        Soc("SM8750", "Snapdragon 8 Elite", 69, 79, setOf("sun"), "Galaxy S25"),
        Soc("SM8650", "Snapdragon 8 Gen 3", 57, 75, setOf("pineapple"), "Galaxy S24"),
        Soc("SM8635", "Snapdragon 8s Gen 3", 68, 73),
        Soc("SM8550", "Snapdragon 8 Gen 2", 43, 73, setOf("kalama"), "Galaxy S23"),
        Soc("SM7675", "Snapdragon 7+ Gen 3", 70, 73),
        Soc("SM6450", "Snapdragon 6 Gen 1", 50, 73),
        Soc("SM8475", "Snapdragon 8+ Gen 1", 42, 69),
        Soc("SM8450", "Snapdragon 8 Gen 1", 36, 69),
        Soc("SM7475", "Snapdragon 7+ Gen 2", 54, 69),
        Soc("SM7450", "Snapdragon 7 Gen 1", 41, 69),
        Soc("SM8350", "Snapdragon 888", 30, 68),
        Soc("SM7325", "Snapdragon 778G", 35, 68),
    )

    fun byChip(chip: String): Soc? = ALL.firstOrNull { it.chip == chip.lowercase() }

    /** How the chip was found. */
    class Detected(val soc: Soc?, val snapdragon: Boolean, val source: String)

    /**
     * The chip from SOC_MODEL ("SM8750", also "SM8750-AC" or "SM8750P"), else from the platform
     * codename in BOARD / HARDWARE ("sun"); blank or "unknown" SOC_MODEL counts as missing.
     */
    fun detect(socManufacturer: String, socModel: String, hardware: String, board: String): Detected {
        val sm = Regex("^SM\\d{4}").find(socModel.trim().uppercase())?.value
        val byModel = sm?.let { m -> ALL.firstOrNull { it.model == m } }
        if (byModel != null) return Detected(byModel, true, "SOC_MODEL ${socModel}")
        val names = listOf(board, hardware).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val byName = ALL.firstOrNull { s -> names.any { it in s.codenames } }
        val qualcomm = sm != null || socManufacturer.trim().lowercase().let { it == "qti" || "qualcomm" in it } ||
            names.any { it == "qcom" || it.startsWith("qcom") }
        if (byName != null) return Detected(byName, true, "codename ${names.first { it in byName.codenames }}")
        return Detected(null, qualcomm, if (qualcomm) "Snapdragon ${socModel.ifBlank { "?" }}, not in the table" else "not Snapdragon")
    }
}

/**
 * Which chips have a compiled NPU pack, per model (engine id). THE one place to add a chip when a
 * pack for it is published: a model is offered only on chips listed here.
 */
object NpuPacks {
    val BY_MODEL: Map<String, Set<String>> = mapOf(
        "triposr" to setOf("sm8750"),
        "triposg" to setOf("sm8750"),
        "hunyuan_mini" to setOf("sm8750", "sm8850", "sm8650", "sm8550"),
        "hunyuan_turbo" to setOf("sm8750", "sm8850", "sm8650", "sm8550"),
        "sf3d" to setOf("sm8750", "sm8650", "sm8550"),
        "spar3d" to setOf("sm8750"),
    )

    fun chips(modelId: String): Set<String> = BY_MODEL[modelId].orEmpty()
    fun has(modelId: String, chip: String?): Boolean = chip != null && chip.lowercase() in chips(modelId)
}

/** What the phone reports (DeviceReader fills it; tests make it up). Sizes in MiB. */
data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val sdk: Int,
    val release: String,
    val socManufacturer: String,
    val socModel: String,
    val hardware: String,
    val board: String,
    /** ActivityManager.MemoryInfo.totalMem: a little less than the RAM on the box (12 GB reads ~10.9 GB). */
    val totalRamMb: Long,
    /** ActivityManager.MemoryInfo.availMem right now. */
    val availRamMb: Long,
    val lowRamDevice: Boolean,
    /** Runtime.maxMemory: the Java heap limit (largeHeap is on in the manifest). */
    val heapMaxMb: Long,
    /** Java heap in use right now (totalMemory - freeMemory). */
    val heapUsedMb: Long,
    val largeHeap: Boolean,
    val cores: Int,
    /** Free space in the app's external files folder (where packs and projects are). */
    val freeStorageMb: Long,
)

/** Static facts about a model that the limits are computed from. Sizes in MiB. */
class ModelSpec(
    val id: String,
    val label: String,
    val diffusion: Boolean,
    /** The biggest NPU graph that is open at one time (context binary size in the sm8750 release). */
    val largestGraphMb: Int,
    /** Steps where each part runs: stage name (Stage enum) to "NPU" / "CPU". */
    val backends: List<Pair<String, String>>,
    /** Denoising steps the pack runs (diffusion models; 0 for the others). */
    val steps: Int = 0,
    /** DiT part sizes (MB) in the sm8750 release, for the "parts kept loaded" estimate. */
    val ditMb: List<Int> = emptyList(),
    /** Also has a pack that runs on any phone's GPU or CPU, so no NPU pack is no reason to refuse it. */
    val portable: Boolean = false,
)

object ModelSpecs {
    /**
     * Hunyuan3D-2mini (hunyuan-mini-v1): DINO in 5 parts (largest hn_dino0, 568 MB), DiT in 4 parts
     * (199/194/180/183 MB), VAE kv 389 MB + query 29 MB. One DINO part is open at a time; DiT parts
     * stay open across steps while RAM allows (SgEngine.KEEP_FREE_MB).
     */
    val HUNYUAN_MINI = ModelSpec("hunyuan_mini", "Hunyuan3D-2mini", true, 568, listOf(
        "SEGMENT" to "CPU", "ENCODE" to "NPU", "DENOISE" to "NPU", "FIELD" to "NPU",
        "SURFACE" to "CPU", "COLOR" to "CPU", "TEXTURE" to "CPU"), steps = 30, ditMb = listOf(199, 194, 180, 183))
    /**
     * Hunyuan3D-2mini Turbo (hunyuan-mini-turbo512-v1): the same DINO files as Hunyuan, DiT in 4 parts
     * (200/195/181/183 MB) run 5 times with the guidance embedded (one call per step), VAE kv 389 MB + query 6 MB.
     */
    val HUNYUAN_TURBO = ModelSpec("hunyuan_turbo", "Hunyuan3D-2mini Turbo", true, 568, HUNYUAN_MINI.backends,
        steps = 5, ditMb = listOf(200, 195, 181, 183), portable = true)
    /** DiT part sizes (MB) of hunyuan-mini-v1, for the "parts kept loaded" estimate. */
    val HUNYUAN_DIT_MB = listOf(199, 194, 180, 183)
    /** default_steps of hn_config.json: the run always uses the pack's own value. */
    const val HUNYUAN_STEPS = 30

    /**
     * Stable Fast 3D (sf3d-v1): encoder chain of 10 graphs opened one at a time (largest sf3d_image,
     * 641 MB; sf3d_post 522 MB), decoder graph < 1 MB kept open for the field, colors and texture.
     */
    val SF3D = ModelSpec("sf3d", "Stable Fast 3D", false, 641, listOf(
        "LOAD" to "NPU", "SEGMENT" to "CPU", "ENCODE" to "NPU", "FIELD" to "NPU",
        "SURFACE" to "CPU", "COLOR" to "NPU", "TEXTURE" to "NPU"))

    /**
     * SPAR3D (spar3d-v1): Stable Fast 3D's chain (largest spar3d_image, 643 MB) after a point diffusion:
     * spar3d_pdiff_image 632 MB alone, then the two denoiser parts (325 + 313 MB) open together for 64 calls.
     */
    val SPAR3D = ModelSpec("spar3d", "SPAR3D", false, 643, listOf(
        "LOAD" to "NPU", "SEGMENT" to "CPU", "DENOISE" to "NPU", "ENCODE" to "NPU", "FIELD" to "NPU",
        "SURFACE" to "CPU", "COLOR" to "NPU", "TEXTURE" to "NPU"))

    val LAB = listOf(HUNYUAN_MINI, HUNYUAN_TURBO, SF3D, SPAR3D)
    fun byId(id: String) = LAB.firstOrNull { it.id == id }
}

/**
 * The memory math. Every number is derived from the code it guards; see each constant.
 * All in MiB.
 */
object Limits {
    /** SgEngine.MIN_FREE_MB: RAM that must stay free after a graph is opened, or Android may kill the app. */
    const val MIN_FREE_MB = 1300
    /** SgEngine.KEEP_FREE_MB: a DiT part stays open across steps only while this much RAM stays free. */
    const val KEEP_FREE_MB = 1600
    /** ModelStore.startDownload's margin; a finished project (mesh, texture, picture, GLB) is far smaller. */
    const val STORAGE_MB = 300
    /** Reported total RAM of a "6 GB" phone is ~5.5 GB; 4 GB phones report ~3.6 GB and keep only
     *  ~1-1.5 GB available, under the ~1.9 GB the largest graph + MIN_FREE_MB need. */
    const val MIN_TOTAL_RAM_MB = 5000L
    /** Java heap in use before a run in the static table (the real value is used at start). */
    const val BASELINE_HEAP_MB = 64L
    /** Kept free on top of an estimate. */
    const val HEAP_MARGIN_MB = 32L

    /** The heap the triangle limit below was measured at (SgEngine.MAX_TRIANGLES on the S25 Ultra). */
    const val REF_HEAP_MB = 512L
    /** "Above ~600k triangles the viewer and the print check run out of Java heap" (SgEngine). */
    const val REF_MAX_TRIANGLES = 600_000

    /** Detail levels of the triplane models (Quality.resolution). */
    val GRIDS = listOf(128, 192, 256, 320)

    /** Stable Fast 3D scene codes [3, 40, 384, 384] floats (sf3d_config.json scene_codes_shape). */
    const val SF3D_CODES_MB = 3L * 40 * 384 * 384 * 4 / (1 shl 20)

    /**
     * Stable Fast 3D's encoder on the Java heap (TripoEngine.encodeParts): the triplane constant
     * [1, 27648, 1024] floats is 108 MB, rewritten slice by slice in place since Clayra 146 (before:
     * the old triplane, its 4 output slices and the joined result at once, ~351 MB, which ran out of
     * heap after Hunyuan runs). The latent, the image tokens and the slices' native copies stay well
     * under another triplane; counted as two to keep a margin: ~216 MB.
     */
    val SF3D_ENCODE_HEAP_MB: Long = run {
        val tri = 27648L * 1024 * 4 / (1 shl 20)
        2 * tri
    }
    /**
     * What a phone's heap must hold for Stable Fast 3D / SPAR3D to be offered at all: still the old
     * estimate (~351 MB), as the in-place encoder has only run on the 512 MB heap of the S25 Ultra.
     */
    val SF3D_OFFER_HEAP_MB: Long = run {
        val tri = 27648L * 1024 * 4 / (1 shl 20)
        3 * tri + tri / 4
    }

    /**
     * Hunyuan's field and surface on the heap (SgEngine.field + SurfaceNets): the 257³ grid (65 MB),
     * the level mask and its grown copy (16 + 16), the query index (up to ~20), then SurfaceNets'
     * cell index (64) next to the grid, plus the mesh and its smoothed copy: ~200 MB.
     */
    const val HUNYUAN_FIELD_HEAP_MB = 200L
    /** Hunyuan's grid: SgEngine.COARSE (64) << LEVELS (2). Fixed by the pack, never changed. */
    const val HUNYUAN_GRID = 256

    /** A surface mesh from a res³ grid: up to ~8·res² triangles, ~64 bytes each with its smoothed copy. */
    fun meshMb(res: Int): Long = 8L * res * res * 64 / (1 shl 20)

    /** A triplane field at [res]: the res³ floats plus SurfaceNets' (res-1)³ cell index (4 bytes each), and the mesh. */
    fun triplaneFieldMb(res: Int, codesMb: Long): Long = codesMb + 8L * res * res * res / (1 shl 20) + meshMb(res)

    /** Whether [needMb] more fits in the heap with [usedMb] already in use. */
    fun fits(heapMaxMb: Long, usedMb: Long, needMb: Long) = usedMb + needMb + HEAP_MARGIN_MB <= heapMaxMb

    /** The finest triplane grid that fits; the coarsest when none does. */
    fun maxGrid(heapMaxMb: Long, usedMb: Long, codesMb: Long): Int =
        GRIDS.lastOrNull { fits(heapMaxMb, usedMb, triplaneFieldMb(it, codesMb)) } ?: GRIDS.first()

    /** The triangle cap, scaled down on a smaller heap (never above the measured 600k). */
    fun maxTriangles(heapMaxMb: Long): Int =
        if (heapMaxMb >= REF_HEAP_MB) REF_MAX_TRIANGLES
        else (REF_MAX_TRIANGLES.toLong() * heapMaxMb / REF_HEAP_MB / 10_000 * 10_000).toInt()

    /** Free RAM a model needs when it starts: its largest graph plus what must stay free after it. */
    fun startRamMb(largestGraphMb: Int) = largestGraphMb + MIN_FREE_MB

    /**
     * How many DiT parts SgEngine.denoiseSingle keeps open, as it decides on the first step: parts in
     * order stay open while free RAM after opening each stays at or above KEEP_FREE_MB (each open part
     * takes its size); from the first that doesn't fit on, parts are opened and closed per step.
     */
    fun keptParts(availRamMb: Long, parts: List<Int>): Int {
        var free = availRamMb
        var kept = 0
        for (p in parts) {
            if (free - p < KEEP_FREE_MB) break
            free -= p; kept++
        }
        return kept
    }
}

/** Why a model can't run on this phone. */
enum class Block { NO_NPU, OLD_NPU, UNKNOWN_CHIP, NO_PACK, LOW_RAM, SMALL_HEAP }

/** A model on this phone: offered or not (and why), and the exact settings it runs with. */
data class ModelPlan(
    val modelId: String,
    val offered: Boolean,
    val block: Block?,
    /** The reason in plain Hebrew (null when offered). */
    val reason: String?,
    val backends: List<Pair<String, String>>,
    /** Detail levels the user may pick (Stable Fast 3D); Hunyuan has one fixed grid. */
    val grids: List<Int>,
    val textureMax: Int,
    /** Denoising steps (Hunyuan: the pack's default, never shortened); 0 for triplane models. */
    val steps: Int,
    val maxTriangles: Int,
    val startRamMb: Int,
    val startStorageMb: Int,
    val background: String,
    val smoothing: String,
    /** DiT parts expected to stay open (Hunyuan) at the RAM free now. */
    val keptParts: Int?,
    /** Each value lowered from the full setting, and why (empty on a phone that runs everything in full). */
    val lowered: List<String>,
)

/** The pre-start decision. */
data class StartCheck(val ok: Boolean, val message: String?, val grid: Int, val notes: List<String>)

class DeviceProfile(
    val info: DeviceInfo,
    /** Which chips have which model's pack; tests pass a future map (a pack added for another chip). */
    private val packs: Map<String, Set<String>> = NpuPacks.BY_MODEL,
) {
    private val detected = SocTable.detect(info.socManufacturer, info.socModel, info.hardware, info.board)
    val soc: Soc? = detected.soc
    val snapdragon: Boolean = detected.snapdragon
    val socSource: String = detected.source
    /** Chip id for NPU packs, for any chip in [SocTable] (null elsewhere). */
    val chip: String? = soc?.chip
    /** The NPU can run with the QNN libraries in the APK. */
    val npuUsable: Boolean = soc != null && soc.hexagon >= SocTable.MIN_HEXAGON

    /** The chip to load [modelId]'s graphs for, or null when there is no pack for this chip. */
    fun packChip(modelId: String): String? = chip?.takeIf { npuUsable && it in packs[modelId].orEmpty() }

    /** RAM as sold (2, 3, 4, 6, 8, 12, 16, 24 GB), from the reported total. */
    val ramClassGb: Int = listOf(2, 3, 4, 6, 8, 12, 16, 24, 32).firstOrNull { info.totalRamMb <= it * 1024L } ?: 32

    val socLabel: String = soc?.let { "${it.name} (${it.model})" }
        ?: OTHER_CHIPS[info.socModel.trim().lowercase()]?.let { "${it} (${info.socModel.trim()})" }
        ?: if (snapdragon) "Snapdragon " + (listOf(info.socModel, info.board)
            .firstOrNull { it.isNotBlank() && !it.equals("unknown", true) } ?: info.hardware)
        else listOf(info.socManufacturer, info.socModel).filter { it.isNotBlank() && !it.equals("unknown", true) }
            .joinToString(" ").ifBlank { info.hardware.ifBlank { "?" } }

    /** Too little RAM or Java heap for [spec], with the reason; nulls when both are enough. */
    private fun memoryBlock(spec: ModelSpec, heapNeed: Long): Pair<Block?, String?> = when {
        info.lowRamDevice || info.totalRamMb < Limits.MIN_TOTAL_RAM_MB -> Block.LOW_RAM to tr("בטלפון יש {0} GB זיכרון (RAM), ו-{1} צריך טלפון עם לפחות 6 GB.", ramClassGb, spec.label)
        info.heapMaxMb < heapNeed -> Block.SMALL_HEAP to tr("הטלפון נותן לאפליקציה {0} MB זיכרון, ו-{1} צריך לפחות {2} MB.", info.heapMaxMb, spec.label, heapNeed)
        else -> null to null
    }

    /** The settings for [spec] on this phone, with [availRamMb] free now (defaults to what [info] read). */
    fun plan(spec: ModelSpec, availRamMb: Long = info.availRamMb): ModelPlan {
        val packChips = packs[spec.id].orEmpty().mapNotNull { SocTable.byChip(it) }.sortedByDescending { it.hexagon }
        val packNames = packChips.joinToString(", ") { s -> s.name + (s.example?.let { tr(" (למשל {0})", it) } ?: "") }
        val heapNeed = Limits.BASELINE_HEAP_MB + (if (spec.diffusion) Limits.HUNYUAN_FIELD_HEAP_MB else Limits.SF3D_OFFER_HEAP_MB) + Limits.HEAP_MARGIN_MB
        val (block, reason) = when {
            // A portable model goes straight to the memory checks when this chip has no NPU pack.
            spec.portable && packChip(spec.id) == null -> memoryBlock(spec, heapNeed)
            !snapdragon -> Block.NO_NPU to tr("{0} רץ רק על המעבד העצבי (NPU) של Snapdragon. בטלפון הזה יש {1}, ולכן אי אפשר להריץ אותו כאן.", spec.label, socLabel)
            soc == null -> Block.UNKNOWN_CHIP to tr("השבב של הטלפון ({0}) עוד לא מוכר לאפליקציה, ולכן אין לו גרסה של {1} למעבד העצבי. כרגע יש גרסה ל-{2}.", socLabel, spec.label, packNames)
            !npuUsable -> Block.OLD_NPU to tr("המעבד העצבי ב-{0} ישן מדי (Hexagon V{1}). {2} צריך Hexagon V{3} ומעלה.", soc.name, soc.hexagon, spec.label, SocTable.MIN_HEXAGON)
            packChip(spec.id) == null -> Block.NO_PACK to tr("עוד אין גרסה של {0} למעבד העצבי של {1}. כרגע יש גרסה ל-{2}.", spec.label, soc.name, packNames)
            else -> memoryBlock(spec, heapNeed)
        }
        // Without an NPU pack the portable model's steps run on the GPU or the CPU (TurboProcessor).
        val backends = if (spec.portable && packChip(spec.id) == null) spec.backends.map { (s, b) -> s to (if (b == "NPU") "GPU/CPU" else b) } else spec.backends
        val lowered = ArrayList<String>()
        val maxTri = Limits.maxTriangles(info.heapMaxMb)
        if (maxTri < Limits.REF_MAX_TRIANGLES) lowered += "max triangles ${maxTri} (heap ${info.heapMaxMb} MB < ${Limits.REF_HEAP_MB})"
        val grids: List<Int>
        val texture: Int
        if (spec.diffusion) {
            grids = listOf(Limits.HUNYUAN_GRID)
            // MeshColor.bake tries 2048 then 3072: a 3072² texture is 36 MB of pixels; on a smaller heap stop at 2048.
            texture = if (info.heapMaxMb >= Limits.REF_HEAP_MB) 3072 else 2048
            if (texture < 3072) lowered += "texture up to 2048 (heap ${info.heapMaxMb} MB)"
        } else {
            val g = Limits.maxGrid(info.heapMaxMb, Limits.BASELINE_HEAP_MB, Limits.SF3D_CODES_MB)
            grids = Limits.GRIDS.filter { it <= g }
            if (g < Limits.GRIDS.last()) lowered += "detail up to ${g}³ (heap ${info.heapMaxMb} MB)"
            // TriplaneModel: one decoder pass per texel, 2048² on the NPU (1024² only on the CPU, never used here).
            texture = 2048
        }
        return ModelPlan(spec.id, block == null, block, reason, backends, grids, texture,
            spec.steps, maxTri,
            Limits.startRamMb(spec.largestGraphMb), Limits.STORAGE_MB,
            background = "u2netp (CPU), ISNet (CPU) when installed and on",
            smoothing = "Taubin x Settings.smoothStrength (default 3), same on every phone",
            keptParts = if (spec.diffusion) Limits.keptParts(availRamMb, spec.ditMb) else null,
            lowered = if (block == null) lowered else emptyList())
    }

    /**
     * Right before a run: refuses when free RAM, heap or storage is short (instead of being killed
     * mid-run), and lowers the triplane detail when only a coarser grid fits the heap in use now.
     * [largestGraphMb]: the biggest installed graph (from the files on disk).
     */
    fun startCheck(spec: ModelSpec, requestedGrid: Int, availRamMb: Long, heapUsedMb: Long, freeStorageMb: Long,
                   largestGraphMb: Int = spec.largestGraphMb): StartCheck {
        val p = plan(spec, availRamMb)
        if (!p.offered) return StartCheck(false, p.reason, requestedGrid, emptyList())
        val needRam = Limits.startRamMb(largestGraphMb)
        if (availRamMb < needRam) return StartCheck(false,
            tr("אין כרגע מספיק זיכרון פנוי בטלפון ל-{0} (פנוי {1} MB, צריך {2} MB). סגור אפליקציות אחרות ונסה שוב.", spec.label, availRamMb, needRam),
            requestedGrid, emptyList())
        if (freeStorageMb < Limits.STORAGE_MB) return StartCheck(false,
            tr("אין מספיק מקום בטלפון לשמור את המודל (פנוי {0} MB, צריך {1} MB). פנה מקום ונסה שוב.", freeStorageMb, Limits.STORAGE_MB),
            requestedGrid, emptyList())
        // Refused only when the estimate exceeds the whole heap (a sure OutOfMemoryError); no margin here,
        // so a run that fits today is never turned away.
        val heapStep = if (spec.diffusion) Limits.HUNYUAN_FIELD_HEAP_MB else Limits.SF3D_ENCODE_HEAP_MB
        if (heapUsedMb + heapStep > info.heapMaxMb) return StartCheck(false,
            tr("אין כרגע מספיק זיכרון פנוי באפליקציה ל-{0} (בשימוש {1} MB מתוך {2} MB). סגור את האפליקציה, פתח אותה שוב ונסה שוב.", spec.label, heapUsedMb, info.heapMaxMb),
            requestedGrid, emptyList())
        if (spec.diffusion) return StartCheck(true, null, Limits.HUNYUAN_GRID,
            listOf("RAM ${availRamMb} MB free (need ${needRam}), expect ${p.keptParts}/${spec.ditMb.size} DiT parts kept open"))
        val fit = Limits.maxGrid(info.heapMaxMb, heapUsedMb, Limits.SF3D_CODES_MB)
        if (requestedGrid <= fit) return StartCheck(true, null, requestedGrid, listOf("grid ${requestedGrid}³ fits (heap ${heapUsedMb}/${info.heapMaxMb} MB)"))
        return StartCheck(true, tr("רמת הפירוט הורדה ל-{0}³ (במקום {1}³) כדי שלא ייגמר הזיכרון באפליקציה.", fit, requestedGrid), fit,
            listOf("grid lowered ${requestedGrid}³ -> ${fit}³: heap ${heapUsedMb}/${info.heapMaxMb} MB in use"))
    }

    /** For CrashLog / DiagnosticsScreen. */
    fun describe(): String = buildString {
        appendLine("Device: ${info.manufacturer} ${info.model}, Android ${info.release} (SDK ${info.sdk})")
        appendLine("SoC: ${socLabel} [${socSource}]" + (soc?.let { ", Hexagon V${it.hexagon}, QNN soc_model ${it.qnnSocId}" } ?: "") +
            ", NPU ${if (npuUsable) "usable" else if (snapdragon) "not usable" else "none"}, pack chip ${chip ?: "-"}")
        appendLine("RAM: ${info.totalRamMb} MB total (${ramClassGb} GB class), ${info.availRamMb} MB free, lowRam=${info.lowRamDevice}; " +
            "heap ${info.heapUsedMb}/${info.heapMaxMb} MB (largeHeap=${info.largeHeap}); ${info.cores} cores; storage ${info.freeStorageMb} MB free")
        for (s in ModelSpecs.LAB) {
            val p = plan(s)
            if (!p.offered) { appendLine("${s.id}: NOT OFFERED (${p.block}) ${p.reason}"); continue }
            appendLine("${s.id}: offered; " + p.backends.joinToString(" ") { "${it.first}=${it.second}" })
            appendLine("  grid ${p.grids.joinToString("/")}, texture ≤${p.textureMax}" +
                (if (p.steps > 0) ", steps ${p.steps}, DiT parts kept ~${p.keptParts}/${s.ditMb.size} (keep while ≥${Limits.KEEP_FREE_MB} MB free)" else "") +
                ", max triangles ${p.maxTriangles}, start needs ${p.startRamMb} MB RAM + ${p.startStorageMb} MB storage")
            appendLine("  background: ${p.background}; smoothing: ${p.smoothing}; lowered: ${p.lowered.ifEmpty { listOf("nothing") }.joinToString()}")
        }
    }

    companion object {
        /** Friendly names of other makers' chips that phones report only by part number. */
        private val OTHER_CHIPS = mapOf("s5e9945" to "Exynos 2400", "s5e8835" to "Exynos 1380", "mt6989" to "Dimensity 9300")

        /** UI text hook: the app sets it to its translator (I18n's tr); tests keep the Hebrew. */
        @Volatile var translate: (String, Array<out Any?>) -> String = { he, args ->
            var s = he
            args.forEachIndexed { i, a -> s = s.replace("{$i}", a.toString()) }
            s
        }

        private fun tr(he: String, vararg args: Any?): String = translate(he, args)
    }
}
