package com.triposr.mobile

/**
 * Coarse-to-fine sampling of a field on a res³ grid (index (i * res + j) * res + k, inside > 0),
 * giving the same surface as sampling every point, from far fewer points.
 *
 * Why the result is the same: [SurfaceNets] (after the outer layer is made outside, as
 * TripoEngine.closeBoundary does) reads exact values only at the corners of cells whose corners
 * differ in sign, and only the sign everywhere else. Here the grid is cut into boxes, first of
 * [Params.stride] steps, then halved level by level down to boxes of 2 steps. A box is opened
 * (every point of the next finer lattice in it is queried) when its corners differ in sign, when a
 * corner is within the value band of the surface, or when it is next to such a box. A box that
 * stays closed takes its corners' sign for all its points. Then every queried point that shows a
 * sign other than a closed neighbouring box's opens that box too, until nothing changes. At the
 * last level that rule alone follows every connected piece of surface from any open box through
 * every box it crosses (the surface can only leave an open box across a cell edge on the box's
 * side, whose two ends were queried). What it cannot see is a separate piece lying wholly inside
 * closed boxes: a tiny floating blob or bubble between coarse points. The band and the dilation
 * are there for those, tuned and checked against dense sampling (tools/field_check).
 *
 * The points of a level are asked for in as few calls as possible: one for the first lattice and
 * one per round of each level. Coordinates are the dense grid's own, so every value is the very
 * value dense sampling gets for that point (the decoder treats each point on its own).
 */
object FieldSampler {
    /**
     * [stride]: first lattice step in grid steps (a power of two, at least 2).
     * [band]: a box is opened when a queried corner lies within [band] × (box size in grid steps)
     * of the surface level, in field units.
     * [dilate]: boxes opened around each box that needs it (26 neighbours), per level.
     */
    class Params(val stride: Int, val band: Float, val dilate: Int)

    /** Points queried per level (the first lattice first), query calls ("rounds"), and the total. */
    class Stats(val perLevel: List<Int>, val rounds: Int, val points: Int, private val known: LongArray) {
        /** Whether grid point [q] was queried (otherwise it holds +1 or -1). */
        fun isKnown(q: Int) = (known[q ushr 6] and (1L shl q)) != 0L
        override fun toString() = "points per level ${perLevel}, ${rounds} rounds, ${points} in all"
    }

    /**
     * Fills [field] (res³). [query] must evaluate the grid points idx[0 until count] and write
     * each one's value to field[idx[q]]. Points left unqueried get +1 or -1 (their sign).
     */
    fun sample(field: FloatArray, res: Int, p: Params, query: (IntArray, Int) -> Unit): Stats {
        require(p.stride >= 2 && Integer.bitCount(p.stride) == 1) { "stride must be a power of two" }
        require(field.size == res * res * res)
        val last = res - 1
        val rr = res * res
        val known = LongArray((field.size + 63) ushr 6)
        fun isKnown(q: Int) = (known[q ushr 6] and (1L shl q)) != 0L
        fun setKnown(q: Int) { known[q ushr 6] = known[q ushr 6] or (1L shl q) }
        /** Inside after the outer layer is made outside (TripoEngine.closeBoundary). */
        fun inside(q: Int): Boolean {
            if (field[q] <= 0f) return false
            val i = q / rr; val j = q / res % res; val k = q % res
            return i != 0 && j != 0 && k != 0 && i != last && j != last && k != last
        }

        val perLevel = ArrayList<Int>()
        var rounds = 0
        var total = 0
        val buf = IntList()
        fun run(): Int {
            val idx = buf.toArray()
            if (idx.isNotEmpty()) { query(idx, idx.size); rounds++; total += idx.size }
            buf.clear()
            return idx.size
        }

        // The first lattice, in full.
        var coarse = lattice(res, p.stride)
        for (i in coarse) for (j in coarse) for (k in coarse) {
            val q = (i * res + j) * res + k
            setKnown(q); buf.add(q)
        }
        perLevel += run()

        var s = p.stride
        while (s >= 2) {
            val fine = lattice(res, s / 2)
            val nb = coarse.size - 1
            // Per axis: where box b's finer coordinates start in [fine], and the boxes holding a coordinate.
            val first = IntArray(nb + 1) { b -> fine.binarySearch(coarse[b]) }
            val lowBox = IntArray(res)
            for (b in 0 until nb) for (x in coarse[b] until coarse[b + 1]) lowBox[x] = b
            lowBox[last] = nb - 1
            fun boxes(x: Int, out: IntArray): Int {
                val b = lowBox[x]
                var n = 0
                if (b > 0 && coarse[b] == x) out[n++] = b - 1
                out[n++] = b
                return n
            }
            fun corner(bi: Int, bj: Int, bk: Int) = (coarse[bi] * res + coarse[bj]) * res + coarse[bk]
            val band = p.band * s
            val open = BooleanArray(nb * nb * nb)
            var need = BooleanArray(nb * nb * nb)
            for (bi in 0 until nb) for (bj in 0 until nb) for (bk in 0 until nb) {
                var ins = 0; var near = false
                for (c in 0..7) {
                    val q = (coarse[bi + (c and 1)] * res + coarse[bj + (c shr 1 and 1)]) * res + coarse[bk + (c shr 2)]
                    if (inside(q)) ins++
                    if (isKnown(q) && kotlin.math.abs(field[q]) < band) near = true
                }
                if (near || (ins != 0 && ins != 8)) need[(bi * nb + bj) * nb + bk] = true
            }
            repeat(p.dilate) { need = dilate26(need, nb) }

            val queue = IntList()
            val queued = BooleanArray(nb * nb * nb)
            for (b in need.indices) if (need[b]) { queue.add(b); queued[b] = true }
            var levelPoints = 0
            val oi = IntArray(2); val oj = IntArray(2); val ok = IntArray(2)
            while (queue.size > 0) {
                val todo = queue.toArray()
                queue.clear()
                for (b in todo) {
                    open[b] = true
                    val bi = b / (nb * nb); val bj = b / nb % nb; val bk = b % nb
                    for (a in first[bi]..first[bi + 1]) for (c in first[bj]..first[bj + 1]) for (d in first[bk]..first[bk + 1]) {
                        val q = (fine[a] * res + fine[c]) * res + fine[d]
                        if (!isKnown(q)) { setKnown(q); buf.add(q) }
                    }
                }
                val asked = buf.toArray()
                levelPoints += run()
                // A queried point whose sign differs from a closed box holding it: open that box.
                for (q in asked) {
                    val ins = inside(q)
                    val ni = boxes(q / rr, oi); val nj = boxes(q / res % res, oj); val nk = boxes(q % res, ok)
                    for (x in 0 until ni) for (y in 0 until nj) for (z in 0 until nk) {
                        val b = (oi[x] * nb + oj[y]) * nb + ok[z]
                        if (open[b] || queued[b]) continue
                        if (inside(corner(oi[x], oj[y], ok[z])) != ins) { queued[b] = true; queue.add(b) }
                    }
                }
            }
            perLevel += levelPoints

            // Closed boxes: their finer points take the corners' sign.
            for (bi in 0 until nb) for (bj in 0 until nb) for (bk in 0 until nb) {
                if (open[(bi * nb + bj) * nb + bk]) continue
                val v = if (inside(corner(bi, bj, bk))) 1f else -1f
                for (a in first[bi]..first[bi + 1]) for (c in first[bj]..first[bj + 1]) for (d in first[bk]..first[bk + 1]) {
                    val q = (fine[a] * res + fine[c]) * res + fine[d]
                    if (!isKnown(q)) field[q] = v
                }
            }
            coarse = fine
            s /= 2
        }
        return Stats(perLevel, rounds, total, known)
    }

    /** Grid coordinates 0, s, 2s, ... and always the last one, res - 1. */
    fun lattice(res: Int, s: Int): IntArray {
        val out = ArrayList<Int>()
        var x = 0
        while (x < res - 1) { out += x; x += s }
        out += res - 1
        return out.toIntArray()
    }

    private fun dilate26(m: BooleanArray, n: Int): BooleanArray {
        val out = m.copyOf()
        for (i in 0 until n) for (j in 0 until n) for (k in 0 until n) {
            if (!m[(i * n + j) * n + k]) continue
            for (a in maxOf(0, i - 1)..minOf(n - 1, i + 1)) for (b in maxOf(0, j - 1)..minOf(n - 1, j + 1))
                for (c in maxOf(0, k - 1)..minOf(n - 1, k + 1)) out[(a * n + b) * n + c] = true
        }
        return out
    }
}
