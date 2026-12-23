package com.triposr.mobile

import com.triposr.mobile.ui.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The create screen's goals and this phone's time estimates (RunTimes, Goals), and the viewer's modes. */
class CreateGoalsTest {
    private fun turbo(total: Double, steps: Int, encode: Double = 8.0, denoise: Double = 5.0, failed: Boolean = false) =
        "22.12 04:46 engine=hunyuan_turbo backend=NPU total=%.1fs SEGMENT=0.40 ENCODE=%.2f DENOISE=%.2f FIELD=6.00 SURFACE=1.10 COLOR=0.80 TEXTURE=0.70 tri=150000 quality=Hunyuan3D-2mini Turbo · %d צעדים · חדות 8.0%s"
            .format(java.util.Locale.US, total, encode, denoise, steps, if (failed) " FAILED: out of memory" else "")
    private fun sf3d(total: Double) = "22.12 04:50 engine=sf3d backend=NPU total=%.1fs LOAD=0.50 SEGMENT=0.30 ENCODE=9.00 FIELD=4.00 SURFACE=1.00 COLOR=0.50 TEXTURE=2.00 tri=90000 quality=בינונית".format(java.util.Locale.US, total)

    @Test fun parsesARecordLine() {
        val r = RunTimes.parse(turbo(22.3, 10))!!
        assertEquals("hunyuan_turbo", r.engine)
        assertEquals(22.3, r.total, 1e-9)
        assertEquals(10, r.steps)
        assertFalse(r.failed)
        assertEquals(8.0, r.stages["ENCODE"]!!, 1e-9)
        assertEquals(7, r.stages.size)
        // Only stage names count (not "tri=" or the backend), and English quality text gives the steps too.
        assertFalse("tri" in r.stages || "NPU" in r.stages)
        val en = RunTimes.parse("01.12 10:00 engine=hunyuan_turbo backend=NPU total=19.0s DENOISE=3.0 tri=1 quality=Hunyuan3D-2mini Turbo · 5 steps")!!
        assertEquals(5, en.steps)
        assertTrue(RunTimes.parse(turbo(4.0, 10, failed = true))!!.failed)
        assertNull(RunTimes.parse("garbage"))
        assertNull(RunTimes.parse(sf3d(20.0))!!.steps)
    }

    @Test fun medianOfTheLastRuns() {
        assertNull(RunTimes.median(emptyList()))
        assertEquals(3.0, RunTimes.median(listOf(5.0, 1.0, 3.0))!!, 1e-9)
        assertEquals(2.5, RunTimes.median(listOf(4.0, 1.0, 2.0, 3.0))!!, 1e-9)
        // Six runs of 10 steps: only the last five count, so the old slow one drops out; failures never count.
        val lines = listOf(turbo(60.0, 10), turbo(20.0, 10), turbo(21.0, 10), turbo(5.0, 10, failed = true), turbo(23.0, 10),
            turbo(22.0, 10), turbo(40.0, 20), turbo(24.0, 10), sf3d(18.0))
        val runs = RunTimes.parseAll(lines)
        assertEquals(22.0, RunTimes.estimate(runs, Generator.HUNYUAN_TURBO, 10), 1e-9)
        // Turbo's time is by its steps.
        assertEquals(40.0, RunTimes.estimate(runs, Generator.HUNYUAN_TURBO, 20), 1e-9)
        assertEquals(18.0, RunTimes.estimate(runs, Generator.SF3D, null), 1e-9)
    }

    @Test fun turboTimesArePerProcessor() {
        fun on(b: String, total: Double) = turbo(total, 10).replace("backend=NPU", "backend=${b}")
        val runs = RunTimes.parseAll(listOf(on("NPU", 22.0), on("GPU", 70.0), on("CPU", 200.0), on("GPU", 60.0), on("CPU", 180.0)))
        assertEquals(listOf("NPU", "GPU", "CPU", "GPU", "CPU"), runs.map { it.backend })
        fun total(b: Backend) = RunTimes.matching(runs, Generator.HUNYUAN_TURBO, 10, processor = b).map { it.total }
        assertEquals(listOf(22.0), total(Backend.NPU)); assertEquals(listOf(70.0, 60.0), total(Backend.GPU)); assertEquals(listOf(200.0, 180.0), total(Backend.CPU))
        assertFalse(ProcessorRules.cpuFaster(runs, 10))
        assertTrue(ProcessorRules.cpuFaster(RunTimes.parseAll(listOf(on("GPU", 200.0), on("CPU", 180.0))), 10))
        assertFalse("one of them never ran", ProcessorRules.cpuFaster(RunTimes.parseAll(listOf(on("CPU", 180.0))), 10))
    }

    @Test fun fallbacksWithoutHistory() {
        val none = emptyList<PastRun>()
        assertEquals(20.0, RunTimes.estimate(none, Generator.SF3D, null), 1e-9)
        assertEquals(22.0, RunTimes.estimate(none, Generator.HUNYUAN_TURBO, 10), 1e-9)
        assertEquals(28.0, RunTimes.estimate(none, Generator.HUNYUAN_TURBO, 20), 1e-9)
        assertEquals(60.0, RunTimes.estimate(none, Generator.HUNYUAN_MINI, null), 1e-9)
        // Fewer steps: shorter, never longer than 10 steps.
        assertTrue(RunTimes.estimate(none, Generator.HUNYUAN_TURBO, 3) < RunTimes.estimate(none, Generator.HUNYUAN_TURBO, 5))
        assertTrue(RunTimes.estimate(none, Generator.HUNYUAN_TURBO, 5) < 22.0)
        // Another model's runs don't count.
        assertEquals(20.0, RunTimes.estimate(RunTimes.parseAll(listOf(turbo(30.0, 10))), Generator.SF3D, null), 1e-9)
    }

    @Test fun remainingTimeFollowsTheStages() {
        val runs = RunTimes.parseAll(listOf(turbo(22.0, 10, encode = 8.0, denoise = 4.0), turbo(22.0, 10, encode = 10.0, denoise = 6.0)))
        val plan = Generator.HUNYUAN_TURBO.stages
        val per = RunTimes.stageSeconds(runs, Generator.HUNYUAN_TURBO, 10, plan)
        assertEquals(9.0, per[Stage.ENCODE]!!, 1e-9)
        assertEquals(5.0, per[Stage.DENOISE]!!, 1e-9)
        // Halfway through the shape: half of it plus field, surface, colour and texture.
        val left = RunTimes.remaining(per, plan, Stage.DENOISE, 0.5f)
        assertEquals(2.5 + 6.0 + 1.1 + 0.8 + 0.7, left, 1e-9)
        assertEquals(left * RunTimes.WARM_FACTOR, RunTimes.remaining(per, plan, Stage.DENOISE, 0.5f, RunTimes.WARM_FACTOR), 1e-9)
        assertEquals(0.0, RunTimes.remaining(per, plan, Stage.TEXTURE, 1f), 1e-9)
        // No history: the fallback total spread by the stages' weights, adding up to it.
        val guess = RunTimes.stageSeconds(emptyList(), Generator.SF3D, null, Generator.SF3D.stages)
        assertEquals(20.0, guess.values.sum(), 1e-6)
        assertEquals(20.0, RunTimes.remaining(guess, Generator.SF3D.stages, Stage.LOAD, 0f), 1e-6)
    }

    @Test fun fastPointsRunsAreTimedApart() {
        val slow = "22.12 05:00 engine=spar3d backend=NPU total=40.0s DENOISE=20.0 tri=1 quality=בינונית"
        val fast = "22.12 05:01 engine=spar3d backend=NPU total=28.0s DENOISE=8.0 tri=1 quality=בינונית · נקודות מהירות"
        val runs = RunTimes.parseAll(listOf(slow, fast))
        assertTrue(runs[1].fastPoints)
        assertEquals(28.0, RunTimes.estimate(runs, Generator.SPAR3D, null, fastPoints = true), 1e-9)
        assertEquals(40.0, RunTimes.estimate(runs, Generator.SPAR3D, null, fastPoints = false), 1e-9)
        assertEquals(34.0, RunTimes.estimate(runs, Generator.SPAR3D, null), 1e-9)
    }

    @Test fun wording() {
        assertEquals("כ-20 שניות", RunTimes.formatAbout(20.4))
        assertEquals("כ-25 שניות", RunTimes.formatAbout(26.0))
        assertEquals("כדקה", RunTimes.formatAbout(62.0))
        assertEquals("כ-2 דקות", RunTimes.formatAbout(130.0))
        assertEquals("עוד כ-12 שניות", RunTimes.formatRemaining(12.3))
        assertEquals("עוד רגע", RunTimes.formatRemaining(1.0))
        assertEquals(1, RunTimes.roundSeconds(0.2))
    }

    @Test fun goalPlans() {
        val all: (Generator) -> Boolean = { true }
        val noMini: (Generator) -> Boolean = { it != Generator.HUNYUAN_MINI }
        assertEquals(GoalPlan(Goal.FAST, Generator.SF3D, null, null), Goals.plan(Goal.FAST, all))
        assertEquals(GoalPlan(Goal.PRINT, Generator.HUNYUAN_TURBO, 10, true), Goals.plan(Goal.PRINT, all))
        assertEquals(Generator.HUNYUAN_MINI, Goals.plan(Goal.ACCURATE, all).model)
        assertEquals(GoalPlan(Goal.ACCURATE, Generator.HUNYUAN_TURBO, 20, null), Goals.plan(Goal.ACCURATE, noMini))
        // Today's settings map back to their goal; anything else is the user's own.
        assertEquals(Goal.FAST, Goals.infer(Generator.SF3D, 5, false))
        assertEquals(Goal.PRINT, Goals.infer(Generator.HUNYUAN_TURBO, 10, true))
        assertNull(Goals.infer(Generator.HUNYUAN_TURBO, 10, false))
        assertNull(Goals.infer(Generator.HUNYUAN_TURBO, 5, true))
        assertEquals(Goal.ACCURATE, Goals.infer(Generator.HUNYUAN_TURBO, 20, false))
        assertNull(Goals.infer(Generator.SPAR3D, 5, true))
        // A first launch starts on the first goal that can run here.
        assertEquals(Goal.PRINT, Goals.firstChoice(all))
        assertEquals(Goal.FAST, Goals.firstChoice { it == Generator.SF3D })
        assertNull(Goals.firstChoice { false })
    }

    @Test fun draftStepsAreAllowedAndScheduled() {
        assertTrue(Settings.DRAFT_TURBO_STEPS in Settings.TURBO_STEPS)
        assertEquals(5, Settings.DEFAULT_TURBO_STEPS)
        // Turbo's consistency schedule at 3 steps (pcm 100): 0, 329/999, 659/999, then 1, rising.
        val s = SgEngine.consistencySigmas(3, 100)
        assertEquals(4, s.size)
        assertEquals(0.0, s[0], 1e-9)
        assertEquals(329.0 / 999, s[1], 1e-6)
        assertEquals(659.0 / 999, s[2], 1e-6)
        assertEquals(1.0, s[3], 1e-9)
        // The 5-step schedule is still the documented one.
        val five = SgEngine.consistencySigmas(5, 100)
        assertEquals(799.0 / 999, five[4], 1e-6)
    }

    @Test fun viewModes() {
        assertEquals(ViewMode.COLOR, ViewMode.of(colors = true, wire = false))
        assertEquals(ViewMode.CLAY, ViewMode.of(colors = false, wire = false))
        assertEquals(ViewMode.WIRE, ViewMode.of(colors = true, wire = true))
        for (m in ViewMode.entries) assertEquals(m, ViewMode.of(m.colors, m.wire))
        assertFalse(ViewMode.CLAY.colors)
    }
}
