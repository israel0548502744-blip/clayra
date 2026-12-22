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
     * of the surface level, in field units; with [relativeBand], in units of the field's own slope
     * (its typical change per grid step across the surface on the first lattice), so a "soft" field
     * (a wide band of small values) opens no more boxes than a "hard" one. Never more than [bandCap].
     * [dilate]: boxes opened around each box that needs it (26 neighbours), per level; [lastDilate]
     * at the last level (boxes of 2 steps), where following the surface ("flood") already finds
     * every box a connected surface crosses.
     * [budget]: most points to query in all, the first lattice included. Each level gets a share
     * of what is left (2× more for each finer level: 1/3 and then the rest for two levels); past it,
     * the boxes closest to the surface go first and the rest stay closed, filled in from their
     * corners (trilinear where their corners differ in sign). Int.MAX_VALUE = no limit (exact).
     * [fill]: the query graph's call size. A call's last chunk is padded up to it anyway, so boxes
     * next to the ones being opened fill it (free points, fewer flood rounds). 0 = off.
     * [maxRounds]: most query calls per level; past it the flood stops (counted as a budget hit).
     */
    data class Params(
        val stride: Int, val band: Float, val dilate: Int,
        val budget: Int = Int.MAX_VALUE,
        val fill: Int = 0,
        val relativeBand: Boolean = false,
        val bandCap: Float = Float.POSITIVE_INFINITY,
        val lastDilate: Int = dilate,
        val maxRounds: Int = Int.MAX_VALUE,
    )

    /**
     * Points queried per level (the first lattice first), query calls ("rounds"), the total, and
     * for the budgeted mode: levels where the budget or the round limit stopped it ([budgetHits]),
     * the field's slope per grid step and the band used per level (field units).
     */
    class Stats(val perLevel: List<Int>, val rounds: Int, val points: Int, private val known: LongArray,
                val budgetHits: Int = 0, val slope: Float = Float.NaN, val bands: List<Float> = emptyList()) {
        /** Whether grid point [q] was queried (otherwise it holds +1 or -1). */
        fun isKnown(q: Int) = (known[q ushr 6] and (1L shl q)) != 0L
        override fun toString() = "points per level ${perLevel}, ${rounds} rounds, ${points} in all" +
            (if (slope.isNaN()) "" else ", slope %.4f/step, bands ${bands.map { "%.3f".format(it) }}".format(slope)) +
            (if (budgetHits > 0) ", budget hit at ${budgetHits} level(s)" else "")
    }

    /**
     * The Hunyuan3D-2 models (SgEngine): a 65³ first lattice (every 4 steps of the 257³ grid),
     * then 2 levels. The band is in the field's own slope, so the number of points follows the
     * surface's size, not how soft the field is: the old rule (|v| < 0.95 or a sign change, grown
     * by one cell, at every level) queried 0.86M points for a sphere with a sharp field and 4.3M
     * with a soft one; this takes 0.83-0.86M for both (FieldSamplerSgTest), and 0.4-1.1M on
     * the test shapes in all. [budget] caps a noisy field (many tiny floaters) at 1.2M points,
     * where the old rule took 4-17M. [fill] is set from the pack's query chunk.
     */
    val SG = Params(stride = 4, band = 0.6f, dilate = 1, budget = 1_200_000, relativeBand = true,
        bandCap = 0.95f, lastDilate = 0, maxRounds = 12)

    /**
     * Fills [field] (res³). [query] must evaluate the grid points idx[0 until count] and write
     * each one's value to field[idx[q]]. Points left unqueried get +1 or -1 (their sign), or, in a
     * box the budget left closed although its corners differ in sign, the trilinear blend of them.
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

        val limited = p.budget != Int.MAX_VALUE
        val perLevel = ArrayList<Int>()
        val bands = ArrayList<Float>()
        var rounds = 0
        var total = 0
        var hits = 0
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
        val slope = if (p.relativeBand) slope(field, res, coarse, ::inside) else Float.NaN

        // Levels left (boxes of stride, stride/2, ..., 2 steps) and their budget weights 1, 2, 4, ...
        val levels = Integer.numberOfTrailingZeros(p.stride)
        var level = 0
        var s = p.stride
        while (s >= 2) {
            val fine = lattice(res, s / 2)
            val nb = coarse.size - 1
            val nb3 = nb * nb * nb
            val lastLevel = s == 2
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
            val band = when {
                !p.relativeBand -> p.band * s
                slope.isNaN() -> p.bandCap
                else -> p.band * s * slope
            }.coerceAtMost(p.bandCap)
            bands += band
            // What this level may query: its share of what is left (finer levels weigh 2x more).
            val levelBudget = if (!limited) Long.MAX_VALUE else {
                var weights = 0L
                for (m in level until levels) weights += 1L shl m
                (p.budget - total).coerceAtLeast(0).toLong() * (1L shl level) / weights
            }
            var levelPoints = 0L
            var hit = false

            // Boxes that need opening: 0 = corners differ in sign, 1 = a corner within the band,
            // 2 = next to one of those. Under a budget, the most uncertain go first: in tier 0 the
            // boxes whose corners fit a plane worst (curved or detailed surface, where filling in
            // from the corners would be wrong), in tier 1 those closest to the surface.
            val tier = ByteArray(nb3) { 3 }
            val key = FloatArray(if (limited) nb3 else 0)
            val v = FloatArray(8)
            val scale = maxOf(band, 1e-6f)
            for (bi in 0 until nb) for (bj in 0 until nb) for (bk in 0 until nb) {
                var ins = 0; var near = Float.POSITIVE_INFINITY
                for (c in 0..7) {
                    val q = (coarse[bi + (c and 1)] * res + coarse[bj + (c shr 1 and 1)]) * res + coarse[bk + (c shr 2)]
                    if (inside(q)) ins++
                    if (isKnown(q)) near = minOf(near, kotlin.math.abs(field[q]))
                    v[c] = field[q]
                }
                val b = (bi * nb + bj) * nb + bk
                if (ins != 0 && ins != 8) {
                    tier[b] = 0
                    if (limited) {
                        // The trilinear blend's terms beyond a plane (xy, xz, yz, xyz).
                        val bend = kotlin.math.abs(v[0] - v[1] - v[2] + v[3]) + kotlin.math.abs(v[0] - v[1] - v[4] + v[5]) +
                            kotlin.math.abs(v[0] - v[2] - v[4] + v[6]) + kotlin.math.abs(-v[0] + v[1] + v[2] + v[4] - v[3] - v[5] - v[6] + v[7])
                        key[b] = 1f / (1f + bend / scale)
                    }
                } else if (near < band) { tier[b] = 1; if (limited) key[b] = near }
            }
            var need = BooleanArray(nb3) { tier[it] <= 1 }
            repeat(if (lastLevel) p.lastDilate else p.dilate) { need = dilate26(need, nb) }
            for (b in 0 until nb3) if (need[b] && tier[b] > 1) tier[b] = 2
            var order = IntArray(need.count { it }).also { a -> var n = 0; for (b in 0 until nb3) if (need[b]) a[n++] = b }
            if (limited) {
                require(nb3 <= 0xFFFFFF) { "grid too large for the budgeted mode" }
                // Deterministic: by tier, then the key (smaller first), then index.
                val keys = LongArray(order.size) { n ->
                    val b = order[n]
                    val c = if (tier[b] <= 1) key[b].toRawBits().toLong() else 0L
                    (tier[b].toLong() shl 56) or (c shl 24) or b.toLong()
                }
                keys.sort()
                order = IntArray(keys.size) { (keys[it] and 0xFFFFFF).toInt() }
            }

            val open = BooleanArray(nb3)
            val queued = BooleanArray(nb3)
            for (b in order) queued[b] = true
            /** Points of box [b] not queried yet. */
            fun newPoints(b: Int): Int {
                val bi = b / (nb * nb); val bj = b / nb % nb; val bk = b % nb
                var n = 0
                for (a in first[bi]..first[bi + 1]) for (c in first[bj]..first[bj + 1]) for (d in first[bk]..first[bk + 1])
                    if (!isKnown((fine[a] * res + fine[c]) * res + fine[d])) n++
                return n
            }
            fun openBox(b: Int) {
                open[b] = true
                val bi = b / (nb * nb); val bj = b / nb % nb; val bk = b % nb
                for (a in first[bi]..first[bi + 1]) for (c in first[bj]..first[bj + 1]) for (d in first[bk]..first[bk + 1]) {
                    val q = (fine[a] * res + fine[c]) * res + fine[d]
                    if (!isKnown(q)) { setKnown(q); buf.add(q) }
                }
            }
            val ring = IntList()
            val oi = IntArray(2); val oj = IntArray(2); val ok = IntArray(2)
            var todo = order
            var levelRounds = 0
            while (todo.isNotEmpty()) {
                if (levelRounds >= p.maxRounds) { hit = true; break }
                val opened = IntList()
                for (b in todo) {
                    if (open[b]) continue
                    if (limited && levelPoints + buf.size + newPoints(b) > levelBudget) { hit = true; continue }
                    openBox(b); opened.add(b)
                }
                // Fill the padding of the call's last chunk with the boxes around those just opened.
                if (p.fill > 0 && buf.size > 0) {
                    var target = (buf.size + p.fill - 1).toLong() / p.fill * p.fill
                    if (limited) target = minOf(target, levelBudget - levelPoints)
                    var frontier = opened.toArray()
                    var r = 0
                    while (r < 3 && buf.size < target && frontier.isNotEmpty()) {
                        ring.clear()
                        for (b in frontier) {
                            val bi = b / (nb * nb); val bj = b / nb % nb; val bk = b % nb
                            for (x in maxOf(0, bi - 1)..minOf(nb - 1, bi + 1)) for (y in maxOf(0, bj - 1)..minOf(nb - 1, bj + 1))
                                for (z in maxOf(0, bk - 1)..minOf(nb - 1, bk + 1)) {
                                    val n = (x * nb + y) * nb + z
                                    if (open[n] || queued[n]) continue
                                    queued[n] = true; ring.add(n)
                                }
                        }
                        val cand = ring.toArray().also { it.sort() }
                        val added = IntList()
                        for (n in cand) {
                            if (buf.size >= target) { queued[n] = false; continue }
                            if (buf.size + newPoints(n) <= target) { openBox(n); added.add(n) } else queued[n] = false
                        }
                        frontier = added.toArray()
                        r++
                    }
                }
                val asked = buf.toArray()
                levelPoints += run()
                levelRounds++
                // A queried point whose sign differs from a closed box holding it: open that box.
                val next = IntList()
                for (q in asked) {
                    val ins = inside(q)
                    val ni = boxes(q / rr, oi); val nj = boxes(q / res % res, oj); val nk = boxes(q % res, ok)
                    for (x in 0 until ni) for (y in 0 until nj) for (z in 0 until nk) {
                        val b = (oi[x] * nb + oj[y]) * nb + ok[z]
                        if (open[b] || queued[b]) continue
                        if (inside(corner(oi[x], oj[y], ok[z])) != ins) { queued[b] = true; next.add(b) }
                    }
                }
                todo = next.toArray()
                if (limited) todo.sort()
            }
            perLevel += levelPoints.toInt()
            if (hit) hits++

            // Closed boxes: their finer points take the corners' sign (a blend where the budget left
            // a box closed although its corners differ).
            for (bi in 0 until nb) for (bj in 0 until nb) for (bk in 0 until nb) {
                if (open[(bi * nb + bj) * nb + bk]) continue
                if (tier[(bi * nb + bj) * nb + bk].toInt() == 0) { blend(field, res, coarse, fine, first, bi, bj, bk, ::isKnown); continue }
                val v = if (inside(corner(bi, bj, bk))) 1f else -1f
                for (a in first[bi]..first[bi + 1]) for (c in first[bj]..first[bj + 1]) for (d in first[bk]..first[bk + 1]) {
                    val q = (fine[a] * res + fine[c]) * res + fine[d]
                    if (!isKnown(q)) field[q] = v
                }
            }
            coarse = fine
            s /= 2
            level++
        }
        return Stats(perLevel, rounds, total, known, hits, slope, if (p.relativeBand) bands else emptyList())
    }

    /**
     * The field's typical change per grid step across the surface: the median of |Δv| / length
     * over first-lattice edges whose ends differ in sign. NaN if no edge crosses the surface.
     */
    private fun slope(field: FloatArray, res: Int, lat: IntArray, inside: (Int) -> Boolean): Float {
        val d = FloatList()
        val n = lat.size
        for (a in 0 until n) for (b in 0 until n) for (c in 0 until n) {
            val q = (lat[a] * res + lat[b]) * res + lat[c]
            val sq = inside(q)
            if (a + 1 < n) { val o = (lat[a + 1] * res + lat[b]) * res + lat[c]; if (inside(o) != sq && interior(o, res) && interior(q, res)) d.add(kotlin.math.abs(field[o] - field[q]) / (lat[a + 1] - lat[a])) }
            if (b + 1 < n) { val o = (lat[a] * res + lat[b + 1]) * res + lat[c]; if (inside(o) != sq && interior(o, res) && interior(q, res)) d.add(kotlin.math.abs(field[o] - field[q]) / (lat[b + 1] - lat[b])) }
            if (c + 1 < n) { val o = (lat[a] * res + lat[b]) * res + lat[c + 1]; if (inside(o) != sq && interior(o, res) && interior(q, res)) d.add(kotlin.math.abs(field[o] - field[q]) / (lat[c + 1] - lat[c])) }
        }
        if (d.size == 0) return Float.NaN
        val all = d.toArray().also { it.sort() }
        return all[all.size / 2]
    }

    private fun interior(q: Int, res: Int): Boolean {
        val i = q / (res * res); val j = q / res % res; val k = q % res
        return i != 0 && j != 0 && k != 0 && i != res - 1 && j != res - 1 && k != res - 1
    }

    /** Trilinear blend of a closed box's 8 corner values into its finer points not queried. */
    private fun blend(field: FloatArray, res: Int, coarse: IntArray, fine: IntArray, first: IntArray,
                      bi: Int, bj: Int, bk: Int, isKnown: (Int) -> Boolean) {
        val x0 = coarse[bi]; val y0 = coarse[bj]; val z0 = coarse[bk]
        val x1 = coarse[bi + 1]; val y1 = coarse[bj + 1]; val z1 = coarse[bk + 1]
        fun v(x: Int, y: Int, z: Int) = field[(x * res + y) * res + z]
        val c000 = v(x0, y0, z0); val c001 = v(x0, y0, z1); val c010 = v(x0, y1, z0); val c011 = v(x0, y1, z1)
        val c100 = v(x1, y0, z0); val c101 = v(x1, y0, z1); val c110 = v(x1, y1, z0); val c111 = v(x1, y1, z1)
        for (a in first[bi]..first[bi + 1]) for (c in first[bj]..first[bj + 1]) for (d in first[bk]..first[bk + 1]) {
            val q = (fine[a] * res + fine[c]) * res + fine[d]
            if (isKnown(q)) continue
            val tx = (fine[a] - x0).toFloat() / (x1 - x0); val ty = (fine[c] - y0).toFloat() / (y1 - y0); val tz = (fine[d] - z0).toFloat() / (z1 - z0)
            val c00 = c000 + (c001 - c000) * tz; val c01 = c010 + (c011 - c010) * tz
            val c10 = c100 + (c101 - c100) * tz; val c11 = c110 + (c111 - c110) * tz
            val c0 = c00 + (c01 - c00) * ty; val c1 = c10 + (c11 - c10) * ty
            field[q] = c0 + (c1 - c0) * tx
        }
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
