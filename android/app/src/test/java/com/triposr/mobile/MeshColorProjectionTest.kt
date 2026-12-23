package com.triposr.mobile

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Painting from the picture, as Hunyuan's models get it (a front view, far camera; here the
 * camera is given, the outline search has its own test in MeshColorTest): what the
 * camera can't see takes no pixel (depth test), every vertex ends up coloured (the fill behind),
 * and the back takes the colour of the matching region at the front, not a smear.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MeshColorProjectionTest {
    private val red = floatArrayOf(0.9f, 0.1f, 0.1f)
    private val blue = floatArrayOf(0.1f, 0.2f, 0.9f)
    private val green = floatArrayOf(0.1f, 0.8f, 0.2f)

    private fun field(res: Int, r: Float, f: (Float, Float, Float) -> Float): Mesh {
        val step = 2 * r / (res - 1)
        val a = FloatArray(res * res * res)
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res) a[(i * res + j) * res + k] = f(-r + i * step, -r + j * step, -r + k * step)
        return SurfaceNets.extract(a, res, r)
    }

    private fun ball(x: Float, y: Float, z: Float, cx: Float, cy: Float, cz: Float, r: Float) =
        r - sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy) + (z - cz) * (z - cz))

    /** A front view (camera on +Z, far away) of [m] whose surface colour is [color], [size] px, object filling 85%. */
    private fun frontView(m: Mesh, size: Int, color: (Float, Float, Float) -> FloatArray): Bitmap {
        val p = m.positions
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        for (v in 0 until m.vertexCount) { x0 = minOf(x0, p[v * 3]); x1 = maxOf(x1, p[v * 3]); y0 = minOf(y0, p[v * 3 + 1]); y1 = maxOf(y1, p[v * 3 + 1]) }
        val s = 0.85f * size / maxOf(x1 - x0, y1 - y0)
        val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2
        val zbuf = FloatArray(size * size) { -Float.MAX_VALUE }
        val px = IntArray(size * size)
        val idx = m.indices
        for (t in 0 until m.triangleCount) {
            val v = IntArray(3) { idx[t * 3 + it] }
            val sx = FloatArray(3) { size / 2f + (p[v[it] * 3] - cx) * s }
            val sy = FloatArray(3) { size / 2f - (p[v[it] * 3 + 1] - cy) * s }
            val area = (sx[1] - sx[0]) * (sy[2] - sy[0]) - (sx[2] - sx[0]) * (sy[1] - sy[0])
            if (area == 0f) continue
            for (y in maxOf(0, sy.min().toInt())..minOf(size - 1, sy.max().toInt() + 1))
                for (x in maxOf(0, sx.min().toInt())..minOf(size - 1, sx.max().toInt() + 1)) {
                    val qx = x + 0.5f; val qy = y + 0.5f
                    val w0 = ((sx[1] - qx) * (sy[2] - qy) - (sx[2] - qx) * (sy[1] - qy)) / area
                    val w1 = ((sx[2] - qx) * (sy[0] - qy) - (sx[0] - qx) * (sy[2] - qy)) / area
                    val w2 = 1f - w0 - w1
                    if (w0 < 0 || w1 < 0 || w2 < 0) continue
                    val w = floatArrayOf(w0, w1, w2)
                    val q = FloatArray(3) { k -> (0..2).sumOf { (w[it] * p[v[it] * 3 + k]).toDouble() }.toFloat() }
                    if (q[2] <= zbuf[y * size + x]) continue
                    zbuf[y * size + x] = q[2]
                    val c = color(q[0], q[1], q[2])
                    px[y * size + x] = (0xFF shl 24) or ((c[0] * 255).toInt() shl 16) or ((c[1] * 255).toInt() shl 8) or (c[2] * 255).toInt()
                }
        }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun near(a: FloatArray, i: Int, c: FloatArray, tol: Float = 0.2f) = (0..2).all { abs(a[i * 3 + it] - c[it]) < tol }

    @Test fun hiddenSurfaceTakesNoPixelAndEveryVertexIsColoured() {
        // A small blue ball in front of a big red one: the camera sees blue where the small ball
        // hides the big one, but the big ball's surface behind it must not turn blue.
        val small = floatArrayOf(0f, 0f, 0.6f); val rs = 0.22f
        val m = field(96, 1.1f) { x, y, z -> maxOf(ball(x, y, z, 0f, 0f, -0.4f, 0.5f), ball(x, y, z, small[0], small[1], small[2], rs)) }
        fun onSmall(x: Float, y: Float, z: Float) = (x - small[0]) * (x - small[0]) + (y - small[1]) * (y - small[1]) + (z - small[2]) * (z - small[2]) < (rs + 0.05f) * (rs + 0.05f)
        val pic = frontView(m, 512) { x, y, z -> if (onSmall(x, y, z)) blue else red }
        val proj = MeshColor.project(m, pic, search = false, known = true)
        val col = MeshColor.paint(m, proj)
        val p = m.positions; val n = m.normals
        var hidden = 0; var hiddenBlue = 0; var hiddenSeen = 0; var frontSmall = 0; var frontSmallBlue = 0
        for (v in 0 until m.vertexCount) {
            val x = p[v * 3]; val y = p[v * 3 + 1]; val z = p[v * 3 + 2]
            // No NaN, every channel in range: the fill reached everything.
            for (k in 0..2) assertTrue("vertex $v colour ${col[v * 3 + k]}", col[v * 3 + k] in 0f..1f)
            if (onSmall(x, y, z)) {
                if (n[v * 3 + 2] > 0.6f) { frontSmall++; if (near(col, v, blue)) frontSmallBlue++ }
                continue
            }
            // The big ball's front, straight behind the small ball (in its shadow from the camera).
            if (n[v * 3 + 2] > 0.6f && x * x + y * y < (rs * 0.7f) * (rs * 0.7f)) {
                hidden++
                if (near(col, v, blue)) hiddenBlue++
                if (proj.weight(x, y, z, n[v * 3], n[v * 3 + 1], n[v * 3 + 2]) > 0f) hiddenSeen++
            }
        }
        assertTrue("found the hidden part: $hidden", hidden > 20)
        assertEquals("the depth test hides it", 0, hiddenSeen)
        assertTrue("hidden surface not painted with the occluder's blue: $hiddenBlue of $hidden", hiddenBlue < hidden * 0.05f)
        assertTrue("the small ball's face is blue: $frontSmallBlue of $frontSmall", frontSmallBlue > frontSmall * 0.95f)
    }

    @Test fun theBackTakesTheMatchingRegionsColour() {
        // A ball, left half red, right half blue, top cap green, seen from the front.
        val m = field(80, 1.1f) { x, y, z -> ball(x, y, z, 0f, 0f, 0f, 0.8f) }
        fun truth(x: Float, y: Float) = when { y > 0.45f -> green; x < 0f -> red; else -> blue }
        val pic = frontView(m, 512) { x, y, _ -> truth(x, y) }
        val col = MeshColor.paint(m, MeshColor.project(m, pic, search = false, known = true))
        val p = m.positions; val n = m.normals
        var back = 0; var ok = 0; var front = 0; var frontOk = 0
        for (v in 0 until m.vertexCount) {
            val x = p[v * 3]; val y = p[v * 3 + 1]
            if (abs(x) < 0.12f || abs(y - 0.45f) < 0.12f) continue  // the borders between regions
            val t = truth(x, y)
            if (n[v * 3 + 2] < -0.5f) { back++; if (near(col, v, t, 0.25f)) ok++ }
            if (n[v * 3 + 2] > 0.6f) { front++; if (near(col, v, t)) frontOk++ }
        }
        println("front %d/%d, back %d/%d".format(frontOk, front, ok, back))
        assertTrue("front right: $frontOk of $front", frontOk > front * 0.97f)
        assertTrue("back takes its region's colour: $ok of $back", ok > back * 0.8f)
    }

    @Test fun cubeFrontIsSeenBackAndSidesAreNot() {
        // A cube seen straight from the front: its front face is trusted fully, the back face not at
        // all (facing away), the sides edge-on not at all either; the front face takes its pixels.
        val m = field(64, 1.1f) { x, y, z -> 0.6f - maxOf(abs(x), abs(y), abs(z)) }
        val pic = frontView(m, 512) { _, _, z -> if (z > 0.55f) red else green }
        val proj = MeshColor.project(m, pic, search = false, known = true)
        val col = MeshColor.paint(m, proj)
        val p = m.positions; val n = m.normals
        var front = 0; var frontFull = 0; var frontRed = 0; var back = 0; var backSeen = 0; var side = 0; var sideSeen = 0
        for (v in 0 until m.vertexCount) {
            val x = p[v * 3]; val y = p[v * 3 + 1]; val z = p[v * 3 + 2]
            // Away from the edges, where Surface Nets rounds the corners.
            if (maxOf(abs(x), abs(y)) > 0.5f && z > 0.5f) continue
            val w = proj.weight(x, y, z, n[v * 3], n[v * 3 + 1], n[v * 3 + 2])
            when {
                n[v * 3 + 2] > 0.95f -> { front++; if (w >= 0.999f) frontFull++; if (near(col, v, red)) frontRed++ }
                n[v * 3 + 2] < -0.95f -> { back++; if (w > 0f) backSeen++ }
                abs(n[v * 3 + 2]) < 0.05f -> { side++; if (w > 0f) sideSeen++ }
            }
        }
        assertTrue("found the faces: $front $back $side", front > 50 && back > 50 && side > 50)
        assertTrue("front trusted: $frontFull of $front", frontFull > front * 0.97f)
        assertTrue("front painted red: $frontRed of $front", frontRed > front * 0.97f)
        assertEquals("back never takes a pixel", 0, backSeen)
        assertEquals("sides edge-on take no pixel", 0, sideSeen)
    }

    @Test fun theFillReachesEveryVertex() {
        // One colour all over: whatever the camera can't see is filled in from what it sees, so the
        // whole ball, back included, ends up that colour (no black or unset vertex anywhere).
        val m = field(72, 1.1f) { x, y, z -> ball(x, y, z, 0f, 0.1f, 0f, 0.7f) }
        val pic = frontView(m, 384) { _, _, _ -> green }
        val col = MeshColor.paint(m, MeshColor.project(m, pic, search = false, known = true))
        var off = 0
        for (v in 0 until m.vertexCount) if (!near(col, v, green, 0.12f)) off++
        assertEquals("vertices not filled with the ball's colour", 0, off)
    }

    @Test fun paintingADenseMeshIsQuick() {
        // About 130K triangles (the phone's models are up to ~300K): projection and painting on the
        // JVM, timed for the log. A loose bound only, CI machines vary; the phone's time is an estimate.
        val m = field(170, 1.1f) { x, y, z -> ball(x, y, z, 0f, 0f, 0f, 0.8f) }
        val pic = frontView(m, 512) { x, _, _ -> if (x < 0f) red else blue }
        val t0 = System.nanoTime()
        val proj = MeshColor.project(m, pic, search = false, known = true)
        val col = MeshColor.paint(m, proj)
        val s = (System.nanoTime() - t0) / 1e9
        println("paint %d triangles in %.2fs".format(m.triangleCount, s))
        assertEquals(m.vertexCount * 3, col.size)
        assertTrue("took ${s}s", s < 30.0)
    }
}
