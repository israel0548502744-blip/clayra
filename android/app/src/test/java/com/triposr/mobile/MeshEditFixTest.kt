package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Auto-fix on a voxel-like model: a ball with a one-cell-thin fin and specks of noise on its skin,
 * the way a near-binary field comes out of the decoder. Clayra 134 turned such a watertight model
 * into a leaky one: settling a spike put two vertices of the thin fin on the same point.
 */
class MeshEditFixTest {
    private fun noisyBall(res: Int = 48, seed: Long = 7): Mesh {
        val f = FloatArray(res * res * res)
        val rnd = java.util.Random(seed)
        val c = (res - 1) / 2f
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res) {
            val x = (i - c) / c; val y = (j - c) / c; val z = (k - c) / c
            val ball = 0.55f - kotlin.math.sqrt(x * x + y * y + z * z)
            val fin = j == res / 2 && kotlin.math.abs(x) < 0.85f && kotlin.math.abs(z) < 0.2f
            var v = if (ball > 0f || fin) 1.1f else -1.1f
            if (kotlin.math.abs(ball) < 0.06f && rnd.nextFloat() < 0.15f) v = -v
            val edge = i == 0 || j == 0 || k == 0 || i == res - 1 || j == res - 1 || k == res - 1
            f[(i * res + j) * res + k] = if (edge) -1.1f else v
        }
        return SurfaceNets.extract(f, res, 0.87f)
    }

    @Test fun autoFixKeepsTheModelWatertight() {
        for (seed in 1L..4L) {
            val e = MeshEditor(noisyBall(seed = seed))
            e.removeLoose()
            repeat(3) { e.autoFix() }
            val r = Printability.prepare(e.result()).report
            assertTrue("seed $seed: still closed after three auto-fixes", r.watertight)
        }
    }

    @Test fun autoFixGivesTheSameResultEveryTime() {
        val a = MeshEditor(noisyBall()).also { it.autoFix() }.result()
        val b = MeshEditor(noisyBall()).also { it.autoFix() }.result()
        assertEquals(a.triangleCount, b.triangleCount)
        assertTrue(a.positions.contentEquals(b.positions))
    }

    @Test fun manyStrokesStayWithinTheUndoBudget() {
        val e = MeshEditor(noisyBall(res = 64))
        val camera = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }
        repeat(40) { s ->
            val p = e.pick(camera, 1000, 1000, 300f + s * 10f, 500f, 60f, through = false)
            if (s % 2 == 0) e.erase(p.verts) else e.push(p, 0.05f)
            e.endStroke()
        }
        assertTrue(e.canUndo)
        var undos = 0
        while (e.undo()) undos++
        assertTrue("history kept, but not unbounded: $undos", undos in 1..30)
    }
}
