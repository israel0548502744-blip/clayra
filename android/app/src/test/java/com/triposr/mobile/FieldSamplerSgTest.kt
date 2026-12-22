package com.triposr.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * The budgeted coarse-to-fine sampling used for the Hunyuan models ([FieldSampler.SG], a 257³ grid):
 * on smooth, soft, thin and two-piece shapes it must give the dense grid's mesh exactly, with about
 * the same number of points however soft the field is; on a field full of tiny floaters it must stay
 * under its budget; and it must give the same result on every run.
 */
class FieldSamplerSgTest {
    private val res = 257
    private val step = 2f / (res - 1)
    private val params = FieldSampler.SG.copy(fill = 16384)

    /** Signed distances in [-1, 1]³, inside > 0. */
    private fun sphere(x: Float, y: Float, z: Float) = 0.6f - sqrt(x * x + y * y + z * z)
    private fun shell(x: Float, y: Float, z: Float, thick: Float) = thick / 2 - abs(sqrt(x * x + y * y + z * z) - 0.6f)
    private fun blobs(x: Float, y: Float, z: Float): Float {
        val a = 0.3f - sqrt((x - 0.4f) * (x - 0.4f) + y * y + z * z)
        val b = 0.05f - sqrt((x + 0.5f) * (x + 0.5f) + (y - 0.3f) * (y - 0.3f) + z * z)
        return maxOf(a, b)
    }

    /** Model-like logits: saturating, [width] grid steps wide (wider = "softer"), with a small ripple. */
    private fun logits(sdf: (Float, Float, Float) -> Float, width: Float) = { x: Float, y: Float, z: Float ->
        1.2f * tanh(sdf(x, y, z) / (width * step)) + 0.02f * sin(31f * x + 17f * y + 23f * z)
    }

    private fun point(q: Int, p: FloatArray) {
        p[0] = -1f + q / (res * res) * step; p[1] = -1f + q / res % res * step; p[2] = -1f + q % res * step
    }

    private fun closeBoundary(f: FloatArray) {
        val l = res - 1
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res)
            if (i == 0 || j == 0 || k == 0 || i == l || j == l || k == l) {
                val n = (i * res + j) * res + k
                if (f[n] > 0f) f[n] = -1e-3f
            }
    }

    private fun dense(v: (Float, Float, Float) -> Float): FloatArray {
        val f = FloatArray(res * res * res); val p = FloatArray(3)
        for (q in f.indices) { point(q, p); f[q] = v(p[0], p[1], p[2]) }
        closeBoundary(f)
        return f
    }

    private fun sampled(v: (Float, Float, Float) -> Float, p: FieldSampler.Params = params): Pair<FloatArray, FieldSampler.Stats> {
        val f = FloatArray(res * res * res); val pt = FloatArray(3)
        val stats = FieldSampler.sample(f, res, p) { idx, n ->
            for (q in 0 until n) { point(idx[q], pt); f[idx[q]] = v(pt[0], pt[1], pt[2]) }
        }
        closeBoundary(f)
        return f to stats
    }

    /** Cells the dense surface crosses whose 8 corner signs differ in the sampled grid. */
    private fun signMismatches(d: FloatArray, s: FloatArray): Int {
        var bad = 0
        val c = res - 1
        for (i in 0 until c) for (j in 0 until c) for (k in 0 until c) {
            var m1 = 0; var m2 = 0
            for (n in 0..7) {
                val q = ((i + (n and 1)) * res + j + (n shr 1 and 1)) * res + k + (n shr 2)
                if (d[q] > 0f) m1 = m1 or (1 shl n)
                if (s[q] > 0f) m2 = m2 or (1 shl n)
            }
            if (m1 != 0 && m1 != 255 && m1 != m2) bad++
        }
        return bad
    }

    private fun checkExact(name: String, v: (Float, Float, Float) -> Float): FieldSampler.Stats {
        val d = dense(v)
        val (s, stats) = sampled(v)
        val dm = SurfaceNets.extract(d, res, 1f)
        val sm = SurfaceNets.extract(s, res, 1f)
        println("$name: ${dm.triangleCount} triangles; $stats (%.1f%% of the grid)".format(100.0 * stats.points / d.size))
        assertTrue("$name: empty", dm.triangleCount > 0)
        assertEquals("$name: cells with other signs near the surface", 0, signMismatches(d, s))
        assertArrayEquals("$name: positions", dm.positions, sm.positions, 0f)
        assertArrayEquals("$name: triangles", dm.indices, sm.indices)
        assertEquals("$name: budget hit", 0, stats.budgetHits)
        assertTrue("$name: ${stats.points} points over the budget", stats.points <= params.budget)
        return stats
    }

    @Test fun sameMeshAsDenseHardAndSoft() {
        val hard = checkExact("sphere hard", logits(::sphere, 1.5f))
        val soft = checkExact("sphere very soft", logits(::sphere, 20f))
        // The old |v| < 0.95 rule took 0.86M points for the hard sphere and 4.3M for the soft one.
        assertTrue("soft ${soft.points} vs hard ${hard.points}", soft.points < hard.points * 1.15)
        assertTrue("hard sphere took ${hard.points}", hard.points < 1_000_000)
    }

    @Test fun thinShellSurvives() {
        // Walls of 1.2 and 2 grid steps, between the 4-step first lattice points.
        checkExact("shell 1.2 steps", logits({ x, y, z -> shell(x, y, z, 1.2f * step) }, 1.5f))
        checkExact("shell 2 steps soft", logits({ x, y, z -> shell(x, y, z, 2f * step) }, 8f))
    }

    @Test fun twoBlobsBothFound() {
        // The small blob is about 6 steps wide.
        checkExact("two blobs", logits(::blobs, 4f))
    }

    /** A soft mug-sized body inside a cloud of tiny floaters (a noisy model output). */
    private val fog = { x: Float, y: Float, z: Float ->
        val body = 1.2f * tanh(sphere(x, y, z) / (6f * step))
        val cloud = if (x * x + y * y + z * z < 0.5f) -0.05f + 0.1f * sin(41f * x) * sin(37f * y + 1f) * sin(43f * z + 2f) else -1f
        maxOf(body, cloud)
    }

    @Test fun budgetCapsANoisyField() {
        for (budget in intArrayOf(params.budget, 800_000)) {
            val p = params.copy(budget = budget)
            val (f, stats) = sampled(fog, p)
            println("fog, budget $budget: $stats")
            assertTrue("${stats.points} points over $budget", stats.points <= budget)
            assertTrue("the budget should have stopped it", stats.budgetHits > 0)
            assertTrue(SurfaceNets.extract(f, res, 1f).triangleCount > 0)
        }
    }

    @Test fun sameResultEveryRun() {
        for (v in listOf(logits(::sphere, 20f), fog)) {
            val (a, sa) = sampled(v)
            val (b, sb) = sampled(v)
            assertEquals(sa.perLevel, sb.perLevel)
            assertEquals(sa.rounds, sb.rounds)
            assertEquals(sa.budgetHits, sb.budgetHits)
            assertArrayEquals(a, b, 0f)
        }
    }
}
