package com.triposr.mobile

import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.pow

/**
 * Multi-colour printing: the model's colours reduced to a few filaments (1, 4 or 8).
 *
 * 1. k-means in CIE Lab (perceptual distances) over the vertex colours, k-means++ start with a
 *    fixed seed, so the same model always gives the same filaments.
 * 2. Each triangle takes the filament most of its corners have.
 * 3. Small islands (a few triangles of one filament inside another) join the filament around
 *    them: a printer swaps filament on every layer an island is on, so a speck costs minutes and
 *    a purge tower of plastic.
 * 4. Each vertex takes the filament most of its triangles have, for the preview and the export.
 *
 * Filament 1 is the most common colour: slicers print unpainted triangles with filament 1, so the
 * 3MF only marks the others ([Printability.write3mf]). Pure Kotlin, tested on the JVM.
 */
object Filaments {
    /** Choices offered on the result screen. */
    val COUNTS = intArrayOf(1, 4, 8)
    /** An island smaller than this share of the whole surface joins its neighbour. */
    const val MIN_ISLAND = 0.0015f
    /** Vertices fitted by k-means (the rest are only assigned): far more than enough to find 8 colours. */
    private const val SAMPLE = 40_000
    private const val ITERATIONS = 20

    /**
     * [palette]: sRGB 0..1, three per filament, most used first. [faceLabels]: the filament of each
     * triangle; [vertexLabels]: of each vertex. [merged]: islands that joined a neighbour.
     */
    class Reduced(val palette: FloatArray, val faceLabels: IntArray, val vertexLabels: IntArray, val merged: Int) {
        val count get() = palette.size / 3
        /** "#RRGGBB" of filament [i]. */
        fun hex(i: Int) = hexOf(palette, i)
        /** Share of the triangles per filament. */
        fun shares(): FloatArray {
            val s = FloatArray(count)
            for (l in faceLabels) s[l]++
            for (i in s.indices) s[i] /= faceLabels.size.coerceAtLeast(1)
            return s
        }
    }

    fun hexOf(palette: FloatArray, i: Int): String {
        fun ch(k: Int) = (palette[i * 3 + k].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return "#%02X%02X%02X".format(ch(0), ch(1), ch(2))
    }

    /** Reduces [mesh]'s vertex colours to at most [k] filaments. */
    fun reduce(mesh: Mesh, k: Int, seed: Long = 7L, minIsland: Float = MIN_ISLAND): Reduced {
        val n = mesh.vertexCount
        val nt = mesh.triangleCount
        require(k >= 1)
        val t0 = System.nanoTime()
        // Colours in Lab.
        val lab = FloatArray(n * 3)
        val c = mesh.colors
        for (v in 0 until n) {
            if (c.size >= n * 3) toLab(c[v * 3], c[v * 3 + 1], c[v * 3 + 2], lab, v * 3)
            else toLab(0.8f, 0.8f, 0.8f, lab, v * 3)
        }
        val centres = kmeans(lab, n, k, seed)
        val kk = centres.size / 3
        val vl = IntArray(n) { nearest(lab, it * 3, centres, kk) }

        // Triangles: the label most of their corners have (all three differ: the first corner's).
        val idx = mesh.indices
        val fl = IntArray(nt)
        for (t in 0 until nt) {
            val a = vl[idx[t * 3]]; val b = vl[idx[t * 3 + 1]]; val cc = vl[idx[t * 3 + 2]]
            fl[t] = if (b == cc) b else a
        }
        val merged = if (kk > 1) mergeIslands(mesh, fl, kk, minIsland) else 0

        // Order filaments by use, most used first, and drop the unused ones.
        val use = IntArray(kk)
        for (l in fl) use[l]++
        val order = (0 until kk).filter { use[it] > 0 }.sortedWith(compareByDescending<Int> { use[it] }.thenBy { it })
        val remap = IntArray(kk) { -1 }
        order.forEachIndexed { i, l -> remap[l] = i }
        for (t in 0 until nt) fl[t] = remap[fl[t]]
        val palette = FloatArray(order.size * 3)
        val rgb = FloatArray(3)
        order.forEachIndexed { i, l -> fromLab(centres[l * 3], centres[l * 3 + 1], centres[l * 3 + 2], rgb); System.arraycopy(rgb, 0, palette, i * 3, 3) }

        val out = vertexLabels(n, idx, fl, order.size.coerceAtLeast(1))
        CrashLog.log("Filaments: ${order.size} of ${k} colours, ${merged} islands merged, %.2fs for ${nt} triangles"
            .format(java.util.Locale.US, (System.nanoTime() - t0) / 1e9))
        return Reduced(palette, fl, out, merged)
    }

    /** A copy of [mesh] painted with the filaments (same vertices and triangles, no texture). */
    fun applied(mesh: Mesh, r: Reduced): Mesh {
        val col = FloatArray(mesh.vertexCount * 3)
        for (v in 0 until mesh.vertexCount) System.arraycopy(r.palette, r.vertexLabels[v] * 3, col, v * 3, 3)
        return Mesh(mesh.positions, mesh.normals, col, mesh.indices).also {
            it.sizeMm = mesh.sizeMm; it.plan = mesh.plan
            it.filaments = r.palette; it.filamentBase = mesh.filamentBase ?: mesh
        }
    }

    /**
     * [mesh] painted with a palette found before (on the full model): each vertex takes the nearest
     * filament in Lab, then triangles and islands as in [reduce]. For the lighter export copy, whose
     * colours are the original ones averaged by the simplifier.
     */
    fun snapped(mesh: Mesh, palette: FloatArray, minIsland: Float = MIN_ISLAND): Mesh {
        val k = palette.size / 3
        require(k >= 1)
        val cen = FloatArray(k * 3)
        for (i in 0 until k) toLab(palette[i * 3], palette[i * 3 + 1], palette[i * 3 + 2], cen, i * 3)
        val n = mesh.vertexCount
        val lab = FloatArray(3)
        val c = mesh.colors
        val vl = IntArray(n) { v ->
            if (c.size >= n * 3) toLab(c[v * 3], c[v * 3 + 1], c[v * 3 + 2], lab, 0) else toLab(0.8f, 0.8f, 0.8f, lab, 0)
            nearest(lab, 0, cen, k)
        }
        val idx = mesh.indices
        val fl = IntArray(mesh.triangleCount) { t ->
            val a = vl[idx[t * 3]]; val b = vl[idx[t * 3 + 1]]; val cc = vl[idx[t * 3 + 2]]
            if (b == cc) b else a
        }
        val merged = if (k > 1) mergeIslands(mesh, fl, k, minIsland) else 0
        return applied(mesh, Reduced(palette, fl, vertexLabels(n, idx, fl, k), merged))
    }

    /** The label most of each vertex's triangles have. */
    private fun vertexLabels(n: Int, idx: IntArray, fl: IntArray, k: Int): IntArray {
        val votes = IntArray(n * k)
        for (t in fl.indices) { val l = fl[t]; for (e in 0..2) votes[idx[t * 3 + e] * k + l]++ }
        return IntArray(n) { v ->
            var best = 0
            for (l in 1 until k) if (votes[v * k + l] > votes[v * k + best]) best = l
            best
        }
    }

    // ------------------------------------------------------------------ k-means

    /** k-means++ then Lloyd iterations, on an evenly spread sample of the points. Centres, 3 per cluster. */
    internal fun kmeans(lab: FloatArray, n: Int, k: Int, seed: Long): FloatArray {
        if (n == 0) return FloatArray(3) { if (it == 0) 80f else 0f }
        val rnd = java.util.Random(seed)
        val m = minOf(n, SAMPLE)
        val pick = IntArray(m) { (it.toLong() * n / m).toInt() }
        val d2 = FloatArray(m) { Float.MAX_VALUE }
        val centres = FloatList()
        var first = pick[rnd.nextInt(m)]
        for (j in 0..2) centres.add(lab[first * 3 + j])
        while (centres.size / 3 < k) {
            val last = centres.size / 3 - 1
            var sum = 0.0
            for (i in 0 until m) {
                val p = pick[i] * 3
                val a = lab[p] - centres[last * 3]; val b = lab[p + 1] - centres[last * 3 + 1]; val cc = lab[p + 2] - centres[last * 3 + 2]
                val d = a * a + b * b + cc * cc
                if (d < d2[i]) d2[i] = d
                sum += d2[i]
            }
            // Every sample already sits on a centre: fewer colours than asked.
            if (sum < 1e-3) break
            var r = rnd.nextDouble() * sum
            var chosen = m - 1
            for (i in 0 until m) { r -= d2[i]; if (r <= 0) { chosen = i; break } }
            first = pick[chosen]
            for (j in 0..2) centres.add(lab[first * 3 + j])
        }
        val cen = centres.toArray()
        val kk = cen.size / 3
        val sum = DoubleArray(kk * 3); val cnt = IntArray(kk)
        val label = IntArray(m) { -1 }
        for (iter in 0 until ITERATIONS) {
            java.util.Arrays.fill(sum, 0.0); java.util.Arrays.fill(cnt, 0)
            var changed = 0
            for (i in 0 until m) {
                val p = pick[i] * 3
                val l = nearest(lab, p, cen, kk)
                if (l != label[i]) { changed++; label[i] = l }
                cnt[l]++; sum[l * 3] += lab[p].toDouble(); sum[l * 3 + 1] += lab[p + 1].toDouble(); sum[l * 3 + 2] += lab[p + 2].toDouble()
            }
            for (l in 0 until kk) if (cnt[l] > 0) for (j in 0..2) cen[l * 3 + j] = (sum[l * 3 + j] / cnt[l]).toFloat()
            if (changed == 0) break
        }
        // Clusters nobody joined are dropped.
        val keep = (0 until kk).filter { cnt[it] > 0 }
        return FloatArray(keep.size * 3) { cen[keep[it / 3] * 3 + it % 3] }
    }

    private fun nearest(lab: FloatArray, p: Int, cen: FloatArray, k: Int): Int {
        var best = 0; var bd = Float.MAX_VALUE
        for (l in 0 until k) {
            val a = lab[p] - cen[l * 3]; val b = lab[p + 1] - cen[l * 3 + 1]; val c = lab[p + 2] - cen[l * 3 + 2]
            val d = a * a + b * b + c * c
            if (d < bd) { bd = d; best = l }
        }
        return best
    }

    // ------------------------------------------------------------------ islands

    /**
     * Triangle neighbours across edges, CSR: neighbours of t are nb[start[t] until start[t + 1]].
     * Edges are found by sorting (edge, triangle) keys packed in one long, so no hash map of a
     * dense mesh's million edges.
     */
    internal class Adjacency(val start: IntArray, val nb: IntArray)

    internal fun adjacency(idx: IntArray, nv: Int): Adjacency {
        val nt = idx.size / 3
        val bits = max(1, 64 - java.lang.Long.numberOfLeadingZeros(max(nv, nt).toLong()))
        require(bits * 3 <= 63) { "mesh too large" }
        val keys = LongArray(nt * 3)
        for (t in 0 until nt) for (e in 0..2) {
            val a = idx[t * 3 + e]; val b = idx[t * 3 + (e + 1) % 3]
            val lo = minOf(a, b).toLong(); val hi = maxOf(a, b).toLong()
            keys[t * 3 + e] = (lo shl (2 * bits)) or (hi shl bits) or t.toLong()
        }
        keys.sort()
        val mask = (1L shl bits) - 1
        val deg = IntArray(nt + 1)
        // Runs of the same edge: each triangle neighbours the next one in the run (a non-manifold
        // edge with four triangles links them in a chain, which is enough for islands).
        var i = 0
        while (i < keys.size) {
            var j = i + 1
            while (j < keys.size && keys[j] ushr bits == keys[i] ushr bits) j++
            for (q in i until j - 1) { deg[(keys[q] and mask).toInt() + 1]++; deg[(keys[q + 1] and mask).toInt() + 1]++ }
            i = j
        }
        for (t in 0 until nt) deg[t + 1] += deg[t]
        val fill = deg.copyOf(nt)
        val nb = IntArray(deg[nt])
        i = 0
        while (i < keys.size) {
            var j = i + 1
            while (j < keys.size && keys[j] ushr bits == keys[i] ushr bits) j++
            for (q in i until j - 1) {
                val a = (keys[q] and mask).toInt(); val b = (keys[q + 1] and mask).toInt()
                nb[fill[a]++] = b; nb[fill[b]++] = a
            }
            i = j
        }
        return Adjacency(deg, nb)
    }

    /**
     * Islands (connected triangles of one label) under [minShare] of the total area take the label
     * they share most edges with. A few passes, since a merged island can make a bigger one.
     * Returns how many islands were merged.
     */
    internal fun mergeIslands(mesh: Mesh, fl: IntArray, k: Int, minShare: Float): Int {
        val nt = fl.size
        if (nt == 0) return 0
        val adj = adjacency(mesh.indices, mesh.vertexCount)
        val area = triangleAreas(mesh)
        val total = area.sum().coerceAtLeast(1e-12f)
        val limit = total * minShare
        val comp = IntArray(nt)
        val stack = IntArray(nt)
        val mark = IntArray(nt)
        var stamp = 0
        var mergedTotal = 0
        repeat(4) {
            // Connected components of equal label.
            java.util.Arrays.fill(comp, -1)
            val compArea = FloatList(); val compLabel = IntList(); val first = IntList()
            var nc = 0
            for (s in 0 until nt) {
                if (comp[s] >= 0) continue
                var sp = 0; stack[sp++] = s; comp[s] = nc
                var a = 0f
                while (sp > 0) {
                    val t = stack[--sp]; a += area[t]
                    for (q in adj.start[t] until adj.start[t + 1]) {
                        val u = adj.nb[q]
                        if (comp[u] < 0 && fl[u] == fl[s]) { comp[u] = nc; stack[sp++] = u }
                    }
                }
                compArea.add(a); compLabel.add(fl[s]); first.add(s); nc++
            }
            if (nc <= 1) return mergedTotal
            // Each small island: the label it borders most.
            val newLabel = IntArray(nc) { -1 }
            val border = IntArray(k)
            var merged = 0
            val lab = compLabel.toArray()
            val firstArr = first.toArray()
            for (ci in 0 until nc) {
                if (compArea[ci] >= limit) continue
                java.util.Arrays.fill(border, 0)
                // Walk the island again to count its border edges per neighbouring label.
                stamp++
                var sp = 0; stack[sp++] = firstArr[ci]; mark[firstArr[ci]] = stamp
                while (sp > 0) {
                    val t = stack[--sp]
                    for (q in adj.start[t] until adj.start[t + 1]) {
                        val u = adj.nb[q]
                        if (comp[u] == ci) { if (mark[u] != stamp) { mark[u] = stamp; stack[sp++] = u } }
                        else border[fl[u]]++
                    }
                }
                var best = -1
                for (l in 0 until k) if (l != lab[ci] && border[l] > 0 && (best < 0 || border[l] > border[best])) best = l
                if (best >= 0) { newLabel[ci] = best; merged++ }
            }
            if (merged == 0) return mergedTotal
            for (t in 0 until nt) { val nl = newLabel[comp[t]]; if (nl >= 0) fl[t] = nl }
            mergedTotal += merged
        }
        return mergedTotal
    }

    private fun triangleAreas(mesh: Mesh): FloatArray {
        val p = mesh.positions; val idx = mesh.indices
        return FloatArray(mesh.triangleCount) { t ->
            val a = idx[t * 3] * 3; val b = idx[t * 3 + 1] * 3; val c = idx[t * 3 + 2] * 3
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]; val vy = p[c + 1] - p[a + 1]; val vz = p[c + 2] - p[a + 2]
            val x = uy * vz - uz * vy; val y = uz * vx - ux * vz; val z = ux * vy - uy * vx
            0.5f * kotlin.math.sqrt(x * x + y * y + z * z)
        }
    }

    // ------------------------------------------------------------------ colour spaces (sRGB D65)

    private fun lin(c: Float): Float { val v = c.coerceIn(0f, 1f); return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f) }
    private fun gam(c: Float): Float { val v = c.coerceIn(0f, 1f); return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f }
    private fun f(t: Float) = if (t > 0.008856f) cbrt(t) else 7.787f * t + 16f / 116f
    private fun fi(t: Float) = if (t > 0.206893f) t * t * t else (t - 16f / 116f) / 7.787f

    internal fun toLab(r: Float, g: Float, b: Float, out: FloatArray, at: Int) {
        val R = lin(r); val G = lin(g); val B = lin(b)
        val x = (0.4124f * R + 0.3576f * G + 0.1805f * B) / 0.95047f
        val y = 0.2126f * R + 0.7152f * G + 0.0722f * B
        val z = (0.0193f * R + 0.1192f * G + 0.9505f * B) / 1.08883f
        val fx = f(x); val fy = f(y); val fz = f(z)
        out[at] = 116f * fy - 16f; out[at + 1] = 500f * (fx - fy); out[at + 2] = 200f * (fy - fz)
    }

    internal fun fromLab(l: Float, a: Float, b: Float, out: FloatArray) {
        val fy = (l + 16f) / 116f; val fx = fy + a / 500f; val fz = fy - b / 200f
        val x = fi(fx) * 0.95047f; val y = fi(fy); val z = fi(fz) * 1.08883f
        val R = 3.2406f * x - 1.5372f * y - 0.4986f * z
        val G = -0.9689f * x + 1.8758f * y + 0.0415f * z
        val B = 0.0557f * x - 0.2040f * y + 1.0570f * z
        out[0] = gam(R); out[1] = gam(G); out[2] = gam(B)
    }
}
