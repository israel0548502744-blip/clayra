package com.triposr.mobile

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Cutting a print model into parts a printer can make: a plane cut with both halves closed again
 * (flat caps, holes and several pieces included), dowel pins with matching holes on the cut face,
 * splitting a model of separate bodies, laying the parts out on the plate, and writing them as one
 * 3MF of several objects or each as its own STL. Works in print space (millimetres, Z up, from
 * [Printability.prepare]). Pure Kotlin, JVM-tested (PartsTest).
 */
object Parts {
    /** Gap between pin and hole, per side (a loose push fit on FDM printers). */
    const val TOLERANCE_MM = 0.2f
    /** Material kept around and below every hole. */
    const val WALL_MM = 1.2f
    /** Pins are this much shorter than the two holes together, so they never hold the halves apart. */
    const val PIN_SHORT_MM = 0.6f
    private const val SIDES = 24

    /** Points p with n · p = d (n unit length). "Below" is n · p < d. */
    class Plane(val nx: Double, val ny: Double, val nz: Double, val d: Double) {
        fun dist(x: Float, y: Float, z: Float): Double = nx * x + ny * y + nz * z - d
        fun at(d2: Double) = Plane(nx, ny, nz, d2)
    }

    /**
     * The plane's normal: [axis] 0 = X, 1 = Y, 2 = Z (a level cut), tilted by [tiltDeg] towards the
     * direction [turnDeg] around that axis.
     */
    fun normal(axis: Int, tiltDeg: Float, turnDeg: Float): DoubleArray {
        val base = DoubleArray(3).also { it[axis.coerceIn(0, 2)] = 1.0 }
        val (u, v) = basis(base)
        val t = tiltDeg * PI / 180; val r = turnDeg * PI / 180
        return DoubleArray(3) { base[it] * cos(t) + sin(t) * (u[it] * cos(r) + v[it] * sin(r)) }.let(::unit)
    }

    /** Lowest and highest n · p over the mesh (where a plane with this normal can cut). */
    fun range(m: Mesh, n: DoubleArray): DoubleArray {
        var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
        val p = m.positions
        for (v in 0 until m.vertexCount) {
            val s = n[0] * p[v * 3] + n[1] * p[v * 3 + 1] + n[2] * p[v * 3 + 2]
            lo = min(lo, s); hi = max(hi, s)
        }
        return doubleArrayOf(lo, hi)
    }

    /** A plane with normal [n] at [fraction] (0..1) of the mesh's extent along it. */
    fun planeAt(m: Mesh, n: DoubleArray, fraction: Float): Plane {
        val r = range(m, n)
        return Plane(n[0], n[1], n[2], r[0] + (r[1] - r[0]) * fraction.coerceIn(0.01f, 0.99f))
    }

    /** A dowel: its centre on the cut plane, how thick it is, and how deep its hole goes into each half. */
    class Pin(val x: Float, val y: Float, val z: Float, val radius: Float, val holeRadius: Float, val depth: Float) {
        /** The printed pin: both holes, less [PIN_SHORT_MM]. */
        val length: Float get() = depth * 2 - PIN_SHORT_MM
    }

    class Cut(
        val below: Mesh, val above: Mesh, val pins: List<Pin>,
        /** Closed outlines on the cut face (a ring gives 2: its outside and its hole). */
        val loops: Int,
        /** Separate filled areas on the cut face (cutting both legs of a figure gives 2). */
        val regions: Int,
        /** Every edge of both halves is shared by exactly two triangles. */
        val watertight: Boolean,
        /** Areas too thin for a pin, or pins dropped because the part was too shallow. */
        val pinsSkipped: Int,
        /** Pin radius picked for this cut (0 without pins). */
        val pinRadius: Float,
        /** Normal of the plane (the below half's cap faces along it). */
        val normal: DoubleArray,
        /** Seconds per step, for the diagnostics log. */
        val timing: String = "",
    )

    private fun key(a: Int, b: Int) = (min(a, b).toLong() shl 32) or max(a, b).toLong()
    private fun unit(a: DoubleArray): DoubleArray { val l = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]); return DoubleArray(3) { a[it] / l } }
    private fun crossV(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    /** Two unit vectors u, v with u × v = [n]. */
    private fun basis(n: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val helper = if (abs(n[0]) < 0.9) doubleArrayOf(1.0, 0.0, 0.0) else doubleArrayOf(0.0, 1.0, 0.0)
        val u = unit(crossV(helper, n))
        return u to crossV(n, u)
    }

    /**
     * Cuts [src] (print space, closed) by [plane]. [pins]: 0 = none, 1..3 per cut area, -1 = automatic
     * (two where the area is large, else one). The halves keep their place in print space; [layout]
     * turns each cut face down onto the plate.
     */
    fun cut(src: Mesh, plane: Plane, pins: Int = -1, tolerance: Float = TOLERANCE_MM): Cut {
        val p = src.positions; val tris = src.indices; val nv = src.vertexCount
        val n = doubleArrayOf(plane.nx, plane.ny, plane.nz)
        val clock = StringBuilder()
        var t0 = System.nanoTime()
        fun lap(name: String) { val t = System.nanoTime(); clock.append(name).append('=').append("%.2f".format(java.util.Locale.US, (t - t0) / 1e9)).append("s "); t0 = t }
        var ext = 0.0
        run {
            val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
            for (v in 0 until nv) for (c in 0..2) { lo[c] = min(lo[c], p[v * 3 + c]); hi[c] = max(hi[c], p[v * 3 + c]) }
            for (c in 0..2) ext = max(ext, (hi[c] - lo[c]).toDouble())
        }
        // Keep the plane a little off every vertex (moved by a few micrometres at most), so each cut point
        // comes from one edge and stays apart from the corners a slicer would merge it with.
        lap("bounds")
        val raw = DoubleArray(nv) { v -> plane.dist(p[v * 3], p[v * 3 + 1], p[v * 3 + 2]) }
        val tol = 1e-3
        var shift = 0.0
        for (k in 0 until 41) {
            val sh = tol * 2.5 * ((k + 1) / 2) * (if (k % 2 == 0) 1 else -1)
            if (raw.none { abs(it - sh) < tol }) { shift = sh; break }
        }
        val s = DoubleArray(nv) { v -> (raw[v] - shift).let { if (it == 0.0) -1e-9 else it } }
        val dCut = plane.d + shift
        val xPos = FloatList(); val xCol = FloatList()
        val crossing = HashMap<Long, Int>()
        // Cut points closer than a slicer's merge distance become one (their sliver triangles drop out).
        val spot = HashMap<Triple<Long, Long, Long>, Int>()
        val col = src.colors
        fun at(a0: Int, b0: Int): Int = crossing.getOrPut(key(a0, b0)) {
            val a = min(a0, b0); val b = max(a0, b0)
            val t = (s[a] / (s[a] - s[b])).coerceIn(0.0, 1.0)
            val q = DoubleArray(3) { c -> p[a * 3 + c] + t * (p[b * 3 + c] - p[a * 3 + c]) }
            val off = n[0] * q[0] + n[1] * q[1] + n[2] * q[2] - dCut  // onto the plane exactly
            val f = FloatArray(3) { c -> (q[c] - off * n[c]).toFloat() }
            spot.getOrPut(Triple(Math.round(f[0] * 1e4), Math.round(f[1] * 1e4), Math.round(f[2] * 1e4))) {
                for (c in 0..2) xPos.add(f[c])
                for (c in 0..2) xCol.add(if (col.size >= nv * 3) (col[a * 3 + c] + t * (col[b * 3 + c] - col[a * 3 + c])).toFloat() else 0.7f)
                nv + spot.size
            }
        }
        fun half(up: Boolean): IntArray {
            val out = IntList(tris.size / 2 + 64)
            fun inside(v: Int) = (s[v] > 0) == up
            fun tri(a: Int, b: Int, c: Int) { if (a != b && b != c && a != c) { out.add(a); out.add(b); out.add(c) } }
            for (t in 0 until tris.size / 3) {
                val a0 = tris[t * 3]; val b0 = tris[t * 3 + 1]; val c0 = tris[t * 3 + 2]
                val k = (if (inside(a0)) 1 else 0) + (if (inside(b0)) 1 else 0) + (if (inside(c0)) 1 else 0)
                when (k) {
                    3 -> { out.add(a0); out.add(b0); out.add(c0) }
                    1 -> {  // the vertex inside first, winding kept
                        val (a, b, c) = if (inside(a0)) Triple(a0, b0, c0) else if (inside(b0)) Triple(b0, c0, a0) else Triple(c0, a0, b0)
                        tri(a, at(a, b), at(c, a))
                    }
                    2 -> {  // the vertex outside last
                        val (a, b, c) = if (!inside(c0)) Triple(a0, b0, c0) else if (!inside(a0)) Triple(b0, c0, a0) else Triple(c0, a0, b0)
                        val bc = at(b, c); val ca = at(c, a)
                        tri(a, b, bc); tri(a, bc, ca)
                    }
                }
            }
            return out.toArray()
        }
        val lowT = half(false); val highT = half(true)
        lap("split")
        val cutPos = xPos.toArray(); val cutCol = xCol.toArray()
        fun pos(v: Int, c: Int) = if (v < nv) p[v * 3 + c] else cutPos[(v - nv) * 3 + c]

        val (u, v0) = basis(n)
        val o = DoubleArray(3) { n[it] * dCut }
        // The cut face of the lower half, seen along +n (outer outlines counter-clockwise).
        val lowLoops = capLoops(lowT, nv)
        val lowPts = lowLoops.flatMap { it.asList() }.distinct()
        val ptIndex = HashMap<Int, Int>(lowPts.size * 2)
        val xs = DoubleArray(lowPts.size); val ys = DoubleArray(lowPts.size)
        for ((i, g) in lowPts.withIndex()) {
            ptIndex[g] = i
            val dx = pos(g, 0) - o[0]; val dy = pos(g, 1) - o[1]; val dz = pos(g, 2) - o[2]
            xs[i] = dx * u[0] + dy * u[1] + dz * u[2]; ys[i] = dx * v0[0] + dy * v0[1] + dz * v0[2]
        }
        val loops2 = lowLoops.map { l -> IntArray(l.size) { ptIndex[l[it]]!! } }
        val regions = Cap2D.regions(xs, ys, loops2)
        lap("outline")

        // Pins: where the face is thick enough, as deep as both halves allow.
        val chosen = ArrayList<Pin>()
        // Every point seen along n (u, v), to skip far triangles when measuring how deep a hole can go.
        val total = nv + cutPos.size / 3
        val pu = FloatArray(if (pins != 0) total else 0); val pv = FloatArray(pu.size)
        for (k in pu.indices) {
            val x = pos(k, 0); val y = pos(k, 1); val z = pos(k, 2)
            pu[k] = (x * u[0] + y * u[1] + z * u[2]).toFloat(); pv[k] = (x * v0[0] + y * v0[1] + z * v0[2]).toFloat()
        }
        var skipped = 0
        var radius = 0f
        if (pins != 0 && regions.isNotEmpty()) {
            val clear = regions.map { r -> clearance(xs, ys, listOf(loops2[r.outer]) + r.holes.map { loops2[it] }) }
            val best = clear.maxOf { it.best }
            radius = (floor(best * 0.25 * 4) / 4).toFloat().coerceIn(1.5f, 3f)
            val holeR = radius + tolerance
            val need = (holeR + WALL_MM).toDouble()
            val desired = (radius * 2 * 1.6f).coerceIn(5f, 12f)
            for (c in clear) {
                if (c.best < need) { skipped++; continue }
                val want = if (pins < 0) 2 else pins.coerceIn(1, 3)
                val spacing = max(2 * need, if (pins < 0) 12.0 else 0.0)
                val picked = ArrayList<Int>()
                val tried = HashSet<Int>()
                var attempts = 0
                while (picked.size < want && attempts++ < 40) {
                    // Farthest from the pins already placed (first: the thickest spot), among spots with room.
                    var bi = -1; var bs = -1.0
                    for (i in c.x.indices) {
                        if (c.d[i] < need || i in tried) continue
                        val far = if (picked.isEmpty()) c.d[i] else picked.minOf { j -> hypot(c.x[i] - c.x[j], c.y[i] - c.y[j]) }
                        if (picked.isNotEmpty() && far < spacing) continue
                        if (far > bs) { bs = far; bi = i }
                    }
                    if (bi < 0) break
                    tried += bi
                    val px = c.x[bi]; val py = c.y[bi]
                    val centre = DoubleArray(3) { o[it] + px * u[it] + py * v0[it] }
                    val room = minOf(depth(lowT, ::pos, pu, pv, centre, n, -1.0, holeR), depth(highT, ::pos, pu, pv, centre, n, 1.0, holeR)) - WALL_MM
                    if (room < 3f) continue
                    picked += bi
                    chosen += Pin(centre[0].toFloat(), centre[1].toFloat(), centre[2].toFloat(), radius, holeR, min(desired, room.toFloat()))
                }
                if (picked.size < (if (pins < 0) 1 else want)) skipped += (if (pins < 0) 1 else want) - picked.size
            }
            if (chosen.isEmpty()) radius = 0f
        }

        lap("pins")
        val below = closeHalf(lowT, nv, p, src.colors, cutPos, cutCol, n, u, o, chosen, +1.0)
        val above = closeHalf(highT, nv, p, src.colors, cutPos, cutCol, n, u, o, chosen, -1.0)
        lap("caps")
        val ok = watertight(below.indices) && watertight(above.indices)
        lap("check")
        return Cut(below, above, chosen, loops2.size, regions.size, ok, skipped, radius, n, clock.toString().trim())
    }

    private fun hypot(a: Double, b: Double) = sqrt(a * a + b * b)

    /**
     * Every edge used by exactly two triangles, once in each direction ([Printability.countEdges]'s
     * test, done with one sorted array instead of hash maps: a second, not two, on 600K triangles).
     */
    fun watertight(tris: IntArray): Boolean {
        val keys = LongArray(tris.size)
        for (t in 0 until tris.size / 3) for (e in 0..2) {
            val a = tris[t * 3 + e]; val b = tris[t * 3 + (e + 1) % 3]
            keys[t * 3 + e] = (min(a, b).toLong() shl 32) or (max(a, b).toLong() shl 1) or (if (a < b) 1L else 0L)
        }
        keys.sort()
        var i = 0
        while (i < keys.size) {
            if (i + 1 >= keys.size || keys[i] ushr 1 != keys[i + 1] ushr 1) return false
            if (i + 2 < keys.size && keys[i + 2] ushr 1 == keys[i] ushr 1) return false
            if ((keys[i] and 1L) == (keys[i + 1] and 1L)) return false
            i += 2
        }
        return true
    }

    /**
     * Closed outlines of the cut, as the cap must run them (against the walls' boundary edges), in
     * global vertex ids. Only edges between two cut points count (an old hole of an open mesh stays as it was).
     */
    private fun capLoops(tris: IntArray, nv: Int): List<IntArray> {
        val count = HashMap<Long, Int>()
        for (t in 0 until tris.size / 3) for (e in 0..2) {
            val a = tris[t * 3 + e]; val b = tris[t * 3 + (e + 1) % 3]
            if (a >= nv && b >= nv) count.merge(key(a, b), 1, Int::plus)
        }
        // b -> a for every boundary edge a -> b (the cap runs it backwards).
        val outs = HashMap<Int, ArrayList<Int>>()
        for (t in 0 until tris.size / 3) for (e in 0..2) {
            val a = tris[t * 3 + e]; val b = tris[t * 3 + (e + 1) % 3]
            if (a >= nv && b >= nv && count[key(a, b)] == 1) outs.getOrPut(b) { ArrayList(1) }.add(a)
        }
        /** Takes one unused out-edge of [v] (its end), or -1. */
        fun take(v: Int): Int {
            val l = outs[v] ?: return -1
            return if (l.isEmpty()) -1 else l.removeAt(l.size - 1)
        }
        val loops = ArrayList<IntArray>()
        for (s in outs.keys.sorted()) {
            while (true) {
                val first = take(s)
                if (first < 0) break
                val l = IntList(); l.add(s)
                var v = first
                var closed = false
                while (true) {
                    if (v == s) { closed = true; break }
                    l.add(v)
                    val w = take(v)
                    if (w < 0) break
                    v = w
                }
                if (closed && l.size >= 3) loops += l.toArray()
            }
        }
        return loops
    }

    /** Sample spots inside one cut area with their distance to its outline. */
    private class Clear(val x: DoubleArray, val y: DoubleArray, val d: DoubleArray) {
        val best: Double get() = d.maxOrNull() ?: 0.0
    }

    private fun clearance(xs: DoubleArray, ys: DoubleArray, loops: List<IntArray>): Clear {
        var x0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        for (i in loops[0]) { x0 = min(x0, xs[i]); x1 = max(x1, xs[i]); y0 = min(y0, ys[i]); y1 = max(y1, ys[i]) }
        val step = max(max(x1 - x0, y1 - y0) / 40, 0.25)
        val ox = ArrayList<Double>(); val oy = ArrayList<Double>(); val od = ArrayList<Double>()
        var y = y0 + step / 2
        while (y < y1) {
            var x = x0 + step / 2
            while (x < x1) {
                var inside = false
                for (l in loops) if (Cap2D.contains(xs, ys, l, x, y)) inside = !inside
                if (inside) {
                    var d = Double.MAX_VALUE
                    for (l in loops) for (i in l.indices) {
                        val a = l[i]; val b = l[(i + 1) % l.size]
                        d = min(d, segDist(x, y, xs[a], ys[a], xs[b], ys[b]))
                    }
                    ox += x; oy += y; od += d
                }
                x += step
            }
            y += step
        }
        return Clear(ox.toDoubleArray(), oy.toDoubleArray(), od.toDoubleArray())
    }

    private fun segDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax; val dy = by - ay
        val l2 = dx * dx + dy * dy
        val t = if (l2 == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0.0, 1.0)
        return hypot(px - ax - t * dx, py - ay - t * dy)
    }

    /**
     * How far the solid of a half goes from the cut face along [sign]·n before its surface, under a
     * hole of radius [r] at [centre] (the centre and 8 points around it; the nearest hit counts).
     */
    private fun depth(tris: IntArray, pos: (Int, Int) -> Float, pu: FloatArray, pv: FloatArray, centre: DoubleArray,
                      n: DoubleArray, sign: Double, r: Float): Double {
        val (u, v) = basis(n)
        val cu = (centre[0] * u[0] + centre[1] * u[1] + centre[2] * u[2]).toFloat()
        val cv = (centre[0] * v[0] + centre[1] * v[1] + centre[2] * v[2]).toFloat()
        val reach = r + WALL_MM
        val starts = ArrayList<DoubleArray>()
        starts += centre
        val rr = r + WALL_MM * 0.5
        for (k in 0 until 8) {
            val a = k * PI / 4
            starts += DoubleArray(3) { centre[it] + rr * (cos(a) * u[it] + sin(a) * v[it]) }
        }
        val d = DoubleArray(3) { n[it] * sign }
        var best = Double.MAX_VALUE
        for (t in 0 until tris.size / 3) {
            val a = tris[t * 3]; val b = tris[t * 3 + 1]; val c = tris[t * 3 + 2]
            // Seen along n, a triangle away from the hole can't be hit.
            if (max(pu[a], max(pu[b], pu[c])) < cu - reach || min(pu[a], min(pu[b], pu[c])) > cu + reach ||
                max(pv[a], max(pv[b], pv[c])) < cv - reach || min(pv[a], min(pv[b], pv[c])) > cv + reach) continue
            val ax = pos(a, 0).toDouble(); val ay = pos(a, 1).toDouble(); val az = pos(a, 2).toDouble()
            val e1x = pos(b, 0) - ax; val e1y = pos(b, 1) - ay; val e1z = pos(b, 2) - az
            val e2x = pos(c, 0) - ax; val e2y = pos(c, 1) - ay; val e2z = pos(c, 2) - az
            val px = d[1] * e2z - d[2] * e2y; val py = d[2] * e2x - d[0] * e2z; val pz = d[0] * e2y - d[1] * e2x
            val det = e1x * px + e1y * py + e1z * pz
            if (abs(det) < 1e-12) continue
            val inv = 1.0 / det
            for (o in starts) {
                val tx = o[0] - ax; val ty = o[1] - ay; val tz = o[2] - az
                val bu = (tx * px + ty * py + tz * pz) * inv
                if (bu < 0 || bu > 1) continue
                val qx = ty * e1z - tz * e1y; val qy = tz * e1x - tx * e1z; val qz = tx * e1y - ty * e1x
                val bv = (d[0] * qx + d[1] * qy + d[2] * qz) * inv
                if (bv < 0 || bu + bv > 1) continue
                val dist = (e2x * qx + e2y * qy + e2z * qz) * inv
                if (dist > 0.01 && dist < best) best = dist
            }
        }
        return best
    }

    /**
     * One half as its own mesh: its walls, a flat cap over the cut (facing [side]·n), and a hole of
     * [Pin.holeRadius] and [Pin.depth] under every pin. Vertex ids compacted, normals fresh.
     */
    private fun closeHalf(tris: IntArray, nv: Int, p: FloatArray, colors: FloatArray, cutPos: FloatArray, cutCol: FloatArray,
                          n: DoubleArray, u: DoubleArray, o: DoubleArray, pins: List<Pin>, side: Double): Mesh {
        val m = DoubleArray(3) { n[it] * side }
        val v = crossV(m, u)  // u × v = m: counter-clockwise in (u, v) faces along m
        val map = IntArray(nv + cutPos.size / 3) { -1 }
        val pos = FloatList(tris.size); val col = FloatList(tris.size)
        val hasCol = colors.size >= nv * 3
        fun local(g: Int): Int {
            if (map[g] >= 0) return map[g]
            for (c in 0..2) {
                pos.add(if (g < nv) p[g * 3 + c] else cutPos[(g - nv) * 3 + c])
                col.add(if (g < nv) (if (hasCol) colors[g * 3 + c] else 0.7f) else cutCol[(g - nv) * 3 + c])
            }
            map[g] = pos.size / 3 - 1
            return map[g]
        }
        fun add(x: Double, y: Double, z: Double, rgb: FloatArray): Int {
            pos.add(x.toFloat()); pos.add(y.toFloat()); pos.add(z.toFloat())
            col.add(rgb[0]); col.add(rgb[1]); col.add(rgb[2])
            return pos.size / 3 - 1
        }
        val out = IntList(tris.size + 1024)
        for (g in tris) out.add(local(g))

        val loops = capLoops(tris, nv)
        if (loops.isNotEmpty()) {
            val pts = IntList(); val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
            val ptOf = HashMap<Int, Int>()
            val loops2 = ArrayList<IntArray>()
            for (l in loops) loops2 += IntArray(l.size) { i ->
                val g = l[i]
                ptOf.getOrPut(g) {
                    val id = local(g)
                    val dx = pos[id * 3] - o[0]; val dy = pos[id * 3 + 1] - o[1]; val dz = pos[id * 3 + 2] - o[2]
                    xs += dx * u[0] + dy * u[1] + dz * u[2]; ys += dx * v[0] + dy * v[1] + dz * v[2]
                    pts.add(id); xs.size - 1
                }
            }
            // Average colour of the cut outline paints the cap's new points (pin holes, fan centres).
            val avg = FloatArray(3)
            val ptArr = pts.toArray()
            for (id in ptArr) for (c in 0..2) avg[c] += col[id * 3 + c] / ptArr.size
            // Pin holes: a clockwise ring in the cap (a hole of it), walls going in, a flat bottom.
            val rings = ArrayList<IntArray>()
            for (pin in pins) {
                val dx = pin.x - o[0]; val dy = pin.y - o[1]; val dz = pin.z - o[2]
                val cx = dx * u[0] + dy * u[1] + dz * u[2]; val cy = dx * v[0] + dy * v[1] + dz * v[2]
                val rr = pin.holeRadius / cos(PI / SIDES)  // the flat sides stay outside holeRadius
                val ring = IntArray(SIDES)
                val loop = IntArray(SIDES)
                for (k in 0 until SIDES) {
                    val a = -2 * PI * k / SIDES
                    val x = cx + rr * cos(a); val y = cy + rr * sin(a)
                    ring[k] = add(o[0] + x * u[0] + y * v[0], o[1] + x * u[1] + y * v[1], o[2] + x * u[2] + y * v[2], avg)
                    xs += x; ys += y; pts.add(ring[k]); loop[k] = xs.size - 1
                }
                loops2 += loop
                rings += ring
            }
            val xa = xs.toDoubleArray(); val ya = ys.toDoubleArray()
            val r = Cap2D.triangulate(xa, ya, loops2)
            val ids = pts.toArray()
            val extra = IntArray(r.extraX.size) { k ->
                val x = r.extraX[k]; val y = r.extraY[k]
                add(o[0] + x * u[0] + y * v[0], o[1] + x * u[1] + y * v[1], o[2] + x * u[2] + y * v[2], avg)
            }
            for (i in r.tris) out.add(if (i < ids.size) ids[i] else extra[i - ids.size])
            for ((k, pin) in pins.withIndex()) {
                val ring = rings[k]
                val h = pin.depth.toDouble()
                val bottom = IntArray(SIDES) { i ->
                    val q = ring[i]
                    add(pos[q * 3] - m[0] * h, pos[q * 3 + 1] - m[1] * h, pos[q * 3 + 2] - m[2] * h, avg)
                }
                val centre = add(pin.x - m[0] * h, pin.y - m[1] * h, pin.z - m[2] * h, avg)
                for (i in 0 until SIDES) {
                    val j = (i + 1) % SIDES
                    // The cap runs ring i -> j, so the wall runs j -> i.
                    out.add(ring[j]); out.add(ring[i]); out.add(bottom[i])
                    out.add(ring[j]); out.add(bottom[i]); out.add(bottom[j])
                    out.add(bottom[j]); out.add(bottom[i]); out.add(centre)
                }
            }
        }
        val pa = pos.toArray(); val ia = out.toArray()
        return Mesh(pa, MeshTools.normals(pa, ia), col.toArray(), ia)
    }

    /** The printed pin: a chamfered prism standing on z = 0 at the origin, [SIDES] sides, corners at [Pin.radius]. */
    fun pinMesh(pin: Pin): Mesh {
        val r = pin.radius; val l = pin.length
        val ch = min(0.4f, r * 0.2f).coerceAtMost(l / 4)
        val zs = floatArrayOf(0f, ch, l - ch, l); val rs = floatArrayOf(r - ch, r, r, r - ch)
        val pos = FloatList(); val idx = IntList()
        for (ring in 0..3) for (k in 0 until SIDES) {
            val a = 2 * PI * k / SIDES
            pos.add((rs[ring] * cos(a)).toFloat()); pos.add((rs[ring] * sin(a)).toFloat()); pos.add(zs[ring])
        }
        val bottom = pos.size / 3; pos.add(0f); pos.add(0f); pos.add(0f)
        val top = pos.size / 3; pos.add(0f); pos.add(0f); pos.add(l)
        fun at(ring: Int, k: Int) = ring * SIDES + (k % SIDES)
        for (ring in 0..2) for (k in 0 until SIDES) {
            idx.add(at(ring, k)); idx.add(at(ring, k + 1)); idx.add(at(ring + 1, k + 1))
            idx.add(at(ring, k)); idx.add(at(ring + 1, k + 1)); idx.add(at(ring + 1, k))
        }
        for (k in 0 until SIDES) {
            idx.add(bottom); idx.add(at(0, k + 1)); idx.add(at(0, k))
            idx.add(top); idx.add(at(3, k)); idx.add(at(3, k + 1))
        }
        val pa = pos.toArray(); val ia = idx.toArray()
        return Mesh(pa, MeshTools.normals(pa, ia), FloatArray(pa.size) { 0.85f }, ia)
    }

    // ---------------------------------------------------------------- separate bodies

    /**
     * The separate bodies of [src] (connected through shared vertices, merged by position), biggest
     * first. A body inside another (the inner wall of a hollow shell) stays with the one around it.
     */
    fun components(src: Mesh): List<Mesh> {
        val tris = Printability.weld(src.positions, src.indices)
        val nv = (tris.maxOrNull() ?: -1) + 1
        val parent = IntArray(nv) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (t in 0 until tris.size / 3) {
            val a = find(tris[t * 3]); parent[find(tris[t * 3 + 1])] = a; parent[find(tris[t * 3 + 2])] = a
        }
        val groupOf = HashMap<Int, Int>()
        val triGroup = IntArray(tris.size / 3) { t -> groupOf.getOrPut(find(tris[t * 3])) { groupOf.size } }
        val k = groupOf.size
        if (k <= 1) return listOf(src)
        // Bounding boxes, then: is a body inside another? (a ray from one of its points crosses the other an odd number of times)
        val box = Array(k) { floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE) }
        val sample = IntArray(k) { -1 }
        val sizes = IntArray(k)
        val sp = src.positions
        for (t in triGroup.indices) {
            val g = triGroup[t]; sizes[g]++
            for (e in 0..2) {
                val v = src.indices[t * 3 + e]
                if (sample[g] < 0) sample[g] = v
                for (c in 0..2) { box[g][c] = min(box[g][c], sp[v * 3 + c]); box[g][c + 3] = max(box[g][c + 3], sp[v * 3 + c]) }
            }
        }
        val owner = IntArray(k) { it }
        if (k <= 64) {
            val order = (0 until k).sortedByDescending { volumeOfBox(box[it]) }
            for (b in order) {
                // the smallest body around b
                var best = -1
                for (a in order) {
                    if (a == b || !boxInside(box[b], box[a]) || volumeOfBox(box[a]) <= volumeOfBox(box[b])) continue
                    if (!pointInside(sp, src.indices, triGroup, a, sample[b])) continue
                    if (best < 0 || volumeOfBox(box[a]) < volumeOfBox(box[best])) best = a
                }
                if (best >= 0) owner[b] = best
            }
        }
        fun root(g: Int): Int { var r = g; var guard = 0; while (owner[r] != r && guard++ < k) r = owner[r]; return r }
        val bodies = (0 until k).map { root(it) }.distinct()
        if (bodies.size <= 1) return listOf(src)
        val out = bodies.map { b ->
            val keep = BooleanArray(k) { root(it) == b }
            val sel = IntList()
            for (t in triGroup.indices) if (keep[triGroup[t]]) { sel.add(src.indices[t * 3]); sel.add(src.indices[t * 3 + 1]); sel.add(src.indices[t * 3 + 2]) }
            subMesh(src, sel.toArray())
        }
        return out.sortedByDescending { it.triangleCount }
    }

    private fun volumeOfBox(b: FloatArray) = (b[3] - b[0]).toDouble() * (b[4] - b[1]) * (b[5] - b[2])
    private fun boxInside(inner: FloatArray, outer: FloatArray) =
        inner[0] >= outer[0] && inner[1] >= outer[1] && inner[2] >= outer[2] && inner[3] <= outer[3] && inner[4] <= outer[4] && inner[5] <= outer[5]

    /** Ray from vertex [v] along a skewed direction: odd crossings of group [g]'s triangles = inside. */
    private fun pointInside(p: FloatArray, idx: IntArray, triGroup: IntArray, g: Int, v: Int): Boolean {
        val ox = p[v * 3].toDouble(); val oy = p[v * 3 + 1].toDouble(); val oz = p[v * 3 + 2].toDouble()
        val d = unit(doubleArrayOf(0.8172, 0.4931, 0.2987))
        var hits = 0
        for (t in triGroup.indices) {
            if (triGroup[t] != g) continue
            val a = idx[t * 3]; val b = idx[t * 3 + 1]; val c = idx[t * 3 + 2]
            val e1x = p[b * 3] - p[a * 3].toDouble(); val e1y = p[b * 3 + 1] - p[a * 3 + 1].toDouble(); val e1z = p[b * 3 + 2] - p[a * 3 + 2].toDouble()
            val e2x = p[c * 3] - p[a * 3].toDouble(); val e2y = p[c * 3 + 1] - p[a * 3 + 1].toDouble(); val e2z = p[c * 3 + 2] - p[a * 3 + 2].toDouble()
            val px = d[1] * e2z - d[2] * e2y; val py = d[2] * e2x - d[0] * e2z; val pz = d[0] * e2y - d[1] * e2x
            val det = e1x * px + e1y * py + e1z * pz
            if (abs(det) < 1e-15) continue
            val inv = 1.0 / det
            val tx = ox - p[a * 3]; val ty = oy - p[a * 3 + 1]; val tz = oz - p[a * 3 + 2]
            val bu = (tx * px + ty * py + tz * pz) * inv
            if (bu < 0 || bu > 1) continue
            val qx = ty * e1z - tz * e1y; val qy = tz * e1x - tx * e1z; val qz = tx * e1y - ty * e1x
            val bv = (d[0] * qx + d[1] * qy + d[2] * qz) * inv
            if (bv < 0 || bu + bv > 1) continue
            if ((e2x * qx + e2y * qy + e2z * qz) * inv > 1e-9) hits++
        }
        return hits % 2 == 1
    }

    /** The triangles [sel] (ids into [src]) as a mesh of their own vertices. */
    private fun subMesh(src: Mesh, sel: IntArray): Mesh {
        val map = HashMap<Int, Int>(sel.size)
        val pos = FloatList(); val col = FloatList(); val nor = FloatList()
        val hasCol = src.colors.size >= src.positions.size
        val idx = IntArray(sel.size) { i ->
            map.getOrPut(sel[i]) {
                val v = sel[i]
                for (c in 0..2) {
                    pos.add(src.positions[v * 3 + c]); nor.add(src.normals.getOrElse(v * 3 + c) { 0f })
                    col.add(if (hasCol) src.colors[v * 3 + c] else 0.7f)
                }
                map.size
            }
        }
        return Mesh(pos.toArray(), nor.toArray(), col.toArray(), idx)
    }

    // ---------------------------------------------------------------- the plate

    /** A part to print: its name, mesh (print space), and which way it should face the plate (null: as it stands). */
    class Part(val name: String, val mesh: Mesh, val down: DoubleArray? = null)

    /** Width, depth, height of a mesh's box (mm). */
    fun size(m: Mesh): FloatArray {
        val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
        for (v in 0 until m.vertexCount) for (c in 0..2) { lo[c] = min(lo[c], m.positions[v * 3 + c]); hi[c] = max(hi[c], m.positions[v * 3 + c]) }
        return FloatArray(3) { if (m.vertexCount == 0) 0f else hi[it] - lo[it] }
    }

    /** [m] turned so that [down] points to -Z (rotation about the axis between them). */
    fun turnDown(m: Mesh, down: DoubleArray): Mesh = turn(m, down, doubleArrayOf(0.0, 0.0, -1.0))

    /** [m] turned so that direction [from] points along [to]. */
    fun turn(m: Mesh, from: DoubleArray, to: DoubleArray): Mesh {
        val a = unit(from); val b = unit(to)
        val c = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        val ax = crossV(a, b)
        val sn = sqrt(ax[0] * ax[0] + ax[1] * ax[1] + ax[2] * ax[2])
        val r: Array<DoubleArray> = when {
            sn < 1e-9 && c > 0 -> return m
            sn < 1e-9 -> {  // opposite: half a turn about any axis square to them
                val k = basis(a).first
                Array(3) { i -> DoubleArray(3) { j -> 2 * k[i] * k[j] - (if (i == j) 1.0 else 0.0) } }
            }
            else -> {
                val k = DoubleArray(3) { ax[it] / sn }
                val t = 1 - c
                arrayOf(
                    doubleArrayOf(c + k[0] * k[0] * t, k[0] * k[1] * t - k[2] * sn, k[0] * k[2] * t + k[1] * sn),
                    doubleArrayOf(k[1] * k[0] * t + k[2] * sn, c + k[1] * k[1] * t, k[1] * k[2] * t - k[0] * sn),
                    doubleArrayOf(k[2] * k[0] * t - k[1] * sn, k[2] * k[1] * t + k[0] * sn, c + k[2] * k[2] * t),
                )
            }
        }
        fun rot(src: FloatArray) = FloatArray(src.size).also { o ->
            for (v in 0 until src.size / 3) {
                val x = src[v * 3].toDouble(); val y = src[v * 3 + 1].toDouble(); val z = src[v * 3 + 2].toDouble()
                for (i in 0..2) o[v * 3 + i] = (r[i][0] * x + r[i][1] * y + r[i][2] * z).toFloat()
            }
        }
        return Mesh(rot(m.positions), rot(m.normals), m.colors, m.indices)
    }

    /**
     * Every part turned onto its flat face (if it has one), standing on z = 0, and set out in rows on
     * a [bedMm] square plate with [gapMm] between parts, the whole set centred on the plate.
     */
    fun layout(parts: List<Part>, bedMm: Float = 256f, gapMm: Float = 5f): List<Part> {
        val turned = parts.map { p -> Part(p.name, p.down?.let { turnDown(p.mesh, it) } ?: p.mesh, null) }
        class Box(val lo: FloatArray, val hi: FloatArray)
        val boxes = turned.map { p ->
            val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
            val q = p.mesh.positions
            for (v in 0 until p.mesh.vertexCount) for (c in 0..2) { lo[c] = min(lo[c], q[v * 3 + c]); hi[c] = max(hi[c], q[v * 3 + c]) }
            Box(lo, hi)
        }
        // Rows, deepest parts first; a part wider than what is left of the row starts a new row.
        val order = turned.indices.sortedByDescending { boxes[it].hi[1] - boxes[it].lo[1] }
        val at = Array(turned.size) { FloatArray(2) }
        var x = 0f; var y = 0f; var rowDepth = 0f; var width = 0f
        for (i in order) {
            val w = boxes[i].hi[0] - boxes[i].lo[0]; val d = boxes[i].hi[1] - boxes[i].lo[1]
            if (x > 0f && x + w > bedMm) { x = 0f; y += rowDepth + gapMm; rowDepth = 0f }
            at[i][0] = x; at[i][1] = y
            x += w + gapMm; rowDepth = max(rowDepth, d); width = max(width, x - gapMm)
        }
        val depth = y + rowDepth
        val sx = (bedMm - width) / 2; val sy = (bedMm - depth) / 2
        return turned.mapIndexed { i, p ->
            val b = boxes[i]
            val dx = at[i][0] + sx - b.lo[0]; val dy = at[i][1] + sy - b.lo[1]; val dz = -b.lo[2]
            val q = p.mesh.positions
            val moved = FloatArray(q.size) { j -> q[j] + when (j % 3) { 0 -> dx; 1 -> dy; else -> dz } }
            Part(p.name, Mesh(moved, p.mesh.normals, p.mesh.colors, p.mesh.indices), null)
        }
    }

    // ---------------------------------------------------------------- files

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** One 3MF with every part as its own object (millimetres), as laid out. */
    fun write3mf(parts: List<Part>, out: OutputStream) {
        val zip = ZipOutputStream(out)
        fun entry(name: String, text: String) {
            zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray(Charsets.UTF_8)); zip.closeEntry()
        }
        entry("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="model" ContentType="application/vnd.ms-package.3dmanufacturing-3dmodel+xml"/></Types>""")
        entry("_rels/.rels", """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Target="/3D/3dmodel.model" Id="rel0" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/></Relationships>""")
        zip.putNextEntry(ZipEntry("3D/3dmodel.model"))
        val w = zip.bufferedWriter(Charsets.UTF_8)
        w.write("""<?xml version="1.0" encoding="UTF-8"?>""" + "\n")
        w.write("""<model unit="millimeter" xml:lang="en-US" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02">""")
        w.write("""<metadata name="Application">$APP_TAG</metadata><resources>""")
        for ((i, part) in parts.withIndex()) {
            val m = part.mesh
            w.write("""<object id="${i + 1}" type="model" name="${xml(part.name)}"><mesh><vertices>""")
            for (v in 0 until m.vertexCount) w.write("<vertex x=\"${m.positions[v * 3]}\" y=\"${m.positions[v * 3 + 1]}\" z=\"${m.positions[v * 3 + 2]}\"/>")
            w.write("</vertices><triangles>")
            for (t in 0 until m.triangleCount) w.write("<triangle v1=\"${m.indices[t * 3]}\" v2=\"${m.indices[t * 3 + 1]}\" v3=\"${m.indices[t * 3 + 2]}\"/>")
            w.write("</triangles></mesh></object>")
        }
        w.write("</resources><build>")
        for (i in parts.indices) w.write("""<item objectid="${i + 1}"/>""")
        w.write("</build></model>")
        w.flush()
        zip.closeEntry()
        zip.finish()
        out.flush()
    }

    private const val APP_TAG = "Clayra"

    /** Binary STL of one part (millimetres). */
    fun writeStl(m: Mesh, out: OutputStream) {
        val header = ByteArray(80)
        "Clayra part".toByteArray().copyInto(header)
        out.write(header)
        val nt = m.triangleCount
        val buf = ByteBuffer.allocate(4 + nt * 50).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(nt)
        val p = m.positions
        for (t in 0 until nt) {
            val a = m.indices[t * 3] * 3; val b = m.indices[t * 3 + 1] * 3; val c = m.indices[t * 3 + 2] * 3
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]; val vy = p[c + 1] - p[a + 1]; val vz = p[c + 2] - p[a + 2]
            var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
            val l = sqrt(nx * nx + ny * ny + nz * nz)
            if (l > 0f) { nx /= l; ny /= l; nz /= l }
            buf.putFloat(nx).putFloat(ny).putFloat(nz)
            for (k in intArrayOf(a, b, c)) buf.putFloat(p[k]).putFloat(p[k + 1]).putFloat(p[k + 2])
            buf.putShort(0)
        }
        out.write(buf.array())
        out.flush()
    }

    // ---------------------------------------------------------------- the viewer

    private val LOW = floatArrayOf(0.30f, 0.62f, 0.98f)
    private val HIGH = floatArrayOf(1.0f, 0.55f, 0.20f)
    private val PIN = floatArrayOf(0.95f, 0.85f, 0.30f)
    private val FRAME = floatArrayOf(1f, 1f, 1f)
    /** Colours of separate parts in the viewer, in turn. */
    val PALETTE = listOf(LOW, HIGH, floatArrayOf(0.45f, 0.85f, 0.5f), floatArrayOf(0.8f, 0.5f, 0.95f), PIN, floatArrayOf(0.95f, 0.4f, 0.55f))

    /** Print space (Z up, mm) to the viewer's (Y up, about 1.6 across, centred), keeping [scale]/[centre] for several meshes. */
    private class ToView(lo: FloatArray, hi: FloatArray) {
        val s = 1.6f / max(max(hi[0] - lo[0], hi[1] - lo[1]), max(hi[2] - lo[2], 1e-3f))
        val c = FloatArray(3) { (lo[it] + hi[it]) / 2 }
        fun put(src: FloatArray, si: Int, dst: FloatList) { dst.add((src[si] - c[0]) * s); dst.add((src[si + 2] - c[2]) * s); dst.add(-(src[si + 1] - c[1]) * s) }
        fun putN(src: FloatArray, si: Int, dst: FloatList) { dst.add(src[si]); dst.add(src[si + 2]); dst.add(-src[si + 1]) }
    }

    private fun bounds(meshes: List<Mesh>): Pair<FloatArray, FloatArray> {
        val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
        for (m in meshes) for (v in 0 until m.vertexCount) for (c in 0..2) { lo[c] = min(lo[c], m.positions[v * 3 + c]); hi[c] = max(hi[c], m.positions[v * 3 + c]) }
        return lo to hi
    }

    /** [src] in two colours, one per side of [plane], with a thin frame where the plane runs. */
    fun planePreview(src: Mesh, plane: Plane): Mesh {
        val (lo, hi) = bounds(listOf(src))
        val view = ToView(lo, hi)
        val nv = src.vertexCount
        val pos = FloatList(nv * 3 + 64); val nor = FloatList(nv * 3 + 64); val col = FloatList(nv * 3 + 64)
        val sp = src.positions
        for (v in 0 until nv) {
            view.put(sp, v * 3, pos); view.putN(src.normals, v * 3, nor)
            val rgb = if (plane.dist(sp[v * 3], sp[v * 3 + 1], sp[v * 3 + 2]) > 0) HIGH else LOW
            col.add(rgb[0]); col.add(rgb[1]); col.add(rgb[2])
        }
        val idx = IntList(src.indices.size + 48)
        for (i in src.indices) idx.add(i)
        // Frame: a square band in the plane around the model's box.
        val n = doubleArrayOf(plane.nx, plane.ny, plane.nz)
        val (u, v) = basis(n)
        val centre = DoubleArray(3) { (lo[it] + hi[it]) / 2.0 }
        val off = plane.dist(centre[0].toFloat(), centre[1].toFloat(), centre[2].toFloat())
        val o = DoubleArray(3) { centre[it] - off * n[it] }
        val r = 0.62 * sqrt(((hi[0] - lo[0]) * (hi[0] - lo[0]) + (hi[1] - lo[1]) * (hi[1] - lo[1]) + (hi[2] - lo[2]) * (hi[2] - lo[2])).toDouble())
        val band = r * 0.06
        val corners = arrayOf(doubleArrayOf(-1.0, -1.0), doubleArrayOf(1.0, -1.0), doubleArrayOf(1.0, 1.0), doubleArrayOf(-1.0, 1.0))
        val base = pos.size / 3
        val tmp = FloatArray(3)
        for (ring in 0..1) for (cn in corners) {
            val rr = if (ring == 0) r else r - band
            for (c in 0..2) tmp[c] = (o[c] + rr * (cn[0] * u[c] + cn[1] * v[c])).toFloat()
            view.put(tmp, 0, pos)
            for (c in 0..2) tmp[c] = n[c].toFloat()
            view.putN(tmp, 0, nor)
            col.add(FRAME[0]); col.add(FRAME[1]); col.add(FRAME[2])
        }
        for (k in 0..3) {
            val a = base + k; val b = base + (k + 1) % 4; val ai = base + 4 + k; val bi = base + 4 + (k + 1) % 4
            idx.add(a); idx.add(b); idx.add(bi); idx.add(a); idx.add(bi); idx.add(ai)
        }
        return Mesh(pos.toArray(), nor.toArray(), col.toArray(), idx.toArray())
    }

    /** The result of a cut, pulled apart along the cut's normal, each part in its own colour, pins between them. */
    fun cutPreview(cut: Cut): Mesh {
        val n = cut.normal
        val ext = size(cut.below).max() + size(cut.above).max()
        val gap = (ext * 0.08f).coerceAtLeast(4f)
        val pieces = ArrayList<Pair<Mesh, FloatArray>>()
        fun shifted(m: Mesh, k: Float) = Mesh(FloatArray(m.positions.size) { j -> m.positions[j] + (n[j % 3] * k).toFloat() }, m.normals, m.colors, m.indices)
        pieces += shifted(cut.below, -gap) to LOW
        pieces += shifted(cut.above, gap) to HIGH
        for (pin in cut.pins) {
            // Standing along the normal, centred on the cut.
            val pm = pinMesh(pin)
            val up = turn(pm, doubleArrayOf(0.0, 0.0, 1.0), n)
            val q = up.positions
            val half = pin.length / 2
            pieces += Mesh(FloatArray(q.size) { j -> q[j] + when (j % 3) { 0 -> pin.x; 1 -> pin.y; else -> pin.z } - (n[j % 3] * half).toFloat() },
                up.normals, up.colors, up.indices) to PIN
        }
        return combinedView(pieces)
    }

    /** Several parts side by side (as [layout] put them) for the viewer, in [PALETTE] colours. */
    fun platePreview(parts: List<Part>): Mesh = combinedView(parts.mapIndexed { i, p -> p.mesh to PALETTE[i % PALETTE.size] })

    private fun combinedView(pieces: List<Pair<Mesh, FloatArray>>): Mesh {
        val (lo, hi) = bounds(pieces.map { it.first })
        val view = ToView(lo, hi)
        val total = pieces.sumOf { it.first.vertexCount }
        val pos = FloatList(total * 3); val nor = FloatList(total * 3); val col = FloatList(total * 3)
        val idx = IntList(pieces.sumOf { it.first.indices.size })
        for ((m, rgb) in pieces) {
            val base = pos.size / 3
            for (v in 0 until m.vertexCount) {
                view.put(m.positions, v * 3, pos); view.putN(m.normals, v * 3, nor)
                col.add(rgb[0]); col.add(rgb[1]); col.add(rgb[2])
            }
            for (i in m.indices) idx.add(base + i)
        }
        return Mesh(pos.toArray(), nor.toArray(), col.toArray(), idx.toArray())
    }

    // ---------------------------------------------------------------- saved in the project

    /** One saved part: its mesh file in the project's parts/ folder, what it is, its name. */
    data class Saved(val file: String, val kind: String, val name: String)

    const val KIND_HALF = "half"
    const val KIND_PIN = "pin"
    const val KIND_PIECE = "piece"

    /** parts.txt: one part per line, "file<TAB>kind<TAB>name". */
    fun encode(list: List<Saved>): String = list.joinToString("\n") { "${it.file}\t${it.kind}\t${it.name.replace('\t', ' ').replace('\n', ' ')}" }

    fun decode(text: String): List<Saved> = text.lines().mapNotNull { l ->
        val f = l.split('\t')
        if (f.size < 3 || f[0].isBlank() || !f[0].matches(Regex("""part_\d+\.bin"""))) null else Saved(f[0], f[1], f[2])
    }
}
