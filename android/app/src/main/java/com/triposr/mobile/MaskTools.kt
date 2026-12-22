package com.triposr.mobile

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Pure helpers on a small alpha mask (0..255 per pixel, row-major w×h): connected parts, a cleanup
 * that drops specks and stray blobs before the object is framed, and a 0..1 score for how
 * trustworthy a background-removal mask looks. No Android classes, so all of it runs in JVM tests.
 */
object MaskTools {
    /** "Object" pixels: alpha at least half. */
    const val CORE = 128

    /** Labels 1..count of the 8-connected parts of alpha ≥ [threshold] (0 = background); areas[i] is part i+1's size. */
    class Parts(val labels: IntArray, val areas: IntArray) {
        val count get() = areas.size
        /** Part indices (0-based) from largest to smallest. */
        fun bySize(): List<Int> = areas.indices.sortedByDescending { areas[it] }
    }

    fun parts(alpha: IntArray, w: Int, h: Int, threshold: Int = CORE): Parts {
        val labels = IntArray(w * h)
        val areas = ArrayList<Int>()
        val queue = IntArray(w * h)
        for (start in 0 until w * h) {
            if (alpha[start] < threshold || labels[start] != 0) continue
            val id = areas.size + 1
            var head = 0; var tail = 0
            queue[tail++] = start; labels[start] = id
            while (head < tail) {
                val p = queue[head++]
                val px = p % w; val py = p / w
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = px + dx; val ny = py + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val q = ny * w + nx
                    if (labels[q] == 0 && alpha[q] >= threshold) { labels[q] = id; queue[tail++] = q }
                }
            }
            areas += tail
        }
        return Parts(labels, areas.toIntArray())
    }

    /**
     * Which pixels to keep: the largest part, every part at least [keepShare] of its size, and any
     * smaller part close to a kept one (a handle the mask joined only through soft pixels). Kept
     * parts are grown by [grow] pixels so their soft edge survives. [box] = x1,y1,x2,y2 of the kept
     * object pixels, or null when the mask is empty.
     */
    class Cleanup(val keep: BooleanArray, val parts: Int, val kept: Int, val dropped: Int, val box: IntArray?)

    fun cleanup(alpha: IntArray, w: Int, h: Int, keepShare: Float = 0.15f, grow: Int = 1, near: Int = maxOf(2, maxOf(w, h) / 50)): Cleanup {
        val p = parts(alpha, w, h)
        if (p.count == 0) return Cleanup(BooleanArray(w * h) { true }, 0, 0, 0, null)
        val largest = p.areas.max()
        val keepPart = BooleanArray(p.count) { p.areas[it] >= keepShare * largest }
        // Small parts right next to a kept one stay (thin bits split off at the threshold).
        val core = BooleanArray(w * h) { p.labels[it] > 0 && keepPart[p.labels[it] - 1] }
        val close = dilate(core, w, h, near)
        for (i in 0 until w * h) {
            val l = p.labels[i]
            if (l > 0 && !keepPart[l - 1] && close[i]) keepPart[l - 1] = true
        }
        var x1 = w; var y1 = h; var x2 = -1; var y2 = -1
        for (i in 0 until w * h) {
            val l = p.labels[i]
            val k = l > 0 && keepPart[l - 1]
            core[i] = k
            if (k) { val x = i % w; val y = i / w; if (x < x1) x1 = x; if (x > x2) x2 = x; if (y < y1) y1 = y; if (y > y2) y2 = y }
        }
        val kept = keepPart.count { it }
        // Soft pixels (alpha < CORE) are kept only near a kept part, so a stray blob's halo goes too.
        val keep = dilate(core, w, h, grow)
        return Cleanup(keep, p.count, kept, p.count - kept, intArrayOf(x1, y1, x2, y2))
    }

    /** Square dilation by [r] pixels (separable running counts, O(w·h)). */
    fun dilate(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        if (r <= 0) return m.copyOf()
        val tmp = BooleanArray(w * h)
        for (y in 0 until h) {
            var n = 0
            for (x in 0 until minOf(r, w)) if (m[y * w + x]) n++
            for (x in 0 until w) {
                if (x + r < w && m[y * w + x + r]) n++
                if (x - r - 1 >= 0 && m[y * w + x - r - 1]) n--
                tmp[y * w + x] = n > 0
            }
        }
        val out = BooleanArray(w * h)
        for (x in 0 until w) {
            var n = 0
            for (y in 0 until minOf(r, h)) if (tmp[y * w + x]) n++
            for (y in 0 until h) {
                if (y + r < h && tmp[(y + r) * w + x]) n++
                if (y - r - 1 >= 0 && tmp[(y - r - 1) * w + x]) n--
                out[y * w + x] = n > 0
            }
        }
        return out
    }

    /**
     * Sets alpha to 0 in full-size ARGB [px] (W×H) wherever the small [keep] map (w×h, nearest
     * sample) says to drop. Returns how many pixels changed.
     */
    fun applyKeep(px: IntArray, W: Int, H: Int, keep: BooleanArray, w: Int, h: Int): Int {
        var changed = 0
        for (y in 0 until H) {
            val row = minOf(h - 1, (y.toLong() * h / H).toInt()) * w
            for (x in 0 until W) {
                if (keep[row + minOf(w - 1, (x.toLong() * w / W).toInt())]) continue
                val i = y * W + x
                if (px[i] ushr 24 != 0) { px[i] = px[i] and 0x00FFFFFF; changed++ }
            }
        }
        return changed
    }

    /** Nearest-neighbour resample of a W×H alpha mask to w×h. */
    fun resample(mask: IntArray, W: Int, H: Int, w: Int, h: Int): IntArray = IntArray(w * h) { i ->
        val x = ((i % w + 0.5f) * W / w).toInt().coerceIn(0, W - 1)
        val y = ((i / w + 0.5f) * H / h).toInt().coerceIn(0, H - 1)
        mask[y * W + x]
    }

    // ------------------------------------------------------------------ score

    class Score(
        val value: Float,
        val coverage: Float,
        /** Share of the visible mask that is neither clearly object nor clearly background (alpha 0.2–0.8). */
        val uncertain: Float,
        /** Parts larger than 0.2% of the image. */
        val parts: Int,
        /** Parts at least 15% of the largest one. */
        val bigParts: Int,
        /** Size of the second-largest part relative to the largest (0 when there is one). */
        val secondShare: Float,
        /** Image sides the object presses against (more than 10% of the side). */
        val sides: Int,
        val boxShare: Float,
        val rectFill: Float,
    ) {
        fun describe() = "score=%.2f cov=%.3f uncertain=%.2f parts=%d big=%d second=%.2f sides=%d box=%.2f fill=%.2f"
            .format(java.util.Locale.US, value, coverage, uncertain, parts, bigParts, secondShare, sides, boxShare, rectFill)
    }

    /**
     * 1 = a clean cut-out of one object, 0 = nothing useful. Combines coverage, the share of soft
     * (unsure) pixels, how many separate parts there are, how many image sides it touches, and how
     * much of the image its box takes.
     */
    fun score(alpha: IntArray, w: Int, h: Int): Score {
        val area = (w * h).toFloat()
        var fg = 0; var visible = 0; var unsure = 0
        var x1 = w; var y1 = h; var x2 = -1; var y2 = -1
        for (i in 0 until w * h) {
            val a = alpha[i]
            if (a >= 51) visible++
            if (a in 51..204) unsure++
            if (a >= CORE) {
                fg++
                val x = i % w; val y = i / w
                if (x < x1) x1 = x; if (x > x2) x2 = x; if (y < y1) y1 = y; if (y > y2) y2 = y
            }
        }
        val coverage = fg / area
        val uncertain = if (visible > 0) unsure / visible.toFloat() else 0f
        val p = parts(alpha, w, h)
        val sized = p.bySize()
        val largest = if (sized.isEmpty()) 0 else p.areas[sized[0]]
        val parts = p.areas.count { it >= area * 0.002f }
        val big = p.areas.count { largest > 0 && it >= 0.15f * largest && it >= area * 0.002f }
        val second = if (sized.size > 1 && largest > 0) p.areas[sized[1]] / largest.toFloat() else 0f
        var sides = 0
        fun edge(count: Int, len: Int) { if (count > len / 10) sides++ }
        edge((0 until w).count { alpha[it] >= CORE }, w)
        edge((0 until w).count { alpha[(h - 1) * w + it] >= CORE }, w)
        edge((0 until h).count { alpha[it * w] >= CORE }, h)
        edge((0 until h).count { alpha[it * w + w - 1] >= CORE }, h)
        val boxShare = if (x2 >= 0) (x2 - x1 + 1) * (y2 - y1 + 1) / area else 0f
        val rectFill = if (x2 >= 0) fg / ((x2 - x1 + 1) * (y2 - y1 + 1)).toFloat() else 0f

        var s = 1f
        s -= when {
            coverage > 0.92f -> 0.6f
            coverage > 0.75f -> 0.35f
            coverage > 0.6f -> 0.15f
            else -> 0f
        }
        s -= ((uncertain - 0.08f) / 0.3f).coerceIn(0f, 1f) * 0.35f
        s -= ((parts - 1) * 0.05f).coerceIn(0f, 0.2f) + ((big - 1) * 0.1f).coerceIn(0f, 0.2f)
        // Touching one side is normal (an object cut at the table); more means a wall, a screen, or a failed mask.
        s -= when (sides) { 0, 1 -> 0f; 2 -> 0.2f; 3 -> 0.4f; else -> 0.55f }
        if (boxShare > 0.9f) s -= 0.1f
        if (coverage < 0.01f) s = 0f
        return Score(s.coerceIn(0f, 1f), coverage, uncertain, parts, big, second, sides, boxShare, rectFill)
    }

    /** Below this (or when the check says the background failed / it is a screenshot) the object is picked automatically. */
    const val LOW_SCORE = 0.5f

    // ------------------------------------------------------------------ where to point MobileSAM

    /**
     * The best spot for one positive MobileSAM point, in mask pixels: high saliency (the failed
     * background-removal alpha still marks what stands out) times closeness to the centre of
     * [region] (l, t, r, b, inclusive), times nearness when a depth map (bigger = closer) is given.
     * Saliency is blurred first so the point lands inside the object, not on a thin edge.
     */
    fun pickPoint(saliency: IntArray?, w: Int, h: Int, region: IntArray = intArrayOf(0, 0, w - 1, h - 1), depth: FloatArray? = null): Pair<Int, Int> {
        val (l, t, r, b) = region.toList()
        val cx = (l + r) / 2f; val cy = (t + b) / 2f
        val rw = maxOf(1f, (r - l + 1).toFloat()); val rh = maxOf(1f, (b - t + 1).toFloat())
        val sal = saliency?.let { blur(FloatArray(w * h) { i -> it[i] / 255f }, w, h, maxOf(1, minOf(w, h) / 24)) }
        val near = depth?.let { normalize(it) }
        var best = -1f; var bx = cx.toInt(); var by = cy.toInt()
        for (y in t..b) for (x in l..r) {
            val dx = (x - cx) / rw; val dy = (y - cy) / rh
            val centre = exp(-(dx * dx + dy * dy) / (2f * 0.3f * 0.3f))
            // Squared, so the inside of a clear object beats a spot on its edge that is nearer the centre.
            val q = 0.1f + (sal?.get(y * w + x) ?: 0f)
            var v = q * q * centre
            if (near != null) v *= 0.4f + 0.6f * near[y * w + x]
            if (v > best) { best = v; bx = x; by = y }
        }
        // Inside a clear (not huge) part, move to its deepest point so the point is not on a thin edge.
        if (saliency != null && saliency[by * w + bx] >= CORE) {
            val p = parts(saliency, w, h)
            val id = p.labels[by * w + bx]
            if (p.areas[id - 1] < 0.4f * w * h) {
                val d = depthInside(p.labels, id, w, h)
                var bd = -1
                for (y in t..b) for (x in l..r) { val i = y * w + x; if (p.labels[i] == id && d[i] > bd) { bd = d[i]; bx = x; by = y } }
            }
        }
        return bx to by
    }

    /** Chamfer (3-4) distance from each pixel of part [id] to the nearest pixel outside it. */
    fun depthInside(labels: IntArray, id: Int, w: Int, h: Int): IntArray {
        val big = Int.MAX_VALUE / 2
        val d = IntArray(w * h) { if (labels[it] == id) big else 0 }
        fun at(x: Int, y: Int) = if (x < 0 || y < 0 || x >= w || y >= h) 0 else d[y * w + x]
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (d[i] == 0) continue
            d[i] = minOf(d[i], at(x - 1, y) + 3, at(x, y - 1) + 3, at(x - 1, y - 1) + 4, at(x + 1, y - 1) + 4)
        }
        for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = y * w + x
            if (d[i] == 0) continue
            d[i] = minOf(d[i], at(x + 1, y) + 3, at(x, y + 1) + 3, at(x + 1, y + 1) + 4, at(x - 1, y + 1) + 4)
        }
        return d
    }

    /** Values scaled to 0..1 between the 5th and 95th percentile. */
    fun normalize(v: FloatArray): FloatArray {
        val s = v.copyOf().also { it.sort() }
        val lo = s[(s.size * 0.05f).toInt().coerceIn(0, s.size - 1)]
        val hi = s[(s.size * 0.95f).toInt().coerceIn(0, s.size - 1)]
        val d = maxOf(hi - lo, 1e-6f)
        return FloatArray(v.size) { ((v[it] - lo) / d).coerceIn(0f, 1f) }
    }

    /** Box blur of radius [r] (separable). */
    fun blur(v: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (k in maxOf(0, x - r)..minOf(w - 1, x + r)) { s += v[y * w + k]; n++ }
            tmp[y * w + x] = s / n
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (k in maxOf(0, y - r)..minOf(h - 1, y + r)) { s += tmp[k * w + x]; n++ }
            out[y * w + x] = s / n
        }
        return out
    }

    /**
     * Rows that hold a screenshot's content, without the phone's status bar, navigation bar and
     * other flat UI strips at the top and bottom. [px] is a nearest-sampled (unfiltered) copy of
     * the image, so flat UI colours stay exactly equal. A strip is a run of rows from the edge in
     * which most neighbouring pixels are identical; each strip is capped at 15% of the height so a
     * plain photo background is never cut deep. Returns top, bottom (inclusive).
     */
    fun contentRows(px: IntArray, w: Int, h: Int): Pair<Int, Int> {
        fun flatRow(y: Int): Boolean {
            if (w < 2) return false
            var same = 0
            for (x in 1 until w) {
                val a = px[y * w + x]; val b = px[y * w + x - 1]
                if (kotlin.math.abs(((a shr 16) and 255) - ((b shr 16) and 255)) <= 2 &&
                    kotlin.math.abs(((a shr 8) and 255) - ((b shr 8) and 255)) <= 2 &&
                    kotlin.math.abs((a and 255) - (b and 255)) <= 2) same++
            }
            return same >= 0.8f * (w - 1)
        }
        val cap = (h * 0.15f).toInt()
        var top = 0
        while (top < cap && flatRow(top)) top++
        var bottom = h - 1
        while (h - 1 - bottom < cap && flatRow(bottom)) bottom--
        if (bottom - top < h / 2) return 0 to h - 1
        return top to bottom
    }

    /** Distance between two points relative to the w×h diagonal. */
    fun apart(a: Pair<Int, Int>, b: Pair<Int, Int>, w: Int, h: Int): Float {
        val dx = (a.first - b.first).toFloat(); val dy = (a.second - b.second).toFloat()
        return sqrt(dx * dx + dy * dy) / sqrt((w * w + h * h).toFloat())
    }
}
