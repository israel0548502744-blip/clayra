package com.triposr.mobile

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.min
import kotlin.math.sqrt

/**
 * "Stand on a face" (the idea of PrusaSlicer's Place on face; quality report ב8): every face of the
 * model's convex hull is a way it can rest on the bed. Hull faces on the same plane are merged; each
 * plane is scored by the area it rests on and by whether the centre of mass falls inside that area
 * (and how far inside). The best 2-3 are offered, each with the rotation that puts it down.
 * Works in the viewer's space: +y up, so "down" is -y.
 */
object PlaceOnFace {
    class Stand(
        /** Outward normal of the resting face, in the model's current orientation. */
        val down: FloatArray,
        /** Resting area over the hull's whole area. */
        val areaShare: Float,
        /** The centre of mass falls inside the resting area. */
        val stable: Boolean,
        /** How far inside (over the model's size); negative outside. */
        val margin: Float,
        /** How far it is from the way the model stands now. */
        val tiltDeg: Float,
        val score: Float,
        /** Row-major 3x3 rotation that puts [down] at -y. */
        val rotation: FloatArray,
    )

    /**
     * Up to [count] stable ways to stand [p]/[idx], best first. [pitchDeg]: how far down the camera
     * looked (CaptureTilt); a model made from such a photo leans by about that much, so a face that
     * far from the current down is preferred.
     */
    fun stands(p: FloatArray, idx: IntArray, count: Int = 3, pitchDeg: Float? = null, maxPoints: Int = 20_000): List<Stand> {
        val hull = hull(p, maxPoints)
        if (hull.isEmpty()) return emptyList()
        val com = centreOfMass(p, idx)
        val (lo, hi) = PrintFix.bounds(p)
        val size = (0..2).maxOf { hi[it] - lo[it] }.coerceAtLeast(1e-6f)
        val nt = hull.size / 3
        // Hull faces: normal, offset, area.
        val n = DoubleArray(nt * 3); val off = DoubleArray(nt); val area = DoubleArray(nt)
        var total = 0.0
        for (t in 0 until nt) {
            val a = hull[t * 3] * 3; val b = hull[t * 3 + 1] * 3; val c = hull[t * 3 + 2] * 3
            val ux = (p[b] - p[a]).toDouble(); val uy = (p[b + 1] - p[a + 1]).toDouble(); val uz = (p[b + 2] - p[a + 2]).toDouble()
            val vx = (p[c] - p[a]).toDouble(); val vy = (p[c + 1] - p[a + 1]).toDouble(); val vz = (p[c + 2] - p[a + 2]).toDouble()
            val x = uy * vz - uz * vy; val y = uz * vx - ux * vz; val z = ux * vy - uy * vx
            val l = sqrt(x * x + y * y + z * z)
            area[t] = l / 2; total += l / 2
            if (l > 0) { n[t * 3] = x / l; n[t * 3 + 1] = y / l; n[t * 3 + 2] = z / l }
            off[t] = n[t * 3] * p[a] + n[t * 3 + 1] * p[a + 1] + n[t * 3 + 2] * p[a + 2]
        }
        if (total <= 0) return emptyList()
        // Merge faces on the same plane (normals within 3 degrees, planes within 0.5% of the size).
        val cosTol = kotlin.math.cos(3.0 * PI / 180)
        val planeTol = 0.005 * size
        val order = (0 until nt).sortedByDescending { area[it] }
        val group = IntArray(nt) { -1 }
        val groups = ArrayList<IntArray>()
        for (t in order) {
            if (group[t] >= 0 || area[t] <= 0) continue
            val members = IntList(); members.add(t); group[t] = groups.size
            for (u in order) {
                if (group[u] >= 0 || area[u] <= 0) continue
                val dot = n[t * 3] * n[u * 3] + n[t * 3 + 1] * n[u * 3 + 1] + n[t * 3 + 2] * n[u * 3 + 2]
                if (dot >= cosTol && abs(off[u] - off[t]) <= planeTol) { group[u] = groups.size; members.add(u) }
            }
            groups += members.toArray()
        }
        val out = ArrayList<Stand>()
        for (g in groups) {
            // The plane: area-weighted normal of its faces.
            val d = DoubleArray(3); var ar = 0.0
            for (t in g) { for (k in 0..2) d[k] += n[t * 3 + k] * area[t]; ar += area[t] }
            val dl = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]); if (dl <= 0) continue
            for (k in 0..2) d[k] /= dl
            // The resting area: the 2D hull of the plane's corners, and the centre of mass seen on it.
            val (u, w) = basis(d)
            val pts = ArrayList<DoubleArray>()
            for (t in g) for (e in 0..2) {
                val v = hull[t * 3 + e] * 3
                pts += doubleArrayOf(p[v] * u[0] + p[v + 1] * u[1] + p[v + 2] * u[2], p[v] * w[0] + p[v + 1] * w[1] + p[v + 2] * w[2])
            }
            val poly = hull2d(pts)
            if (poly.size < 3) continue
            val polyArea = polygonArea(poly)
            val cx = com[0] * u[0] + com[1] * u[1] + com[2] * u[2]; val cy = com[0] * w[0] + com[1] * w[1] + com[2] * w[2]
            val margin = (insideMargin(poly, cx, cy) / size).toFloat()
            val stable = margin > 0f
            val share = (polyArea / total).toFloat()
            val down = floatArrayOf(d[0].toFloat(), d[1].toFloat(), d[2].toFloat())
            val tilt = (acos((-down[1]).coerceIn(-1f, 1f).toDouble()) * 180 / PI).toFloat()
            var score = share * (if (stable) 1f + 4f * margin else 0.05f)
            if (tilt < 2f) score *= 1.2f                                   // how it stands now, when as good
            if (pitchDeg != null && pitchDeg >= 10f && abs(tilt - pitchDeg) <= 10f) score *= 1.5f
            out += Stand(down, share, stable, margin, tilt, score, Upright.rotationTo(down, floatArrayOf(0f, -1f, 0f)))
        }
        return out.filter { it.stable && it.areaShare >= 0.005f }.sortedByDescending { it.score }.take(count)
    }

    /** [p] turned by [s] and set down so its lowest point is where it was. */
    fun apply(p: FloatArray, s: Stand): FloatArray {
        val lowBefore = (0 until p.size / 3).minOf { p[it * 3 + 1] }
        val r = Upright.apply(s.rotation, p)
        val lowAfter = (0 until r.size / 3).minOf { r[it * 3 + 1] }
        for (v in 0 until r.size / 3) r[v * 3 + 1] += lowBefore - lowAfter
        return r
    }

    /** Volume centroid of a closed mesh; the surface's area centroid when it encloses (almost) nothing. */
    fun centreOfMass(p: FloatArray, idx: IntArray): DoubleArray {
        var vol = 0.0; val c = DoubleArray(3)
        var area = 0.0; val ca = DoubleArray(3)
        for (t in 0 until idx.size / 3) {
            val a = idx[t * 3] * 3; val b = idx[t * 3 + 1] * 3; val cc = idx[t * 3 + 2] * 3
            val v = (p[a].toDouble() * (p[b + 1] * p[cc + 2] - p[b + 2] * p[cc + 1]) -
                p[a + 1] * (p[b] * p[cc + 2] - p[b + 2] * p[cc]) + p[a + 2] * (p[b] * p[cc + 1] - p[b + 1] * p[cc])) / 6.0
            vol += v
            for (k in 0..2) c[k] += v * (p[a + k] + p[b + k] + p[cc + k]) / 4.0
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[cc] - p[a]; val vy = p[cc + 1] - p[a + 1]; val vz = p[cc + 2] - p[a + 2]
            val x = uy * vz - uz * vy; val y = uz * vx - ux * vz; val z = ux * vy - uy * vx
            val ar = sqrt((x * x + y * y + z * z).toDouble()) / 2
            area += ar
            for (k in 0..2) ca[k] += ar * (p[a + k] + p[b + k] + p[cc + k]) / 3.0
        }
        val (lo, hi) = PrintFix.bounds(p)
        val size = (0..2).maxOf { (hi[it] - lo[it]).toDouble() }
        return if (abs(vol) > 1e-4 * size * size * size) DoubleArray(3) { c[it] / vol }
        else if (area > 0) DoubleArray(3) { ca[it] / area } else DoubleArray(3) { ((lo[it] + hi[it]) / 2).toDouble() }
    }

    // ------------------------------------------------------------------ convex hull (quickhull)

    private class Face(val a: Int, val b: Int, val c: Int, val nx: Double, val ny: Double, val nz: Double, val d: Double) {
        var alive = true
        var outside: IntList? = null
        var mark = 0
        fun dist(p: FloatArray, v: Int) = nx * p[v * 3] + ny * p[v * 3 + 1] + nz * p[v * 3 + 2] - d
    }

    /**
     * Triangles (vertex numbers of [p]) of the convex hull of [p], outward, using at most [maxPoints]
     * of its points (evenly spread); empty when the points are flat or too few.
     */
    fun hull(p: FloatArray, maxPoints: Int = 20_000): IntArray {
        val nv = p.size / 3
        if (nv < 4) return IntArray(0)
        val pts: IntArray = if (nv <= maxPoints) IntArray(nv) { it } else {
            val step = nv / maxPoints.toDouble(); IntArray(maxPoints) { (it * step).toInt() }
        }
        val (lo, hi) = PrintFix.bounds(p)
        val size = (0..2).maxOf { hi[it] - lo[it] }.toDouble()
        if (size <= 0) return IntArray(0)
        val eps = 1e-6 * size
        fun x(v: Int, k: Int) = p[v * 3 + k].toDouble()
        // Start: the two farthest of the extreme points, the farthest from their line, the farthest from that plane.
        val ext = IntArray(6)
        for (k in 0..2) {
            var mn = pts[0]; var mx = pts[0]
            for (v in pts) { if (x(v, k) < x(mn, k)) mn = v; if (x(v, k) > x(mx, k)) mx = v }
            ext[k * 2] = mn; ext[k * 2 + 1] = mx
        }
        fun d2(a: Int, b: Int) = (0..2).sumOf { (x(a, it) - x(b, it)).let { d -> d * d } }
        var i0 = ext[0]; var i1 = ext[1]
        for (a in ext) for (b in ext) if (d2(a, b) > d2(i0, i1)) { i0 = a; i1 = b }
        if (d2(i0, i1) <= eps * eps) return IntArray(0)
        fun lineDist(v: Int): Double {
            val ux = x(i1, 0) - x(i0, 0); val uy = x(i1, 1) - x(i0, 1); val uz = x(i1, 2) - x(i0, 2)
            val wx = x(v, 0) - x(i0, 0); val wy = x(v, 1) - x(i0, 1); val wz = x(v, 2) - x(i0, 2)
            val cx = uy * wz - uz * wy; val cy = uz * wx - ux * wz; val cz = ux * wy - uy * wx
            return cx * cx + cy * cy + cz * cz
        }
        var i2 = pts.maxBy { lineDist(it) }
        if (lineDist(i2) <= eps * eps * d2(i0, i1)) return IntArray(0)
        fun face(a: Int, b: Int, c: Int): Face {
            val ux = x(b, 0) - x(a, 0); val uy = x(b, 1) - x(a, 1); val uz = x(b, 2) - x(a, 2)
            val vx = x(c, 0) - x(a, 0); val vy = x(c, 1) - x(a, 1); val vz = x(c, 2) - x(a, 2)
            var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
            val l = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-300)
            nx /= l; ny /= l; nz /= l
            return Face(a, b, c, nx, ny, nz, nx * x(a, 0) + ny * x(a, 1) + nz * x(a, 2))
        }
        val base = face(i0, i1, i2)
        var i3 = pts.maxBy { abs(base.dist(p, it)) }
        if (abs(base.dist(p, i3)) <= eps) return IntArray(0)
        // Wound so the fourth point is behind every face.
        if (base.dist(p, i3) > 0) { val t = i1; i1 = i2; i2 = t }
        val faces = ArrayList<Face>()
        val edges = HashMap<Long, Face>()
        fun key(a: Int, b: Int) = (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)
        fun add(f: Face): Face { faces += f; edges[key(f.a, f.b)] = f; edges[key(f.b, f.c)] = f; edges[key(f.c, f.a)] = f; return f }
        val start = listOf(add(face(i0, i1, i2)), add(face(i0, i3, i1)), add(face(i1, i3, i2)), add(face(i2, i3, i0)))
        val pending = ArrayDeque<Face>()
        fun assign(v: Int, candidates: List<Face>) {
            for (f in candidates) if (f.dist(p, v) > eps) {
                (f.outside ?: IntList().also { f.outside = it }).add(v)
                return
            }
        }
        for (v in pts) if (v != i0 && v != i1 && v != i2 && v != i3) assign(v, start)
        for (f in start) if (f.outside != null) pending += f
        var mark = 0
        var rounds = 0
        while (pending.isNotEmpty() && rounds < 4 * pts.size + 100) {
            rounds++
            val f = pending.removeFirst()
            val out = f.outside
            if (!f.alive || out == null || out.size == 0) continue
            val list = out.toArray()
            val eye = list.maxBy { f.dist(p, it) }
            // Faces the eye sees, reached across edges from f; the horizon is where they stop.
            mark++
            val visible = ArrayList<Face>(); val horizon = ArrayList<IntArray>()
            f.mark = mark; visible += f
            var q = 0
            while (q < visible.size) {
                val vf = visible[q++]
                for ((a, b) in listOf(vf.a to vf.b, vf.b to vf.c, vf.c to vf.a)) {
                    val nb = edges[key(b, a)]
                    if (nb == null || !nb.alive) { horizon += intArrayOf(a, b); continue }
                    if (nb.mark == mark) continue
                    if (nb.dist(p, eye) > eps) { nb.mark = mark; visible += nb } else horizon += intArrayOf(a, b)
                }
            }
            // Horizon edges of faces found visible later were added too early: keep only real ones.
            val real = horizon.filter { (a, b) -> edges[key(b, a)]?.let { it.mark != mark || !it.alive } ?: true }
            val orphans = IntList()
            for (vf in visible) {
                vf.alive = false
                vf.outside?.let { o -> val arr = o.toArray(); for (v in arr) if (v != eye) orphans.add(v) }
                vf.outside = null
                for ((a, b) in listOf(vf.a to vf.b, vf.b to vf.c, vf.c to vf.a)) if (edges[key(a, b)] === vf) edges.remove(key(a, b))
            }
            val made = real.map { (a, b) -> add(face(a, b, eye)) }
            for (v in orphans.toArray()) assign(v, made)
            for (nf in made) if (nf.outside != null) pending += nf
        }
        val tri = IntList()
        for (f in faces) if (f.alive) { tri.add(f.a); tri.add(f.b); tri.add(f.c) }
        return tri.toArray()
    }

    // ------------------------------------------------------------------ 2D helpers

    private fun basis(d: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val ref = if (abs(d[1]) < 0.9) doubleArrayOf(0.0, 1.0, 0.0) else doubleArrayOf(1.0, 0.0, 0.0)
        val u = doubleArrayOf(d[1] * ref[2] - d[2] * ref[1], d[2] * ref[0] - d[0] * ref[2], d[0] * ref[1] - d[1] * ref[0])
        val ul = sqrt(u[0] * u[0] + u[1] * u[1] + u[2] * u[2]); for (k in 0..2) u[k] /= ul
        val w = doubleArrayOf(d[1] * u[2] - d[2] * u[1], d[2] * u[0] - d[0] * u[2], d[0] * u[1] - d[1] * u[0])
        return u to w
    }

    /** Counter-clockwise convex hull of 2D points (Andrew's monotone chain). */
    internal fun hull2d(points: List<DoubleArray>): List<DoubleArray> {
        val s = points.sortedWith(compareBy<DoubleArray> { it[0] }.thenBy { it[1] })
        if (s.size < 3) return s
        fun cross(o: DoubleArray, a: DoubleArray, b: DoubleArray) = (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val h = ArrayList<DoubleArray>()
        for (pt in s) { while (h.size >= 2 && cross(h[h.size - 2], h[h.size - 1], pt) <= 0) h.removeAt(h.size - 1); h += pt }
        val lower = h.size + 1
        for (pt in s.asReversed().drop(1)) { while (h.size >= lower && cross(h[h.size - 2], h[h.size - 1], pt) <= 0) h.removeAt(h.size - 1); h += pt }
        h.removeAt(h.size - 1)
        return h
    }

    internal fun polygonArea(poly: List<DoubleArray>): Double {
        var a = 0.0
        for (i in poly.indices) { val p = poly[i]; val q = poly[(i + 1) % poly.size]; a += p[0] * q[1] - q[0] * p[1] }
        return abs(a) / 2
    }

    /** Distance from (x, y) to the edge of the convex counter-clockwise [poly]: positive inside, negative outside. */
    internal fun insideMargin(poly: List<DoubleArray>, x: Double, y: Double): Double {
        var m = Double.MAX_VALUE
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[(i + 1) % poly.size]
            val ex = b[0] - a[0]; val ey = b[1] - a[1]
            val l = sqrt(ex * ex + ey * ey); if (l <= 0) continue
            m = min(m, (ex * (y - a[1]) - ey * (x - a[0])) / l)    // left of the edge = inside
        }
        return if (m == Double.MAX_VALUE) -1.0 else m
    }

}
