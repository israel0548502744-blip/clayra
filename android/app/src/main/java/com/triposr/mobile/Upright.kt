package com.triposr.mobile

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stands a tilted result back on its base. Models that rebuild the object as the camera saw it
 * (Stable Fast 3D) tilt it by the angle the photo was taken from, so a mug shot from above comes
 * out leaning. This finds the flat face the object can rest on (the largest area lying on the
 * mesh's outer support plane, within [MAX_TILT_DEG] of straight down) and returns the rotation
 * that puts it on the floor. Works in the viewer's space: +y up.
 */
object Upright {
    const val MAX_TILT_DEG = 40f
    /** Below this tilt the result is left as it is. */
    const val MIN_TILT_DEG = 2f
    /** The base must cover at least this share of the surface. */
    const val MIN_BASE_SHARE = 0.03f
    /** When the photo's angle (CaptureTilt) matches the lean, a smaller base is enough to stand it up. */
    const val PITCH_BASE_SHARE = 0.01f

    class Result(val down: FloatArray, val tiltDeg: Float, val baseShare: Float, val rotation: FloatArray?)

    /**
     * The flattest resting face and, when the object leans on it, the 3x3 rotation (row-major) that stands it up.
     * [pitchDeg]: how far down the camera looked (null = unknown); a lean within 10 degrees of it is
     * the photo's angle, so a base of [PITCH_BASE_SHARE] is enough.
     */
    fun find(p: FloatArray, idx: IntArray, pitchDeg: Float? = null): Result? {
        val nv = p.size / 3; val nt = idx.size / 3
        if (nv < 4 || nt < 4) return null
        // Triangle unit normals, areas, and the mesh's size.
        val tn = FloatArray(nt * 3); val ta = FloatArray(nt)
        var total = 0.0
        for (t in 0 until nt) {
            val a = idx[t * 3] * 3; val b = idx[t * 3 + 1] * 3; val c = idx[t * 3 + 2] * 3
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]; val vy = p[c + 1] - p[a + 1]; val vz = p[c + 2] - p[a + 2]
            val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
            val l = sqrt(nx * nx + ny * ny + nz * nz)
            if (l > 0f) { tn[t * 3] = nx / l; tn[t * 3 + 1] = ny / l; tn[t * 3 + 2] = nz / l }
            ta[t] = l / 2f; total += l / 2f
        }
        if (total <= 0.0) return null
        // Works whichever way the faces wind: normals are made to point out (positive volume).
        var vol = 0.0
        for (t in 0 until nt) {
            val a = idx[t * 3] * 3; val b = idx[t * 3 + 1] * 3; val c = idx[t * 3 + 2] * 3
            vol += p[a] * (p[b + 1] * p[c + 2] - p[b + 2] * p[c + 1]) - p[a + 1] * (p[b] * p[c + 2] - p[b + 2] * p[c]) +
                p[a + 2] * (p[b] * p[c + 1] - p[b + 1] * p[c])
        }
        if (vol < 0) for (i in tn.indices) tn[i] = -tn[i]
        var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
        for (i in 0 until nv) for (k in 0..2) { lo = minOf(lo, p[i * 3 + k]); hi = maxOf(hi, p[i * 3 + k]) }
        val eps = (hi - lo) * 0.015f
        val minCos = cos(20.0 * PI / 180).toFloat()
        val dots = FloatArray(nv)

        /** Area of the faces that lie on the support plane facing [d] (outward normals along d). */
        fun contact(d: FloatArray, sum: FloatArray?): Double {
            var s = -Float.MAX_VALUE
            for (i in 0 until nv) { val v = p[i * 3] * d[0] + p[i * 3 + 1] * d[1] + p[i * 3 + 2] * d[2]; dots[i] = v; if (v > s) s = v }
            var area = 0.0
            for (t in 0 until nt) {
                if (tn[t * 3] * d[0] + tn[t * 3 + 1] * d[1] + tn[t * 3 + 2] * d[2] < minCos) continue
                if (dots[idx[t * 3]] < s - eps || dots[idx[t * 3 + 1]] < s - eps || dots[idx[t * 3 + 2]] < s - eps) continue
                area += ta[t]
                if (sum != null) for (k in 0..2) sum[k] += tn[t * 3 + k] * ta[t]
            }
            return area
        }

        // Candidate "down" directions: an even spread over the cap around -y.
        val maxCos = cos((MAX_TILT_DEG + 5f) * PI / 180)
        var best: FloatArray? = null; var bestArea = 0.0
        val n = 4000
        val golden = PI * (3 - sqrt(5.0))
        for (i in 0 until n) {
            val y = 1 - 2 * (i + 0.5) / n          // over the whole sphere
            if (-y < maxCos) continue              // keep those near straight down (-y)
            val r = sqrt(1 - y * y); val th = golden * i
            val d = floatArrayOf((r * cos(th)).toFloat(), y.toFloat(), (r * sin(th)).toFloat())
            val a = contact(d, null)
            if (a > bestArea) { bestArea = a; best = d }
        }
        var d = best ?: return null
        // Refine: the average normal of the resting faces, twice.
        repeat(2) {
            val sum = FloatArray(3)
            if (contact(d, sum) <= 0.0) return@repeat
            val l = sqrt(sum[0] * sum[0] + sum[1] * sum[1] + sum[2] * sum[2])
            if (l > 0f) d = floatArrayOf(sum[0] / l, sum[1] / l, sum[2] / l)
        }
        val share = (contact(d, null) / total).toFloat()
        val tilt = (acos((-d[1]).coerceIn(-1f, 1f).toDouble()) * 180 / PI).toFloat()
        val matchesPhoto = pitchDeg != null && pitchDeg >= 10f && kotlin.math.abs(tilt - pitchDeg) <= 10f
        val minShare = if (matchesPhoto) PITCH_BASE_SHARE else MIN_BASE_SHARE
        val rot = if (share >= minShare && tilt >= MIN_TILT_DEG && tilt <= MAX_TILT_DEG) rotationTo(d, floatArrayOf(0f, -1f, 0f)) else null
        return Result(d, tilt, share, rot)
    }

    /** Row-major 3x3 rotation taking unit vector [a] onto unit vector [b] (Rodrigues). */
    fun rotationTo(a: FloatArray, b: FloatArray): FloatArray {
        val kx = a[1] * b[2] - a[2] * b[1]; val ky = a[2] * b[0] - a[0] * b[2]; val kz = a[0] * b[1] - a[1] * b[0]
        val s = sqrt(kx * kx + ky * ky + kz * kz); val c = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        if (s < 1e-6f) return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val x = kx / s; val y = ky / s; val z = kz / s; val t = 1 - c
        return floatArrayOf(
            t * x * x + c, t * x * y - s * z, t * x * z + s * y,
            t * x * y + s * z, t * y * y + c, t * y * z - s * x,
            t * x * z - s * y, t * y * z + s * x, t * z * z + c)
    }

    /** [m] stood on its base when it leans (see [find]); otherwise [m] itself. Colors, UVs and texture stay. */
    fun stand(m: Mesh, pitchDeg: Float? = null): Mesh {
        val r = runCatching { find(m.positions, m.indices, pitchDeg) }.getOrNull()
        CrashLog.log(if (r == null) "Upright: no base found" else "Upright: tilt %.1f deg, base %.1f%% of surface, photo pitch %s, %s".format(
            r.tiltDeg, r.baseShare * 100, pitchDeg?.let { "%.0f".format(it) } ?: "-", if (r.rotation != null) "stood up" else "left as is"))
        val rot = r?.rotation ?: return m
        return Mesh(apply(rot, m.positions), apply(rot, m.normals), m.colors, m.indices).withTextureOf(m)
            .also { it.sizeMm = m.sizeMm; it.plan = m.plan }
    }

    /** [v] (xyz interleaved) turned by row-major [m]. */
    fun apply(m: FloatArray, v: FloatArray): FloatArray {
        val out = FloatArray(v.size)
        for (i in 0 until v.size / 3) {
            val x = v[i * 3]; val y = v[i * 3 + 1]; val z = v[i * 3 + 2]
            out[i * 3] = m[0] * x + m[1] * y + m[2] * z
            out[i * 3 + 1] = m[3] * x + m[4] * y + m[5] * z
            out[i * 3 + 2] = m[6] * x + m[7] * y + m[8] * z
        }
        return out
    }
}
