package com.triposr.mobile

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Fills flat outlines with triangles: outer loops counter-clockwise, holes clockwise, any number of
 * each (a cut through a figure's two legs, a ring, a pin hole). Each loop edge is used by exactly one
 * triangle in the loop's own direction, so a cap glued to the walls it came from closes them without a
 * gap, even where the outline is messy: when ear clipping gets stuck, the rest is fanned around its
 * centre (still closed, just not pretty). Pure Kotlin, JVM-tested (PartsTest).
 *
 * Method: holes are joined to their outer loop by a bridge to a visible vertex (the ray-cast choice of
 * D. Eberly, "Triangulation by Ear Clipping"), then ears are clipped from a linked ring; only reflex
 * vertices can block an ear, and they sit in a grid so big outlines stay fast.
 */
internal object Cap2D {
    /** [tris]: point ids, counter-clockwise; ids from xs.size on are [extraX]/[extraY] (fan centres). */
    class Result(val tris: IntArray, val extraX: DoubleArray, val extraY: DoubleArray, val fans: Int)

    fun signedArea(xs: DoubleArray, ys: DoubleArray, loop: IntArray): Double {
        var a = 0.0
        for (i in loop.indices) {
            val p = loop[i]; val q = loop[(i + 1) % loop.size]
            a += xs[p] * ys[q] - xs[q] * ys[p]
        }
        return a / 2
    }

    /** Even-odd test of ([x], [y]) against [loop]. */
    fun contains(xs: DoubleArray, ys: DoubleArray, loop: IntArray, x: Double, y: Double): Boolean {
        var c = false
        var j = loop.size - 1
        for (i in loop.indices) {
            val xi = xs[loop[i]]; val yi = ys[loop[i]]; val xj = xs[loop[j]]; val yj = ys[loop[j]]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) c = !c
            j = i
        }
        return c
    }

    /** One filled area: an outer loop and the holes in it (indices into the loop list). */
    class Region(val outer: Int, val holes: List<Int>)

    /** Groups [loops] into regions; holes that sit in no outer loop come back in [orphans]. */
    fun regions(xs: DoubleArray, ys: DoubleArray, loops: List<IntArray>, orphans: MutableList<Int>? = null): List<Region> {
        val area = DoubleArray(loops.size) { signedArea(xs, ys, loops[it]) }
        val outers = loops.indices.filter { area[it] > 0 }
        val holes = HashMap<Int, MutableList<Int>>()
        for (h in loops.indices) {
            if (area[h] > 0) continue
            if (area[h] == 0.0 && loops[h].size < 3) continue
            // A point just inside the hole's first edge (to its right, the solid side of a clockwise hole
            // is outside it): the middle of the edge is on no other loop in a clean cut.
            val l = loops[h]
            val mx = (xs[l[0]] + xs[l[1 % l.size]]) / 2; val my = (ys[l[0]] + ys[l[1 % l.size]]) / 2
            var best = -1
            for (o in outers) if (contains(xs, ys, loops[o], mx, my) && (best < 0 || area[o] < area[best])) best = o
            if (best < 0) orphans?.add(h) else holes.getOrPut(best) { ArrayList() }.add(h)
        }
        return outers.map { Region(it, holes[it] ?: emptyList()) }
    }

    /** Triangulates every region of [loops]; orphan holes are filled on their own (mirrored), so nothing stays open. */
    fun triangulate(xs: DoubleArray, ys: DoubleArray, loops: List<IntArray>): Result {
        val out = IntList(loops.sumOf { it.size } * 3 + 16)
        val ex = ArrayList<Double>(); val ey = ArrayList<Double>()
        var fans = 0
        val orphans = ArrayList<Int>()
        for (r in regions(xs, ys, loops, orphans)) {
            fans += Ring(xs, ys, loops[r.outer], r.holes.map { loops[it] }, false, xs.size + ex.size).clip(out, ex, ey)
        }
        // A clockwise loop with nothing around it (an inside-out piece): mirror it, so it is counter-clockwise,
        // and fill it with the loop's own edge directions (faces the other way, but closes the walls).
        for (h in orphans) fans += Ring(xs, ys, loops[h], emptyList(), true, xs.size + ex.size).clip(out, ex, ey)
        return Result(out.toArray(), ex.toDoubleArray(), ey.toDoubleArray(), fans)
    }

    /** One outer loop with its holes, as a linked ring of nodes. */
    private class Ring(xs0: DoubleArray, ys0: DoubleArray, outer: IntArray, holes: List<IntArray>, mirror: Boolean, private val extraBase: Int) {
        private val cap = outer.size + holes.sumOf { it.size + 2 } + 4
        private val pid = IntArray(cap)
        private val x = DoubleArray(cap)
        private val y = DoubleArray(cap)
        private val next = IntArray(cap)
        private val prev = IntArray(cap)
        private var n = 0
        private var start = 0
        private val sx = if (mirror) -1.0 else 1.0

        private fun node(p: Int, xx: Double, yy: Double): Int { pid[n] = p; x[n] = xx; y[n] = yy; return n++ }

        /** A closed run of nodes for [loop]; returns its first node. */
        private fun chain(xs: DoubleArray, ys: DoubleArray, loop: IntArray): Int {
            val first = n
            for (p in loop) node(p, xs[p] * sx, ys[p])
            for (i in loop.indices) { next[first + i] = first + (i + 1) % loop.size; prev[first + i] = first + (i + loop.size - 1) % loop.size }
            return first
        }

        init {
            start = chain(xs0, ys0, outer)
            // Holes from right to left: each joins the ring that already holds the ones to its right.
            val hs = holes.filter { it.size >= 3 }.map { chain(xs0, ys0, it) }
                .map { h -> var m = h; var k = next[h]; while (k != h) { if (x[k] > x[m]) m = k; k = next[k] }; m }
                .sortedByDescending { x[it] }
            for (m in hs) splice(bridgeTo(m), m)
        }

        /** The ring node a hole's rightmost node [m] can see straight to the right (Eberly). */
        private fun bridgeTo(m: Int): Int {
            val mx = x[m]; val my = y[m]
            var best = -1; var bestX = Double.MAX_VALUE
            var p = start
            do {
                val q = next[p]
                val py = y[p]; val qy = y[q]
                if (py != qy && ((py <= my && my <= qy) || (qy <= my && my <= py))) {
                    val ix = x[p] + (my - py) / (qy - py) * (x[q] - x[p])
                    if (ix >= mx && ix < bestX) { bestX = ix; best = if (x[p] >= x[q]) p else q }
                }
                p = q
            } while (p != start)
            if (best < 0) {  // numerically lost: the nearest node (closes, may overlap)
                var d = Double.MAX_VALUE
                p = start
                do { val dd = (x[p] - mx) * (x[p] - mx) + (y[p] - my) * (y[p] - my); if (dd < d) { d = dd; best = p }; p = next[p] } while (p != start)
                return best
            }
            if (x[best] == bestX && y[best] == my) return sameSpot(best, mx, my)
            // Anything inside the triangle (M, I, P) hides P: take the one closest in angle to the ray.
            val px = x[best]; val py = y[best]
            var cand = best; var bestTan = Double.MAX_VALUE; var bestD = Double.MAX_VALUE
            p = start
            do {
                if (p != best && x[p] >= mx && !(x[p] == mx && y[p] == my) &&
                    inTriangle(mx, my, bestX, my, px, py, x[p], y[p])) {
                    val dx = x[p] - mx
                    val tan = if (dx == 0.0) Double.MAX_VALUE else abs(y[p] - my) / dx
                    val d = dx * dx + (y[p] - my) * (y[p] - my)
                    if (tan < bestTan || (tan == bestTan && d < bestD)) { cand = p; bestTan = tan; bestD = d }
                }
                p = next[p]
            } while (p != start)
            return sameSpot(cand, mx, my)
        }

        /**
         * Earlier bridges leave copies of a node at one spot; the bridge must leave from the copy whose
         * corner opens towards ([px], [py]), or it would cross the ring.
         */
        private fun sameSpot(a: Int, px: Double, py: Double): Int {
            if (locallyInside(a, px, py)) return a
            var k = next[start]
            while (true) {
                if (k != a && x[k] == x[a] && y[k] == y[a] && locallyInside(k, px, py)) return k
                if (k == start) break
                k = next[k]
            }
            return a
        }

        /** ([px], [py]) lies in the inside corner of the ring at node [a] (counter-clockwise ring). */
        private fun locallyInside(a: Int, px: Double, py: Double): Boolean {
            val p = prev[a]; val q = next[a]
            fun side(ux: Double, uy: Double, vx: Double, vy: Double) = (vx - ux) * (py - uy) - (vy - uy) * (px - ux)
            val toNext = side(x[a], y[a], x[q], y[q])   // left of a -> next
            val fromPrev = side(x[p], y[p], x[a], y[a]) // left of prev -> a
            return if (cross(p, a, q) >= 0) toNext >= 0 && fromPrev >= 0 else toNext >= 0 || fromPrev >= 0
        }

        /** Inclusive point-in-triangle, either winding. */
        private fun inTriangle(ax: Double, ay: Double, bx: Double, by: Double, cx: Double, cy: Double, px: Double, py: Double): Boolean {
            val d1 = (bx - ax) * (py - ay) - (by - ay) * (px - ax)
            val d2 = (cx - bx) * (py - by) - (cy - by) * (px - bx)
            val d3 = (ax - cx) * (py - cy) - (ay - cy) * (px - cx)
            val neg = d1 < 0 || d2 < 0 || d3 < 0
            val pos = d1 > 0 || d2 > 0 || d3 > 0
            return !(neg && pos)
        }

        /** Ring: ... a -> m -> (hole) -> m' -> a' -> next(a) ... */
        private fun splice(a: Int, m: Int) {
            val a2 = node(pid[a], x[a], y[a]); val m2 = node(pid[m], x[m], y[m])
            val an = next[a]; val mp = prev[m]
            next[a] = m; prev[m] = a
            next[a2] = an; prev[an] = a2
            next[m2] = a2; prev[a2] = m2
            next[mp] = m2; prev[m2] = mp
        }

        private fun cross(a: Int, b: Int, c: Int) = (x[b] - x[a]) * (y[c] - y[a]) - (y[b] - y[a]) * (x[c] - x[a])

        /** Clips ears into [out]; returns 1 when a stuck rest had to be fanned, else 0. */
        fun clip(out: IntList, ex: ArrayList<Double>, ey: ArrayList<Double>): Int {
            var count = 1
            run { var k = next[start]; while (k != start) { count++; k = next[k] } }
            if (count < 3) return 0
            // Reflex nodes in a grid (a node only turns from reflex to convex as ears go, never back).
            val reflex = BooleanArray(n)
            var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
            var nr = 0
            var k = start
            do {
                minX = min(minX, x[k]); maxX = max(maxX, x[k]); minY = min(minY, y[k]); maxY = max(maxY, y[k])
                if (cross(prev[k], k, next[k]) <= 0) { reflex[k] = true; nr++ }
                k = next[k]
            } while (k != start)
            val g = sqrt(nr / 2.0).toInt().coerceIn(1, 256)
            val cw = max(maxX - minX, 1e-12) / g; val ch = max(maxY - minY, 1e-12) / g
            fun cx(v: Double) = floor((v - minX) / cw).toInt().coerceIn(0, g - 1)
            fun cy(v: Double) = floor((v - minY) / ch).toInt().coerceIn(0, g - 1)
            val head = IntArray(g * g + 1)
            k = start
            do { if (reflex[k]) head[cy(y[k]) * g + cx(x[k]) + 1]++; k = next[k] } while (k != start)
            for (i in 0 until g * g) head[i + 1] += head[i]
            val cell = IntArray(nr); val fill = head.copyOf()
            k = start
            do { if (reflex[k]) cell[fill[cy(y[k]) * g + cx(x[k])]++] = k; k = next[k] } while (k != start)
            val removed = BooleanArray(n)

            /** No reflex node in the triangle a, b, c ([strict]: on its edges is allowed). Nodes at a corner's spot don't count. */
            fun empty(a: Int, b: Int, c: Int, strict: Boolean): Boolean {
                val x0 = min(x[a], min(x[b], x[c])); val x1 = max(x[a], max(x[b], x[c]))
                val y0 = min(y[a], min(y[b], y[c])); val y1 = max(y[a], max(y[b], y[c]))
                for (j in cy(y0)..cy(y1)) for (i in cx(x0)..cx(x1)) {
                    for (s in head[j * g + i] until head[j * g + i + 1]) {
                        val p = cell[s]
                        if (removed[p] || !reflex[p] || p == a || p == b || p == c) continue
                        val px = x[p]; val py = y[p]
                        if (px < x0 || px > x1 || py < y0 || py > y1) continue
                        if ((px == x[a] && py == y[a]) || (px == x[b] && py == y[b]) || (px == x[c] && py == y[c])) continue
                        val d1 = (x[b] - x[a]) * (py - y[a]) - (y[b] - y[a]) * (px - x[a])
                        val d2 = (x[c] - x[b]) * (py - y[b]) - (y[c] - y[b]) * (px - x[b])
                        val d3 = (x[a] - x[c]) * (py - y[c]) - (y[a] - y[c]) * (px - x[c])
                        if (if (strict) d1 > 0 && d2 > 0 && d3 > 0 else d1 >= 0 && d2 >= 0 && d3 >= 0) return false
                    }
                }
                return true
            }

            fun emit(a: Int, b: Int, c: Int) { out.add(pid[a]); out.add(pid[b]); out.add(pid[c]) }
            var cur = start
            var pass = 0
            var fails = 0
            while (count > 3) {
                val a = prev[cur]; val c = next[cur]
                val cr = cross(a, cur, c)
                val ear = when (pass) {
                    0 -> cr > 0 && empty(a, cur, c, false)
                    1 -> cr > 0 && empty(a, cur, c, true)
                    else -> cr >= 0 && empty(a, cur, c, true)  // flat corners (points along a straight edge)
                }
                if (ear) {
                    emit(a, cur, c)
                    removed[cur] = true
                    next[a] = c; prev[c] = a
                    count--
                    if (reflex[a] && cross(prev[a], a, c) > 0) reflex[a] = false
                    if (reflex[c] && cross(a, c, next[c]) > 0) reflex[c] = false
                    cur = c; fails = 0; pass = 0
                } else {
                    cur = c
                    if (++fails >= count) { fails = 0; pass++ }
                    if (pass > 2) {
                        // Stuck (self-touching outline): fan the rest around its centre.
                        var sx = 0.0; var sy = 0.0
                        k = cur
                        do { sx += x[k]; sy += y[k]; k = next[k] } while (k != cur)
                        val centre = extraBase + ex.size
                        ex.add(sx / count * this.sx); ey.add(sy / count)
                        k = cur
                        do { out.add(pid[k]); out.add(pid[next[k]]); out.add(centre); k = next[k] } while (k != cur)
                        return 1
                    }
                }
            }
            emit(prev[cur], cur, next[cur])
            return 0
        }
    }
}
