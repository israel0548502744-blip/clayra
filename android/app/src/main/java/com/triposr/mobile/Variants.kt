package com.triposr.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * One result of a project's photo: another seed of the same model, or another model. A project made
 * from one photo can hold several; the first is the main one and is always stored as [Variants.MAIN_FILE]
 * (mesh.bin), so every other part of the app (cards, export, edits, widget) keeps working on it.
 */
data class Variant(
    /** The mesh file in the project's folder. */
    val file: String,
    /** The Generator name that made it (as Project.kind). */
    val kind: String,
    /** The diffusion seed it started from (0 = the model's fixed default). */
    val seed: Long = 0L,
    /** This variant's own generation time. */
    val seconds: Double = 0.0,
    val triangles: Int = 0,
    val vertices: Int = 0,
    val quality: String = "",
    val backend: String = "",
    val timings: Map<String, Double> = emptyMap(),
) {
    /** The picture of this variant's model ([MeshRender]); the main one keeps the card's render.png. */
    val renderFile: String get() = if (file == Variants.MAIN_FILE) "render.png" else file.removeSuffix(".bin") + ".png"
}

/** A running batch of results (JobState.batch): run [index] of [total], the line shown, the results already made. */
data class Batch(val index: Int, val total: Int, val line: String, val done: List<String> = emptyList())

/** Every result of [this] project, main first. Projects saved before variants existed have exactly one. */
val Project.allVariants: List<Variant>
    get() = variants.ifEmpty { listOf(Variant(Variants.MAIN_FILE, kind, 0L, seconds, triangles, vertices, quality, backend, timings)) }

/** How many results the project holds (1 for older projects). */
val Project.variantCount: Int get() = maxOf(1, variants.size)

/**
 * [this] project holding [list] (main first): the project's own fields follow the main variant, so the
 * card, the gallery tab and the old single-result code paths describe the main one. One result is
 * stored the old way (no "variants" in its meta), so it reads the same in older builds.
 */
fun Project.withVariants(list: List<Variant>): Project {
    val m = list.firstOrNull() ?: return copy(variants = emptyList())
    return copy(kind = m.kind, seconds = m.seconds, triangles = m.triangles, vertices = m.vertices, quality = m.quality,
        backend = m.backend, timings = m.timings, variants = if (list.size <= 1) emptyList() else list)
}

/** Several results of one photo: the plan of a run, its estimate, the labels and the saved meta. Pure logic (JVM-tested). */
object Variants {
    const val MAIN_FILE = "mesh.bin"
    /** "Several versions" offers 1, 2 or 4. */
    val COUNTS = listOf(1, 2, 4)

    /** "Compare all models": fastest first, so the first result shows early. */
    val COMPARE_ORDER = listOf(Generator.SF3D, Generator.HUNYUAN_TURBO, Generator.SPAR3D, Generator.HUNYUAN_MINI,
        Generator.TRIPOSR, Generator.TRIPOSG)

    /** Seconds per run when this phone has no finished run of the model yet (S25 Ultra, Dec 2026). */
    fun fallbackSeconds(g: Generator): Double = when (g) {
        Generator.SF3D -> 20.0
        Generator.HUNYUAN_TURBO -> if (Engines.backendOf(g) == Backend.NPU) 28.0 else RunTimes.turboElsewhere(10)
        Generator.SPAR3D -> 30.0
        Generator.HUNYUAN_MINI -> 60.0
        Generator.TRIPOSR -> 15.0
        Generator.TRIPOSG -> 90.0
    }

    /**
     * The model changes its result with the seed. Stable Fast 3D (and TripoSR) give the same mesh for the
     * same picture every time (checked: identical on 10 of 10 images), so they get no seed versions.
     */
    fun seedable(g: Generator): Boolean = g.family == Family.DIFFUSION || g == Generator.SPAR3D

    /** One generation of a batch: the model and the seed it starts from. */
    data class Run(val generator: Generator, val seed: Long)

    /**
     * [n] seeds that differ from each other and from [used]: the first is the model's usual 0 (so one
     * version is the result a normal run gives) unless [randomFirst] or 0 is taken; the rest are random.
     */
    fun seeds(n: Int, randomFirst: Boolean, used: Set<Long> = emptySet(), rnd: java.util.Random = java.util.Random()): List<Long> {
        val out = ArrayList<Long>()
        val taken = HashSet(used)
        if (n > 0 && !randomFirst && 0L !in taken) { out += 0L; taken += 0L }
        while (out.size < n) {
            val s = 1L + rnd.nextInt(999_999)
            if (taken.add(s)) out += s
        }
        return out
    }

    /** [n] versions of [g] (seeds as [seeds]); a model without seeds runs once. */
    fun versionsPlan(g: Generator, n: Int, randomFirst: Boolean, used: Set<Long> = emptySet(),
                     rnd: java.util.Random = java.util.Random()): List<Run> =
        if (!seedable(g)) listOf(Run(g, 0L)) else seeds(n.coerceAtLeast(1), randomFirst, used, rnd).map { Run(g, it) }

    /** Every model in [available], fastest first; each with the seed a normal run of it uses. */
    fun comparePlan(available: Collection<Generator>, randomFirst: Boolean, rnd: java.util.Random = java.util.Random()): List<Run> =
        COMPARE_ORDER.filter { it in available }.map { g ->
            // A normal run: Hunyuan and Turbo follow "a different result each time"; SPAR3D and TripoSG start from 0.
            val random = randomFirst && (g == Generator.HUNYUAN_MINI || g == Generator.HUNYUAN_TURBO)
            Run(g, if (random) seeds(1, true, rnd = rnd).first() else 0L)
        }

    private val ENGINE = Regex("""\bengine=(\S+)""")
    private val TOTAL = Regex("""\btotal=([0-9]+(?:\.[0-9]+)?)s\b""")

    /**
     * This phone's own time for [g]: the mean of its last 3 finished runs in [runs] (the lines
     * Engines.record keeps, as in diagnostics' "Model runs"), or null when there is none.
     */
    fun measuredSeconds(runs: List<String>, g: Generator): Double? {
        // Turbo's runs on another processor than the one it uses now say nothing about the next one.
        val elsewhere = if (g == Generator.HUNYUAN_TURBO) (Backend.entries - Engines.backendOf(g)).map { " backend=${it.short} " } else emptyList()
        val totals = runs.filter { r -> !r.contains(" FAILED") && ENGINE.find(r)?.groupValues?.get(1) == g.id && elsewhere.none { it in r } }
            .mapNotNull { TOTAL.find(it)?.groupValues?.get(1)?.toDoubleOrNull() }.filter { it > 0 }
        if (totals.isEmpty()) return null
        return totals.takeLast(3).average()
    }

    fun estimateSeconds(runs: List<String>, g: Generator): Double = measuredSeconds(runs, g) ?: fallbackSeconds(g)

    /** The whole batch: each run as long as this phone's runs of that model took. */
    fun estimateSeconds(runs: List<String>, plan: List<Run>): Double = plan.sumOf { estimateSeconds(runs, it.generator) }

    /** "כ-50 שנ׳" or "כ-2.5 דק׳". */
    fun formatEstimate(seconds: Double): String = if (seconds < 90) tr("כ-{0} שנ׳", (Math.round(seconds / 5.0) * 5).coerceAtLeast(5L))
        else tr("כ-{0} דק׳", String.format(Locale.US, "%.1f", Math.round(seconds / 30.0) / 2.0).removeSuffix(".0"))

    /** A short model name for tabs: "SF3D", "Turbo", "SPAR3D", "Hunyuan". */
    fun shortName(kind: String): String = when (Generator.ofKind(kind)) {
        Generator.SF3D -> "SF3D"
        Generator.HUNYUAN_TURBO -> "Turbo"
        Generator.SPAR3D -> "SPAR3D"
        Generator.HUNYUAN_MINI -> "Hunyuan"
        Generator.TRIPOSR -> "TripoSR"
        Generator.TRIPOSG -> "TripoSG"
        null -> kind
    }

    /**
     * Tab labels: "SF3D · 20 שנ׳" when the models differ, "גרסה 2 · 22 שנ׳" when they are versions of one
     * model; a model that appears twice in a comparison gets its version number too.
     */
    fun labels(list: List<Variant>): List<String> {
        val oneModel = list.map { it.kind }.distinct().size <= 1
        val seen = HashMap<String, Int>()
        return list.map { v ->
            val k = (seen[v.kind] ?: 0) + 1
            seen[v.kind] = k
            val name = when {
                oneModel -> tr("גרסה {0}", k)
                list.count { it.kind == v.kind } > 1 -> shortName(v.kind) + " " + k
                else -> shortName(v.kind)
            }
            if (v.seconds > 0) name + " · " + tr("{0} שנ׳", Math.round(v.seconds)) else name
        }
    }

    /** The processing screen's line: "גרסה 2 מתוך 4" or "מודל 2 מתוך 4: Turbo". */
    fun progressLine(plan: List<Run>, index: Int): String {
        val oneModel = plan.map { it.generator }.distinct().size <= 1
        return if (oneModel) tr("גרסה {0} מתוך {1}", index + 1, plan.size)
            else tr("מודל {0} מתוך {1}: {2}", index + 1, plan.size, shortName(plan[index].generator.name))
    }

    /** A file name for a new variant that no variant in [list] uses. */
    fun newFile(list: List<Variant>): String {
        var n = 2
        while (list.any { it.file == "variant_$n.bin" }) n++
        return "variant_$n.bin"
    }

    /**
     * Makes [list]'s variant [i] the main one: it moves first and takes [MAIN_FILE], the old main takes its
     * place and file. Returns the new list and the file pairs to swap on disk (mesh and its picture).
     */
    fun makeMain(list: List<Variant>, i: Int): Pair<List<Variant>, List<Pair<String, String>>> {
        if (i <= 0 || i >= list.size) return list to emptyList()
        val chosen = list[i]
        val old = list[0]
        val out = ArrayList<Variant>(list.size)
        out += chosen.copy(file = MAIN_FILE)
        for (j in 1 until list.size) out += if (j == i) old.copy(file = chosen.file) else list[j]
        return out to listOf(MAIN_FILE to chosen.file, old.renderFile to chosen.renderFile)
    }

    // ---------------------------------------------------------------- the project's meta.json

    fun toJson(p: Project): JSONObject = JSONObject().apply {
        put("name", p.name); put("created", p.created); put("backend", p.backend)
        put("quality", p.quality); put("seconds", p.seconds)
        put("vertices", p.vertices); put("triangles", p.triangles)
        put("timings", JSONObject(p.timings)); put("kind", p.kind); put("params", p.params); put("favorite", p.favorite)
        // Only projects with several results carry the list; single ones stay in the old format.
        if (p.variants.size > 1) put("variants", JSONArray().apply {
            for (v in p.variants) put(JSONObject().apply {
                put("file", v.file); put("kind", v.kind); put("seed", v.seed); put("seconds", v.seconds)
                put("triangles", v.triangles); put("vertices", v.vertices); put("quality", v.quality); put("backend", v.backend)
                put("timings", JSONObject(v.timings))
            })
        })
    }

    private fun timings(t: JSONObject?): Map<String, Double> = t?.keys()?.asSequence()?.associateWith { t.getDouble(it) } ?: emptyMap()

    /** A project from its meta.json (any version of it). */
    fun fromJson(id: String, j: JSONObject): Project {
        val p = Project(id, j.getString("name"), j.getLong("created"), j.optString("backend"),
            j.optString("quality"), j.optDouble("seconds"), j.optInt("vertices"), j.optInt("triangles"), timings(j.optJSONObject("timings")),
            j.optString("kind"), j.optString("params"), j.optBoolean("favorite"))
        val a = j.optJSONArray("variants") ?: return p
        val list = (0 until a.length()).mapNotNull { k ->
            val o = a.optJSONObject(k) ?: return@mapNotNull null
            Variant(o.optString("file").ifEmpty { return@mapNotNull null }, o.optString("kind"), o.optLong("seed"),
                o.optDouble("seconds", 0.0), o.optInt("triangles"), o.optInt("vertices"), o.optString("quality"),
                o.optString("backend"), timings(o.optJSONObject("timings")))
        }
        // A list whose first entry is not the main file is not one this app wrote: keep the single result.
        if (list.size <= 1 || list[0].file != MAIN_FILE) return p
        return p.copy(variants = list)
    }
}
