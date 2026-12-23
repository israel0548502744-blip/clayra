package com.triposr.mobile

import android.content.Context
import android.os.PowerManager
import java.util.Locale
import kotlin.math.roundToInt

/** One past generation, read back from the line Engines.record keeps ("Model runs" in diagnostics). */
data class PastRun(val engine: String, val total: Double, val stages: Map<String, Double>, val steps: Int?, val failed: Boolean,
                   /** SPAR3D with "fast points" (PointSampler), as the quality text says. */
                   val fastPoints: Boolean = false,
                   /** The processor that ran it ("NPU", "GPU", "CPU"), or null in an old line. */
                   val backend: String? = null)

/**
 * This phone's own times: how long a model took here before, for the create screen's goals ("כ-22 שניות")
 * and the progress screen's "עוד כ-12 שניות". Pure logic (RunTimesTest).
 */
object RunTimes {
    /** How many of the last matching runs the median is taken over. */
    const val LAST = 5

    private val ENGINE = Regex("""\bengine=(\S+)""")
    private val BACKEND = Regex("""\bbackend=(\S+)""")
    private val TOTAL = Regex("""\btotal=([0-9]+(?:\.[0-9]+)?)s\b""")
    private val STAGE = Regex("""\b([A-Z]+)=([0-9]+(?:\.[0-9]+)?)(?=\s|$)""")
    /** The steps as the quality text names them, in Hebrew or English ("Turbo · 10 צעדים"). */
    private val STEPS = Regex("""\b([0-9]+) (?:צעדים|steps)""")

    fun parse(line: String): PastRun? {
        val engine = ENGINE.find(line)?.groupValues?.get(1) ?: return null
        val total = TOTAL.find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        val failed = line.contains(" FAILED")
        val head = line.substringBefore(" quality=")
        val stages = STAGE.findAll(head).mapNotNull { m ->
            val name = m.groupValues[1]
            if (Stage.entries.none { it.name == name }) null else name to m.groupValues[2].toDouble()
        }.toMap()
        val steps = STEPS.find(line.substringAfter(" quality=", ""))?.groupValues?.get(1)?.toIntOrNull()
        val quality = line.substringAfter(" quality=", "")
        return PastRun(engine, total, stages, steps, failed, quality.contains("נקודות מהירות") || quality.contains("fast points"),
            BACKEND.find(head)?.groupValues?.get(1))
    }

    fun parseAll(lines: List<String>): List<PastRun> = lines.mapNotNull { parse(it) }

    fun median(xs: List<Double>): Double? {
        if (xs.isEmpty()) return null
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }

    /** Finished runs of [g] (with [steps] for Turbo, whose time depends on them and on the [processor]), last [LAST], oldest first. */
    fun matching(runs: List<PastRun>, g: Generator, steps: Int?, fastPoints: Boolean? = null, processor: Backend = Engines.backendOf(g)): List<PastRun> =
        runs.filter { r -> !r.failed && r.total > 0 && r.engine == g.id && (g != Generator.HUNYUAN_TURBO || steps == null || r.steps == steps) &&
            (g != Generator.HUNYUAN_TURBO || r.backend == null || r.backend == processor.short) &&
            (fastPoints == null || r.fastPoints == fastPoints) }
            .takeLast(LAST)

    /**
     * When this phone has no run of it yet: SF3D 20 s, Turbo 22 s at 10 steps and 28 s at 20 (about 0.6 s a
     * step from there), Hunyuan 60 s; the others as the variants estimate has them.
     */
    fun fallbackSeconds(g: Generator, steps: Int?): Double = when (g) {
        Generator.SF3D -> 20.0
        Generator.HUNYUAN_TURBO -> if (Engines.backendOf(g) != Backend.NPU) turboElsewhere(steps ?: Settings.DEFAULT_TURBO_STEPS) else (steps ?: Settings.DEFAULT_TURBO_STEPS).let { s -> if (s >= 20) 28.0 else 22.0 + (s - 10) * 0.6 }
        Generator.HUNYUAN_MINI -> 60.0
        else -> Variants.fallbackSeconds(g)
    }

    /**
     * Turbo on the CPU or the GPU before this phone's first run there: 65 s at 5 steps and 5.7 s a step measured
     * on 4 server ARM cores (Neoverse N2, Dec 23), with room for a phone's slower ones. No phone was timed yet.
     */
    fun turboElsewhere(steps: Int): Double = 90.0 + (steps - 5) * 7.0

    /** The whole run: the median of this phone's last runs of it, else [fallbackSeconds]. */
    fun estimate(runs: List<PastRun>, g: Generator, steps: Int?, fastPoints: Boolean? = null): Double =
        median(matching(runs, g, steps, fastPoints).map { it.total }) ?: fallbackSeconds(g, steps)

    /**
     * Seconds per stage of [plan]: each stage's median over the runs that timed it; a stage none timed
     * gets its share (Stage.weight) of [estimate].
     */
    fun stageSeconds(runs: List<PastRun>, g: Generator, steps: Int?, plan: List<Stage>, fastPoints: Boolean? = null): Map<Stage, Double> {
        val m = matching(runs, g, steps, fastPoints)
        val total = estimate(runs, g, steps, fastPoints)
        val weights = plan.sumOf { it.weight.toDouble() }.coerceAtLeast(1e-6)
        return plan.associateWith { s -> median(m.mapNotNull { it.stages[s.name] }) ?: total * s.weight / weights }
    }

    /** Seconds left: the rest of [current] (by its progress) and every later stage of the plan, times [slower]. */
    fun remaining(perStage: Map<Stage, Double>, plan: List<Stage>, current: Stage, progress: Float, slower: Double = 1.0): Double {
        var left = 0.0
        for (s in plan) {
            val t = perStage[s] ?: 0.0
            if (s == current) left += t * (1 - progress.coerceIn(0f, 1f))
            else if (s.ordinal > current.ordinal) left += t
        }
        return left * slower
    }

    /** A warm phone runs its processors slower: estimates are stretched by this much. */
    const val WARM_FACTOR = 1.25

    /** The phone reports at least moderate heat (PowerManager thermal status). */
    fun warm(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    }.getOrDefault(false)

    /** "כ-22 שניות", "כדקה", "כ-2 דקות". */
    fun formatAbout(seconds: Double): String = when {
        seconds < 60 -> tr("כ-{0} שניות", roundSeconds(seconds))
        seconds < 105 -> tr("כדקה")
        else -> tr("כ-{0} דקות", (seconds / 60).roundToInt())
    }

    /** "עוד כ-12 שניות"; "עוד רגע" in the last seconds. */
    fun formatRemaining(seconds: Double): String = when {
        seconds < 3 -> tr("עוד רגע")
        seconds < 60 -> tr("עוד כ-{0} שניות", roundSeconds(seconds))
        seconds < 105 -> tr("עוד כדקה")
        else -> tr("עוד כ-{0} דקות", (seconds / 60).roundToInt())
    }

    /** Whole seconds up to 20, then steps of 5, so the number doesn't jitter. */
    fun roundSeconds(seconds: Double): Int =
        if (seconds < 20) seconds.roundToInt().coerceAtLeast(1) else ((seconds / 5).roundToInt() * 5)
}

/** The create screen's three choices by what the model is for, instead of technical settings first. */
enum class Goal { FAST, PRINT, ACCURATE }

/** What a goal runs: the model, Turbo's steps (null = the model's own), and smoothing (null = the user's switch). */
data class GoalPlan(val goal: Goal, val model: Generator, val steps: Int?, val smooth: Boolean?)

object Goals {
    const val PRINT_STEPS = 10
    const val ACCURATE_STEPS = 20

    /**
     * fast: Stable Fast 3D. print: Turbo at 10 steps with smoothing on. most accurate: regular Hunyuan where
     * [usable] says it can run here, else Turbo at 20 steps.
     */
    fun plan(goal: Goal, usable: (Generator) -> Boolean): GoalPlan = when (goal) {
        Goal.FAST -> GoalPlan(goal, Generator.SF3D, null, null)
        Goal.PRINT -> GoalPlan(goal, Generator.HUNYUAN_TURBO, PRINT_STEPS, true)
        Goal.ACCURATE -> if (usable(Generator.HUNYUAN_MINI)) GoalPlan(goal, Generator.HUNYUAN_MINI, null, null)
            else GoalPlan(goal, Generator.HUNYUAN_TURBO, ACCURATE_STEPS, null)
    }

    /** The goal today's settings already match (an update keeps what the user chose), or null. */
    fun infer(generator: Generator, turboSteps: Int, smooth: Boolean): Goal? = when {
        generator == Generator.SF3D -> Goal.FAST
        generator == Generator.HUNYUAN_TURBO && turboSteps == PRINT_STEPS && smooth -> Goal.PRINT
        generator == Generator.HUNYUAN_TURBO && turboSteps == ACCURATE_STEPS -> Goal.ACCURATE
        generator == Generator.HUNYUAN_MINI -> Goal.ACCURATE
        else -> null
    }

    /** The goal for a first launch: the first of print, fast, most accurate that can run here. */
    fun firstChoice(usable: (Generator) -> Boolean): Goal? =
        listOf(Goal.PRINT, Goal.FAST, Goal.ACCURATE).firstOrNull { usable(plan(it, usable).model) }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun usable(ctx: Context, g: Generator) = g.ready(ctx) && g.unavailableReason(ctx) == null

    /**
     * The last goal chosen; null = the user's own settings (custom). Never chosen: a first launch starts on
     * [firstChoice]; an existing user starts on the goal their settings match ([infer]), else custom.
     */
    fun current(ctx: Context): Goal? {
        val p = prefs(ctx)
        p.getString("create_goal", null)?.let { v -> return Goal.entries.firstOrNull { it.name == v } }
        return if (!p.contains("generator")) firstChoice { usable(ctx, it) }
        else infer(Settings.generator(ctx), Settings.turboSteps(ctx), Settings.smooth(ctx))
    }

    /** Remembers [goal] (null = custom, after a change under "advanced"). */
    fun set(ctx: Context, goal: Goal?) {
        prefs(ctx).edit().putString("create_goal", goal?.name ?: "CUSTOM").apply()
        CrashLog.log("Create goal: ${goal?.name ?: "custom"}")
    }

    /** Turbo's steps for a run: the goal's when the goal runs Turbo, else the user's setting. */
    fun turboSteps(ctx: Context): Int =
        current(ctx)?.let { plan(it) { g -> usable(ctx, g) } }?.takeIf { it.model == Generator.HUNYUAN_TURBO }?.steps
            ?: Settings.turboSteps(ctx)

    /** The steps a run of [g] takes, for its time estimate (Turbo only; null for the others). */
    fun stepsFor(ctx: Context, g: Generator): Int? = if (g == Generator.HUNYUAN_TURBO) turboSteps(ctx) else null

    fun describe(goal: Goal?) = goal?.name?.lowercase(Locale.US) ?: "custom"
}
