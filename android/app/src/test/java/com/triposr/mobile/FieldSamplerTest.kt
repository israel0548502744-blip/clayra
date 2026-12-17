package com.triposr.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * The coarse-to-fine field must give the very same mesh as sampling every grid point, also for
 * thin parts (a one-cell fin, a thin handle) and a small floating blob, and the same mesh on
 * every run.
 */
class FieldSamplerTest {
    private val params = FieldSampler.Params(stride = 8, band = 0.25f, dilate = 1)

    /** A mug-like shape in field units (inside > 0), like the model's density minus the level. */
    private fun value(x: Float, y: Float, z: Float, seed: Int): Float {
        // Body: a hollow cylinder with a floor.
        val r = sqrt(x * x + z * z)
        val wall = 0.05f - kotlin.math.abs(r - 0.45f)
        val inHeight = 0.5f - kotlin.math.abs(y)
        val body = minOf(wall, inHeight)
        val floor = minOf(0.45f - r, 0.04f - kotlin.math.abs(y + 0.46f))
        // Handle: a thin torus beside the body (tube radius about one grid step at 96).
        val hx = x - 0.62f; val hd = sqrt(hx * hx + y * y) - 0.2f
        val handle = 0.018f - sqrt(hd * hd + z * z)
        // A one-cell fin on top and a small floating blob.
        val fin = minOf(0.006f - kotlin.math.abs(z), 0.3f - kotlin.math.abs(x), minOf(y - 0.5f, 0.62f - y))
        val bx = x + 0.7f; val by = y - 0.7f; val bz = z - 0.1f * (seed % 3)
        val blob = 0.03f - sqrt(bx * bx + by * by + bz * bz)
        val v = maxOf(body, floor, handle, fin, blob)
        // Model-like units: steep near the skin, with a little fixed ripple.
        return 40f * v + 0.3f * kotlin.math.sin(17f * x + 11f * y + 7f * z + seed)
    }

    private fun point(q: Int, res: Int, radius: Float, out: FloatArray) {
        val step = 2f * radius / (res - 1)
        out[0] = -radius + (q / (res * res)) * step
        out[1] = -radius + (q / res % res) * step
        out[2] = -radius + (q % res) * step
    }

    private fun closeBoundary(field: FloatArray, res: Int) {
        val last = res - 1
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res)
            if (i == 0 || j == 0 || k == 0 || i == last || j == last || k == last) {
                val n = (i * res + j) * res + k
                if (field[n] > 0f) field[n] = -1e-3f
            }
    }

    private fun dense(res: Int, seed: Int): Mesh {
        val f = FloatArray(res * res * res); val p = FloatArray(3)
        for (q in f.indices) { point(q, res, 1f, p); f[q] = value(p[0], p[1], p[2], seed) }
        closeBoundary(f, res)
        return SurfaceNets.extract(f, res, 1f)
    }

    private fun sampled(res: Int, seed: Int): Pair<Mesh, FieldSampler.Stats> {
        val f = FloatArray(res * res * res); val p = FloatArray(3)
        val stats = FieldSampler.sample(f, res, params) { idx, n ->
            for (q in 0 until n) { point(idx[q], res, 1f, p); f[idx[q]] = value(p[0], p[1], p[2], seed) }
        }
        closeBoundary(f, res)
        return SurfaceNets.extract(f, res, 1f) to stats
    }

    @Test fun sameMeshAsEveryPoint() {
        for (res in intArrayOf(96, 129)) for (seed in 0..2) {
            val d = dense(res, seed)
            val (s, stats) = sampled(res, seed)
            assertTrue("res $res seed $seed: empty", d.triangleCount > 0)
            assertArrayEquals("res $res seed $seed: positions", d.positions, s.positions, 0f)
            assertArrayEquals("res $res seed $seed: triangles", d.indices, s.indices)
            val share = stats.points.toDouble() / (res * res * res)
            println("res $res seed $seed: ${d.triangleCount} triangles, ${"%.1f".format(100 * share)}% of the points, ${stats.rounds} calls")
            assertTrue("res $res seed $seed queried ${share}", share < 0.5)
        }
    }

    @Test fun sameMeshEveryRun() {
        val (a, sa) = sampled(96, 1)
        val (b, sb) = sampled(96, 1)
        assertArrayEquals(a.positions, b.positions, 0f)
        assertArrayEquals(a.indices, b.indices)
        assertEquals(sa.points, sb.points)
        assertEquals(sa.rounds, sb.rounds)
    }
}
