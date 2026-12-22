package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Which runs "several versions" and "compare all models" make, in what order, and how long they are said to take. */
class VariantsPlanTest {
    @Test fun seedsDifferAndStartFromTheUsualOne() {
        val s = Variants.seeds(4, randomFirst = false, rnd = Random(1))
        assertEquals(4, s.size)
        assertEquals(0L, s[0])
        assertEquals(4, s.toSet().size)
        assertTrue(s.drop(1).all { it in 1..999_999 })
        val r = Variants.seeds(4, randomFirst = true, rnd = Random(2))
        assertFalse(0L in r)
        assertEquals(4, r.toSet().size)
        // "Another version" never repeats a seed the project already has.
        val used = setOf(0L, 5L, 6L)
        val more = Variants.seeds(1, randomFirst = false, used = used, rnd = Random(3))
        assertFalse(more.single() in used)
        // Even with a generator that keeps proposing a taken seed.
        val stubborn = object : Random() { var n = 0; override fun nextInt(bound: Int) = if (n++ < 5) 4 else 7 }
        assertEquals(listOf(8L), Variants.seeds(1, randomFirst = true, used = setOf(5L), rnd = stubborn))
    }

    @Test fun deterministicModelsGetOneRun() {
        assertFalse(Variants.seedable(Generator.SF3D))
        assertFalse(Variants.seedable(Generator.TRIPOSR))
        assertTrue(Variants.seedable(Generator.SPAR3D))
        assertTrue(Variants.seedable(Generator.HUNYUAN_TURBO))
        assertTrue(Variants.seedable(Generator.HUNYUAN_MINI))
        assertEquals(1, Variants.versionsPlan(Generator.SF3D, 4, false).size)
        val turbo = Variants.versionsPlan(Generator.HUNYUAN_TURBO, 4, false, rnd = Random(4))
        assertEquals(4, turbo.size)
        assertTrue(turbo.all { it.generator == Generator.HUNYUAN_TURBO })
        assertEquals(0L, turbo[0].seed)
    }

    @Test fun compareRunsFastestFirst() {
        val plan = Variants.comparePlan(listOf(Generator.HUNYUAN_MINI, Generator.SPAR3D, Generator.SF3D, Generator.HUNYUAN_TURBO), false)
        assertEquals(listOf(Generator.SF3D, Generator.HUNYUAN_TURBO, Generator.SPAR3D, Generator.HUNYUAN_MINI), plan.map { it.generator })
        assertTrue(plan.all { it.seed == 0L })
        // Only what is available, still in that order.
        assertEquals(listOf(Generator.SF3D, Generator.HUNYUAN_MINI),
            Variants.comparePlan(listOf(Generator.HUNYUAN_MINI, Generator.SF3D), false).map { it.generator })
        // "A different result each time" applies to Hunyuan and Turbo only, as in a normal run.
        val random = Variants.comparePlan(listOf(Generator.SF3D, Generator.SPAR3D, Generator.HUNYUAN_TURBO), true, Random(5))
        assertEquals(0L, random[0].seed)
        assertEquals(0L, random[2].seed)
        assertTrue(random[1].seed != 0L)
    }

    private val runs = listOf(
        "20.12 04:42 engine=hunyuan_turbo backend=NPU total=20.4s SEGMENT=0.80 DENOISE=4.20 tri=463000 quality=Turbo · 5 צעדים",
        "20.12 04:46 engine=hunyuan_turbo backend=NPU total=22.3s SEGMENT=0.80 DENOISE=4.30 tri=571000 quality=Turbo",
        "20.12 06:07 engine=sf3d backend=NPU total=19.6s LOAD=3.00 tri=68000 quality=בינונית",
        "20.12 06:10 engine=sf3d backend=NPU total=31.0s LOAD=3.00 tri=0 quality= FAILED: OutOfMemoryError",
        "20.12 06:20 engine=hunyuan_turbo backend=NPU total=12.0s SEGMENT=0.80 tri=400000 quality=Turbo",
        "20.12 06:30 engine=hunyuan_turbo backend=NPU total=30.3s SEGMENT=0.80 tri=400000 quality=Turbo",
    )

    @Test fun estimatesUseThisPhonesRuns() {
        // The last three finished Turbo runs: 22.3, 12.0 and 30.3.
        assertEquals((22.3 + 12.0 + 30.3) / 3, Variants.measuredSeconds(runs, Generator.HUNYUAN_TURBO)!!, 1e-9)
        // A failed run doesn't count.
        assertEquals(19.6, Variants.measuredSeconds(runs, Generator.SF3D)!!, 1e-9)
        assertNull(Variants.measuredSeconds(runs, Generator.SPAR3D))
        assertEquals(30.0, Variants.estimateSeconds(runs, Generator.SPAR3D), 1e-9)
        assertEquals(60.0, Variants.estimateSeconds(emptyList(), Generator.HUNYUAN_MINI), 1e-9)
        assertEquals(20.0, Variants.estimateSeconds(emptyList(), Generator.SF3D), 1e-9)
        assertEquals(28.0, Variants.estimateSeconds(emptyList(), Generator.HUNYUAN_TURBO), 1e-9)
        val all = Variants.comparePlan(listOf(Generator.SF3D, Generator.HUNYUAN_TURBO, Generator.SPAR3D, Generator.HUNYUAN_MINI), false)
        assertEquals(20.0 + 28.0 + 30.0 + 60.0, Variants.estimateSeconds(emptyList(), all), 1e-9)
        assertEquals(19.6 + (22.3 + 12.0 + 30.3) / 3 + 30.0 + 60.0, Variants.estimateSeconds(runs, all), 1e-9)
        // An engine id that is the start of another's doesn't match it.
        assertNull(Variants.measuredSeconds(listOf("x engine=sf3dx backend=NPU total=5.0s tri=1"), Generator.SF3D))
    }

    @Test fun estimateWords() {
        assertEquals("כ-20 שנ׳", Variants.formatEstimate(19.6))
        assertEquals("כ-50 שנ׳", Variants.formatEstimate(48.0))
        assertEquals("כ-5 שנ׳", Variants.formatEstimate(1.0))
        assertEquals("כ-2.5 דק׳", Variants.formatEstimate(138.0))
        assertEquals("כ-2 דק׳", Variants.formatEstimate(115.0))
    }

    @Test fun labelsAndProgressLines() {
        val same = listOf(Variant("mesh.bin", "HUNYUAN_TURBO", 0, 22.3), Variant("variant_2.bin", "HUNYUAN_TURBO", 9, 16.0))
        assertEquals(listOf("גרסה 1 · 22 שנ׳", "גרסה 2 · 16 שנ׳"), Variants.labels(same))
        val mixed = listOf(Variant("mesh.bin", "SF3D", 0, 20.0), Variant("variant_2.bin", "HUNYUAN_TURBO", 0, 22.0),
            Variant("variant_3.bin", "HUNYUAN_TURBO", 7, 0.0))
        assertEquals(listOf("SF3D · 20 שנ׳", "Turbo 1 · 22 שנ׳", "Turbo 2"), Variants.labels(mixed))
        val versions = Variants.versionsPlan(Generator.HUNYUAN_TURBO, 4, false, rnd = Random(6))
        assertEquals("גרסה 2 מתוך 4", Variants.progressLine(versions, 1))
        val compare = Variants.comparePlan(listOf(Generator.SF3D, Generator.HUNYUAN_TURBO), false)
        assertEquals("מודל 2 מתוך 2: Turbo", Variants.progressLine(compare, 1))
    }

    @Test fun batchProgressCoversEveryRun() {
        val j = JobState(stage = Stage.ENCODE, stageProgress = 0f, plan = Generator.SF3D.stages)
        val one = j.overall
        val b = j.copy(batch = Batch(1, 4, ""))
        assertEquals((1 + one) / 4, b.overall, 1e-6f)
        assertEquals(1f, b.copy(done = true).overall, 1e-6f)
        assertEquals(0f, j.copy(stage = Stage.LOAD, batch = Batch(0, 2, "")).overall, 1e-6f)
    }
}
