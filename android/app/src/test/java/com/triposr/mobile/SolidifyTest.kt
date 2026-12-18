package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The print fix on what Hunyuan makes of a mug: walls one grid cell thin, specks on the skin.
 * Joining corners and closing holes left such walls at about 0.01 mm (Clayra 140 showed 0.03);
 * rebuilding the solid has to give a closed model whose walls a printer can make.
 */
class SolidifyTest {
    private fun thinCup(res: Int = 96, seed: Long = 5): Mesh {
        val f = FloatArray(res * res * res)
        val rnd = java.util.Random(seed)
        val step = 2f / (res - 1)
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res) {
            val x = -1f + i * step; val y = -1f + j * step; val z = -1f + k * step
            val rr = kotlin.math.sqrt(x * x + z * z)
            val side = maxOf(kotlin.math.abs(rr - 0.55f) - step * 0.45f, kotlin.math.abs(y) - 0.7f)
            val bottom = maxOf(kotlin.math.abs(y + 0.7f) - step * 0.45f, rr - 0.55f)
            val sdf = minOf(side, bottom)
            var v = 1.1f * kotlin.math.tanh(-sdf / step * 3f)
            if (kotlin.math.abs(sdf) < step && rnd.nextFloat() < 0.04f) v = -v
            val edge = i == 0 || j == 0 || k == 0 || i == res - 1 || j == res - 1 || k == res - 1
            f[(i * res + j) * res + k] = if (edge) -1.1f else v
        }
        return SurfaceNets.extract(f, res, 1f)
    }

    @Test fun thinCupBecomesClosedWithPrintableWalls() {
        val src = thinCup()
        val before = Printability.prepare(src).report
        assertTrue("the test cup starts too thin to print (${before.minWallMm} mm)", before.minWallMm < Printability.THIN_MM)
        val out = Solidify.run(src, Printability.TARGET_MM, maxTriangles = 200_000).mesh
        val r = Printability.prepare(out).report
        assertTrue("closed after the fix", r.watertight)
        assertEquals("one piece", 0, r.floatersRemoved)
        assertTrue("walls at least ${Printability.THIN_MM} mm, got ${r.minWallMm}", r.minWallMm >= Printability.THIN_MM)
        assertTrue("within the triangle limit (${out.triangleCount})", out.triangleCount <= 200_000)
        // Still a cup: the opening stays open, so the solid is far smaller than a filled cylinder.
        val (a, b, c) = r.sizeMm.sortedArray().map { it / 10.0 }  // cm: the two widths, then the height
        val filledCylinderCm3 = Math.PI / 4 * a * b * c
        assertTrue("still hollow (${r.volumeCm3} cm³ vs $filledCylinderCm3 filled)", r.volumeCm3 < filledCylinderCm3 * 0.6)
    }

    @Test fun sameModelGivesTheSameResult() {
        val src = thinCup(res = 64)
        val a = Solidify.run(src, 100f, maxTriangles = 100_000).mesh
        val b = Solidify.run(src, 100f, maxTriangles = 100_000).mesh
        assertTrue(a.indices.contentEquals(b.indices) && a.positions.contentEquals(b.positions))
    }
}
