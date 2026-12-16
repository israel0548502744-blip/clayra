package com.triposr.mobile

import android.graphics.Bitmap
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A small software renderer for project cards: the model seen from the front-right and a little
 * above, lit like clay, on a transparent background. Runs on the CPU (no GL context needed), so
 * it works while saving and for projects saved before cards showed the model.
 */
object MeshRender {
    private const val CLAY_R = 0.86f; private const val CLAY_G = 0.87f; private const val CLAY_B = 0.92f

    /** [colors]: use the model's own colors; false = clay. Rendered at twice [size], then smoothed down. */
    fun render(mesh: Mesh, size: Int = 320, colors: Boolean = true): Bitmap {
        val n = size * 2
        val pos = mesh.positions; val nor = mesh.normals; val col = mesh.colors
        val vc = mesh.vertexCount
        if (vc == 0) return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        // Turn the model: 35° around the vertical axis, then tilt it towards the camera by 22°.
        val yaw = Math.toRadians(-35.0); val pitch = Math.toRadians(22.0)
        val cy = cos(yaw).toFloat(); val sy = sin(yaw).toFloat(); val cp = cos(pitch).toFloat(); val sp = sin(pitch).toFloat()
        val sx = FloatArray(vc); val syv = FloatArray(vc); val sz = FloatArray(vc)
        val nz = FloatArray(vc * 3)
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (v in 0 until vc) {
            fun turn(x: Float, y: Float, z: Float, out: (Float, Float, Float) -> Unit) {
                val x1 = x * cy + z * sy; val z1 = -x * sy + z * cy
                val y2 = y * cp - z1 * sp; val z2 = y * sp + z1 * cp
                out(x1, y2, z2)
            }
            turn(pos[v * 3], pos[v * 3 + 1], pos[v * 3 + 2]) { x, y, z ->
                sx[v] = x; syv[v] = y; sz[v] = z
                minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
            }
            if (nor.size >= vc * 3) turn(nor[v * 3], nor[v * 3 + 1], nor[v * 3 + 2]) { x, y, z ->
                nz[v * 3] = x; nz[v * 3 + 1] = y; nz[v * 3 + 2] = z
            }
        }
        // Fit with a margin, centred.
        val span = max(maxX - minX, maxY - minY).coerceAtLeast(1e-6f)
        val scale = n * 0.84f / span
        val ox = n / 2f - (minX + maxX) / 2f * scale; val oy = n / 2f + (minY + maxY) / 2f * scale
        for (v in 0 until vc) { sx[v] = sx[v] * scale + ox; syv[v] = oy - syv[v] * scale }

        val depth = FloatArray(n * n) { -Float.MAX_VALUE }
        val px = IntArray(n * n)
        val useColors = colors && col.size >= vc * 3 && hasColor(col)
        // Key light from the front-left-top, a soft fill, and a rim from behind for the outline.
        val lx = -0.45f; val ly = 0.65f; val lz = 0.62f
        val idx = mesh.indices
        for (t in 0 until idx.size / 3) {
            val a = idx[t * 3]; val b = idx[t * 3 + 1]; val c = idx[t * 3 + 2]
            val ax = sx[a]; val ay = syv[a]; val bx = sx[b]; val by = syv[b]; val cx = sx[c]; val cyy = syv[c]
            val area = (bx - ax) * (cyy - ay) - (by - ay) * (cx - ax)
            if (area == 0f) continue
            val x0 = max(0, min(ax, min(bx, cx)).toInt()); val x1 = min(n - 1, max(ax, max(bx, cx)).toInt() + 1)
            val y0 = max(0, min(ay, min(by, cyy)).toInt()); val y1 = min(n - 1, max(ay, max(by, cyy)).toInt() + 1)
            if (x0 > x1 || y0 > y1) continue
            for (y in y0..y1) {
                val fy = y + 0.5f
                for (x in x0..x1) {
                    val fx = x + 0.5f
                    val w0 = ((bx - fx) * (cyy - fy) - (by - fy) * (cx - fx)) / area
                    val w1 = ((cx - fx) * (ay - fy) - (cyy - fy) * (ax - fx)) / area
                    val w2 = 1f - w0 - w1
                    if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                    val z = w0 * sz[a] + w1 * sz[b] + w2 * sz[c]
                    val i = y * n + x
                    if (z <= depth[i]) continue
                    depth[i] = z
                    var nx = w0 * nz[a * 3] + w1 * nz[b * 3] + w2 * nz[c * 3]
                    var ny = w0 * nz[a * 3 + 1] + w1 * nz[b * 3 + 1] + w2 * nz[c * 3 + 1]
                    var nzz = w0 * nz[a * 3 + 2] + w1 * nz[b * 3 + 2] + w2 * nz[c * 3 + 2]
                    val len = sqrt(nx * nx + ny * ny + nzz * nzz)
                    if (len > 1e-6f) { nx /= len; ny /= len; nzz /= len } else { nx = 0f; ny = 0f; nzz = 1f }
                    if (nzz < 0f) { nx = -nx; ny = -ny; nzz = -nzz }  // inside walls seen through holes
                    val key = max(0f, nx * lx + ny * ly + nzz * lz)
                    val rim = (1f - nzz).let { it * it } * 0.35f
                    val shade = (0.34f + 0.72f * key + rim).coerceAtMost(1.15f)
                    val r: Float; val g: Float; val bl: Float
                    if (useColors) {
                        r = w0 * col[a * 3] + w1 * col[b * 3] + w2 * col[c * 3]
                        g = w0 * col[a * 3 + 1] + w1 * col[b * 3 + 1] + w2 * col[c * 3 + 1]
                        bl = w0 * col[a * 3 + 2] + w1 * col[b * 3 + 2] + w2 * col[c * 3 + 2]
                    } else { r = CLAY_R; g = CLAY_G; bl = CLAY_B }
                    px[i] = (0xFF shl 24) or (ch(r * shade) shl 16) or (ch(g * shade) shl 8) or ch(bl * shade)
                }
            }
        }
        val big = Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
        return Bitmap.createScaledBitmap(big, size, size, true).also { if (it !== big) big.recycle() }
    }

    private fun ch(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

    /** Plain grey or all-white colors mean "no color": the clay look reads better. */
    private fun hasColor(c: FloatArray): Boolean {
        val step = max(1, c.size / 3 / 2000)
        var v = 0
        while (v < c.size / 3) {
            val r = c[v * 3]; val g = c[v * 3 + 1]; val b = c[v * 3 + 2]
            if (max(r, max(g, b)) - min(r, min(g, b)) > 0.08f) return true
            v += step
        }
        return false
    }
}
