package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * Print mode's repair of the field before the surface (FieldRepair), on synthetic fields shaped like
 * what the models make: a closed shell with a bubble inside, an open cup with one-cell walls, a main
 * blob with specks, a thin plate. Inside > 0, as the engines give it.
 */
class FieldRepairTest {
    private val g = 64

    private fun field(sdf: (Float, Float, Float) -> Float): FloatArray {
        val f = FloatArray(g * g * g)
        for (i in 0 until g) for (j in 0 until g) for (k in 0 until g) {
            val edge = i == 0 || j == 0 || k == 0 || i == g - 1 || j == g - 1 || k == g - 1
            // Field in cells, positive inside, like a logit around the surface.
            f[(i * g + j) * g + k] = if (edge) -1f else -sdf(i.toFloat(), j.toFloat(), k.toFloat())
        }
        return f
    }

    private fun at(f: FloatArray, i: Int, j: Int, k: Int) = f[(i * g + j) * g + k]
    private fun len(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)
    private val c = 32f

    /** Solid cells along a line through the grid's centre (i varies). */
    private fun solidRun(f: FloatArray, from: Int, j: Int, k: Int): Int {
        var n = 0; var i = from
        while (i < g && at(f, i, j, k) <= 0f) i++
        while (i < g && at(f, i, j, k) > 0f) { n++; i++ }
        return n
    }

    @Test fun closedShellWithBubbleBecomesSolid() {
        // A ball of radius 20 with a hollow of radius 15 inside: a 5-cell shell around a closed bubble.
        val f = field { x, y, z -> val r = len(x - c, y - c, z - c); maxOf(r - 20f, 15f - r) }
        assertTrue("the centre starts empty", at(f, 32, 32, 32) < 0f)
        val r = FieldRepair.repair(f, g, wallMm = 1.2f, longestMm = 100f, smooth = false)
        assertEquals("one cavity", 1, r.cavities)
        assertTrue("the centre is solid now", at(f, 32, 32, 32) > 0f)
        val m = SurfaceNets.extract(f, g, 1f)
        assertEquals("one closed piece, no inner skin", 1, PrintFix.components(m).second)
        assertTrue(Printability.prepare(m).report.watertight)
    }

    @Test fun openCupStaysOpenAndItsWallsGrow() {
        // A cup: radius 20, wall 1 cell, bottom 1 cell, open at the top (y high), height 30.
        val f = field { x, y, z ->
            val rr = len(x - c, 0f, z - c); val yy = y - c
            val side = maxOf(kotlin.math.abs(rr - 20f) - 0.5f, kotlin.math.abs(yy) - 15f)
            val bottom = maxOf(kotlin.math.abs(yy + 15f) - 0.5f, rr - 20f)
            minOf(side, bottom)
        }
        assertTrue("one-cell wall to start", solidRun(f, 0, 32, 32) <= 2)
        // Big cells (100 mm over 41 cells, 2.4 mm a cell): a one-cell sheet still grows, to 3 cells,
        // since a sheet that thin comes out of the surface with spots of no thickness at all.
        val coarse = f.copyOf()
        FieldRepair.repair(coarse, g, wallMm = 1.2f, longestMm = 100f, smooth = false)
        assertTrue("one-cell wall grows: ${solidRun(coarse, 0, 32, 32)}", solidRun(coarse, 0, 32, 32) >= 3)
        // Printed 20 mm tall (0.65 mm a cell) the 1.2 mm wall needs 2 cells and more.
        val r = FieldRepair.repair(f, g, wallMm = 1.2f, heightMm = 20f, upAxis = 1, smooth = true)
        assertTrue("thin cells found: $r", r.thinCells > 0)
        assertTrue("the wall grew to at least the wall's cells: ${solidRun(f, 0, 32, 32)} vs ${r.wallCells}",
            solidRun(f, 0, 32, 32) >= kotlin.math.ceil(r.wallCells.toDouble()).toInt())
        val m = SurfaceNets.extract(f, g, 1f)
        val check = Printability.prepare(m, targetMm = PrintFix.longestForHeight(m, 20f)).report
        assertTrue("closed", check.watertight)
        assertTrue("walls of a 20 mm cup at least 1.2 mm: ${check.minWallMm}", check.minWallMm >= 1.2f)
        assertEquals("the cup's inside is outside, not a cavity", 0, r.cavities)
        assertTrue("the cup stays open inside", at(f, 32, 40, 32) < 0f && at(f, 32, 32, 32) < 0f)
    }

    @Test fun specksAreDroppedButBigPartsStay() {
        // A big ball, a second ball half its size, and a speck far away.
        val f = field { x, y, z ->
            minOf(len(x - 20f, y - c, z - c) - 12f, minOf(len(x - 46f, y - c, z - c) - 9f, len(x - 32f, y - 55f, z - 32f) - 2f))
        }
        val r = FieldRepair.repair(f, g, wallMm = 1.2f, longestMm = 100f, smooth = false)
        assertEquals("only the speck goes", 1, r.floaters)
        assertTrue("speck emptied", at(f, 32, 55, 32) < 0f)
        assertTrue("both balls stay", at(f, 20, 32, 32) > 0f && at(f, 46, 32, 32) > 0f)
        assertEquals(2, PrintFix.components(SurfaceNets.extract(f, g, 1f)).second)
    }

    @Test fun thinPlateGetsThickAndThickPlateStays() {
        // A plate 40 x 40 cells, 1 cell thick (along j).
        val thin = field { x, y, z -> maxOf(kotlin.math.abs(x - c) - 20f, maxOf(kotlin.math.abs(y - c) - 0.5f, kotlin.math.abs(z - c) - 20f)) }
        val before = (0 until g).count { at(thin, 32, it, 32) > 0f }
        // 100 mm wide plate over 41 cells: 2.4 mm a cell; asking for a 6 mm wall = 2.5 cells.
        val r = FieldRepair.repair(thin, g, wallMm = 6f, longestMm = 100f, smooth = false)
        val after = (0 until g).count { at(thin, 32, it, 32) > 0f }
        assertTrue("plate from $before to $after cells ($r)", before <= 2 && after >= 3)
        // A plate 6 cells thick is left as it is.
        val thick = field { x, y, z -> maxOf(kotlin.math.abs(x - c) - 20f, maxOf(kotlin.math.abs(y - c) - 3f, kotlin.math.abs(z - c) - 20f)) }
        val r2 = FieldRepair.repair(thick, g, wallMm = 6f, longestMm = 100f, smooth = false)
        assertEquals("thick plate untouched ($r2)", 0, r2.addedCells)
    }

    @Test fun blurKeepsTheBorderOutsideAndTheShape() {
        val f = field { x, y, z -> len(x - c, y - c, z - c) - 20f }
        FieldRepair.repair(f, g, wallMm = 1.2f, longestMm = 100f, smooth = true)
        assertTrue(at(f, 32, 32, 32) > 0f && at(f, 32, 32, 60) < 0f)
        for (i in 0 until g) assertTrue(at(f, i, 0, 0) <= 0f && at(f, 0, i, g - 1) <= 0f)
        assertTrue(Printability.prepare(SurfaceNets.extract(f, g, 1f)).report.watertight)
    }

    @Test fun fullSizeGridIsRepairedQuickly() {
        // The engines' grid: 257³. A shell with a bubble and a thin fin, at 1.2 mm on a 60 mm print.
        val n = 257
        val f = FloatArray(n * n * n)
        val h = (n / 2).toFloat()  // on a cell, so the one-cell fin has cells
        for (i in 0 until n) for (j in 0 until n) for (k in 0 until n) {
            val edge = i == 0 || j == 0 || k == 0 || i == n - 1 || j == n - 1 || k == n - 1
            val r = len(i - h, j - h, k - h)
            val shell = maxOf(r - 90f, 60f - r)
            val fin = maxOf(kotlin.math.abs(i - h) - 0.5f, maxOf(kotlin.math.abs(j - h) - 110f, kotlin.math.abs(k - h) - 30f))
            f[(i * n + j) * n + k] = if (edge) -1f else -minOf(shell, fin)
        }
        val t0 = System.nanoTime()
        val r = FieldRepair.repair(f, n, wallMm = 1.2f, heightMm = 60f, upAxis = 1)
        val s = (System.nanoTime() - t0) / 1e9
        println("FieldRepair 257³ on this machine: %.2fs, $r".format(s))
        assertEquals(1, r.cavities)
        assertTrue("fin thickened: $r", r.thinCells > 0 && r.addedCells > 0)
        assertTrue("under 20 s on a PC: $s", s < 20.0)
    }

    @Test fun distanceTransformIsExact() {
        // One source cell in the middle of an 11³ box: squared distances, capped at 255.
        val n = 11
        val box = FieldRepair.Box(intArrayOf(0, 0, 0), intArrayOf(n - 1, n - 1, n - 1), n)
        val d = ByteArray(box.size)
        box.edt(d, threads = 3) { it == (5 * n + 5) * n + 5 }
        for (i in 0 until n) for (j in 0 until n) for (k in 0 until n) {
            val want = minOf(255, (i - 5) * (i - 5) + (j - 5) * (j - 5) + (k - 5) * (k - 5))
            assertEquals("($i,$j,$k)", want, d[(i * n + j) * n + k].toInt() and 0xFF)
        }
    }
}
