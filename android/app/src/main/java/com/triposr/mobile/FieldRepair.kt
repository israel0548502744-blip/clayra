package com.triposr.mobile

import java.util.BitSet
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * "Print mode": repairs the model's occupancy field before the surface is taken from it, so the
 * surface comes out closed, in one piece and with walls a printer can make (quality report ב3).
 *
 * The field is the grid the engines already hold (inside > 0, index (i * g + j) * g + k). All passes
 * work in place on it; besides it they take a few bit sets (g³ bits each, 2 MB at 257³) and one byte
 * per cell of the object's box for the distances, so the peak stays far below a second float grid.
 *
 * 1. Inside cavities: empty space the outside can't reach (through faces) becomes solid. That removes
 *    closed bubbles and the gap of double walls. An opening to the outside (a mug's inside) stays open.
 * 2. Floaters: solid pieces smaller than [keepShare] of the largest are emptied.
 * 3. Minimum wall: solid that no ball of the wall's size fits in (a morphological opening by exact
 *    distance transforms) is grown by half a wall on each side, smoothly (the field takes the distance).
 * 4. A light blur ([1, 2, 1] per axis) of the field, truncated to a few cells around the surface.
 * The grid's outer layer stays outside, so the surface stays closed.
 */
object FieldRepair {
    class Report(
        val cavities: Int, val cavityCells: Int, val floaters: Int, val floaterCells: Int,
        val thinCells: Int, val addedCells: Int, val wallCells: Float, val mmPerCell: Float, val seconds: Float,
        val stages: String = "",
    ) {
        override fun toString() = "cavities %d (%d cells), floaters %d (%d cells), thin %d cells, added %d cells, wall %.2f cells at %.3f mm/cell, %.2fs (%s)"
            .format(java.util.Locale.US, cavities, cavityCells, floaters, floaterCells, thinCells, addedCells, wallCells, mmPerCell, seconds, stages)
    }

    /**
     * Repairs [field] (a [g]³ grid, inside > 0) in place.
     * @param wallMm the thinnest wall the printer makes (1.2 mm FDM, 0.5 mm resin).
     * @param heightMm the printed height along [upAxis] (0 = i, 1 = j, 2 = k); null = the longest side is [longestMm].
     */
    fun repair(field: FloatArray, g: Int, wallMm: Float, heightMm: Float? = null, longestMm: Float = 100f, upAxis: Int = 1,
               keepShare: Float = 0.1f, smooth: Boolean = true, cancelled: () -> Boolean = { false }): Report {
        val t0 = System.nanoTime()
        val n = g * g * g
        require(field.size >= n) { "field ${field.size} < ${g}³" }
        val s = surfaceSlope(field, g)
        val solid = BitSet(n)
        val lo = IntArray(3) { g }; val hi = IntArray(3) { -1 }
        for (i in 1 until g - 1) for (j in 1 until g - 1) {
            val row = (i * g + j) * g
            for (k in 1 until g - 1) if (field[row + k] > 0f) {
                solid.set(row + k)
                if (i < lo[0]) lo[0] = i; if (i > hi[0]) hi[0] = i
                if (j < lo[1]) lo[1] = j; if (j > hi[1]) hi[1] = j
                if (k < lo[2]) lo[2] = k; if (k > hi[2]) hi[2] = k
            }
        }
        if (solid.isEmpty) return Report(0, 0, 0, 0, 0, 0, 0f, 0f, 0f)
        val queue = Queue()
        val stages = StringBuilder()
        var tStage = System.nanoTime()
        fun stage(name: String) { val t = System.nanoTime(); stages.append(" ").append(name).append("=%.2f".format(java.util.Locale.US, (t - tStage) / 1e9)); tStage = t }

        // 1. Outside: empty cells reachable from the border through faces; the rest of the empty is cavity.
        // Everything beyond the object's box is outside, so the fill runs in the box grown by one cell.
        val b0 = IntArray(3) { lo[it] - 1 }; val b1 = IntArray(3) { hi[it] + 1 }  // within the grid: the border is never solid
        val outside = BitSet(n)
        fun pushOut(q: Int) { if (!solid[q] && !outside[q]) { outside.set(q); queue.push(q) } }
        for (i in b0[0]..b1[0]) for (j in b0[1]..b1[1]) for (k in b0[2]..b1[2])
            if (i == b0[0] || j == b0[1] || k == b0[2] || i == b1[0] || j == b1[1] || k == b1[2]) pushOut((i * g + j) * g + k)
        while (queue.size > 0) {
            val q = queue.pop()
            val k = q % g; val j = q / g % g; val i = q / (g * g)
            if (i > b0[0]) pushOut(q - g * g); if (i < b1[0]) pushOut(q + g * g)
            if (j > b0[1]) pushOut(q - g); if (j < b1[1]) pushOut(q + g)
            if (k > b0[2]) pushOut(q - 1); if (k < b1[2]) pushOut(q + 1)
        }
        if (cancelled()) throw java.util.concurrent.CancellationException()
        var cavities = 0; var cavityCells = 0
        for (i in lo[0]..hi[0]) for (j in lo[1]..hi[1]) for (k in lo[2]..hi[2]) {
            val q0 = (i * g + j) * g + k
            if (solid[q0] || outside[q0]) continue
            // One cavity: fill it (solid set, field positive). It can't reach the box's edge.
            cavities++
            solid.set(q0); queue.push(q0)
            while (queue.size > 0) {
                val c = queue.pop(); cavityCells++
                field[c] = max(field[c], s)
                neighbours6(c, g) { m -> if (!solid[m] && !outside[m]) { solid.set(m); queue.push(m) } }
            }
        }
        stage("fill")

        // 2. Solid pieces (through faces, edges and corners); the small ones are emptied.
        val seen = outside.also { it.clear() }  // reused: the outside set is not needed any more
        val seeds = IntList(); val sizes = IntList()
        run {
            var q = solid.nextSetBit(0)
            while (q >= 0) {
                if (!seen[q]) {
                    var size = 0
                    seen.set(q); queue.push(q)
                    while (queue.size > 0) {
                        size++
                        neighbours26(queue.pop(), g) { m -> if (solid[m] && !seen[m]) { seen.set(m); queue.push(m) } }
                    }
                    seeds.add(q); sizes.add(size)
                }
                q = solid.nextSetBit(q + 1)
            }
        }
        val sz = sizes.toArray(); val sd = seeds.toArray()
        val largest = sz.maxOrNull() ?: 0
        var floaters = 0; var floaterCells = 0
        for (p in sz.indices) if (sz[p] < largest * keepShare) {
            floaters++
            solid.clear(sd[p]); queue.push(sd[p])
            while (queue.size > 0) {
                val c = queue.pop(); floaterCells++
                field[c] = min(field[c], -s)
                neighbours26(c, g) { m -> if (solid[m]) { solid.clear(m); queue.push(m) } }
            }
        }
        if (cancelled()) throw java.util.concurrent.CancellationException()

        stage("parts")

        // 3. Minimum wall, in cells at the print size (the box again, without the dropped pieces).
        lo.fill(g); hi.fill(-1)
        run {
            var q = solid.nextSetBit(0)
            while (q >= 0) {
                val i = q / (g * g); val j = q / g % g; val k = q % g
                if (i < lo[0]) lo[0] = i; if (i > hi[0]) hi[0] = i
                if (j < lo[1]) lo[1] = j; if (j > hi[1]) hi[1] = j
                if (k < lo[2]) lo[2] = k; if (k > hi[2]) hi[2] = k
                q = solid.nextSetBit(q + 1)
            }
        }
        val extent = IntArray(3) { (hi[it] - lo[it] + 1).coerceAtLeast(1) }
        val mmPerCell = if (heightMm != null) heightMm / extent[upAxis] else longestMm / extent.max()
        val wallCells = wallMm / mmPerCell
        var thinCells = 0; var addedCells = 0
        // At least 2 cells even when the wall is under a cell: a one-cell sheet comes out of the surface
        // with spots of no thickness at all (and the blur would thin it further).
        val need = ceil(wallCells - 0.2f).toInt().coerceIn(2, MAX_WALL_CELLS)
        run {
            val dReq = need / 2 + 1                     // a ball centre needs this far to the outside
            val rAdd = need / 2f + 0.25f                // thin parts grow to this far around them
            val margin = ceil(rAdd).toInt() + 3
            val box = Box(IntArray(3) { max(0, lo[it] - margin) }, IntArray(3) { min(g - 1, hi[it] + margin) }, g)
            val dist = ByteArray(box.size)
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
            // a. Distance from each solid cell to the nearest empty one.
            box.edt(dist, threads) { !solid[it] }
            // b. Centres: cells deep enough for a ball of the wall; then everything within reach of one.
            val mark = seen.also { it.clear() }
            box.forEach { q, b -> if (solid[q] && (dist[b].toInt() and 0xFF) >= dReq * dReq) mark.set(q) }
            box.edt(dist, threads) { mark[it] }
            mark.clear()
            box.forEach { q, b -> if (solid[q] && (dist[b].toInt() and 0xFF) > dReq * dReq) { mark.set(q); thinCells++ } }
            if (cancelled()) throw java.util.concurrent.CancellationException()
            // c. The thin cells grow by half a wall: the field takes the distance to them (in cells, scaled).
            if (thinCells > 0) {
                box.edt(dist, threads) { mark[it] }
                val reach = (rAdd + 2f) * (rAdd + 2f)
                box.forEach { q, b ->
                    val d2 = dist[b].toInt() and 0xFF
                    if (d2 < reach) {
                        val v = s * (rAdd - sqrt(d2.toFloat()))
                        if (v > field[q]) {
                            if (field[q] <= 0f && v > 0f) addedCells++
                            field[q] = v
                        }
                    }
                }
            }
        }
        if (cancelled()) throw java.util.concurrent.CancellationException()
        stage("wall")

        // 4. A light blur, on the field truncated to two cells' worth of slope, in the box where the
        // surface can be (cells farther out keep their values: the surface doesn't read them).
        if (smooth && hi[0] >= 0) {
            val m = MAX_WALL_CELLS / 2 + 4
            blur(field, g, 2f * s, IntArray(3) { max(0, lo[it] - m) }, IntArray(3) { min(g - 1, hi[it] + m) })
        }
        // The outer layer stays outside, so the surface is closed.
        for (a in 0 until g) for (b in 0 until g) for (q in intArrayOf((0 * g + a) * g + b, ((g - 1) * g + a) * g + b,
                (a * g + 0) * g + b, (a * g + g - 1) * g + b, (a * g + b) * g, (a * g + b) * g + g - 1))
            if (field[q] > 0f) field[q] = -1e-3f
        stage("blur")
        return Report(cavities, cavityCells, floaters, floaterCells, thinCells, addedCells, wallCells, mmPerCell,
            ((System.nanoTime() - t0) / 1e9).toFloat(), stages.toString().trim())
    }

    /** What the last generation's repair did (shown by the print wizard), null when print mode was off. */
    @Volatile var last: Report? = null

    /**
     * The engines' hook, right before the surface is taken: repairs [field] when print mode is on
     * (PrintPrefs), at the print height and process the user chose. A failure leaves the field as it was
     * left by the passes that ran (still a valid field) and is only logged.
     */
    fun forPrint(ctx: android.content.Context, field: FloatArray, g: Int, upAxis: Int, tag: String) {
        last = null
        if (!PrintPrefs.printMode(ctx)) return
        val process = PrintPrefs.process(ctx)
        runCatching {
            repair(field, g, process.wallMm, heightMm = PrintPrefs.heightMm(ctx), longestMm = Printability.TARGET_MM, upAxis = upAxis)
        }.onSuccess { r ->
            last = r
            CrashLog.log("${tag} print mode (${process.name}, wall ${process.wallMm} mm): ${r}")
        }.onFailure { CrashLog.error("${tag} print mode repair", it) }
    }

    /** Thicker walls than this many cells are not asked for (a tiny print of a 257³ grid). */
    const val MAX_WALL_CELLS = 24

    /**
     * How much the field changes per cell across the surface: the median jump over sign-changing
     * edges along k (sampled). Logits and densities have different scales; this makes them comparable.
     */
    internal fun surfaceSlope(field: FloatArray, g: Int): Float {
        val jumps = FloatList()
        val stride = max(1, g / 64)
        var i = 0
        while (i < g) {
            var j = 0
            while (j < g) {
                val base = (i * g + j) * g
                for (k in 0 until g - 1) {
                    val a = field[base + k]; val b = field[base + k + 1]
                    if ((a > 0f) != (b > 0f)) jumps.add(kotlin.math.abs(a - b))
                }
                j += stride
            }
            i += stride
        }
        if (jumps.size == 0) return 1f
        val a = jumps.toArray(); a.sort()
        return a[a.size / 2].coerceAtLeast(1e-4f)
    }

    /** In place, in the box [lo]..[hi]: [1, 2, 1] / 4 along each axis, of the field clamped to ±[cap]. */
    internal fun blur(field: FloatArray, g: Int, cap: Float, lo: IntArray = IntArray(3), hi: IntArray = IntArray(3) { g - 1 }) {
        for (i in lo[0]..hi[0]) for (j in lo[1]..hi[1]) {
            val row = (i * g + j) * g
            for (k in lo[2]..hi[2]) field[row + k] = field[row + k].coerceIn(-cap, cap)
        }
        val line = FloatArray(g)
        for (axis in 0..2) {
            val stride = when (axis) { 0 -> g * g; 1 -> g; else -> 1 }
            // The two other axes, and the run along this one.
            val (a0, a1) = if (axis == 0) lo[1] to hi[1] else lo[0] to hi[0]
            val (c0, c1) = if (axis == 2) lo[1] to hi[1] else lo[2] to hi[2]
            val t0 = lo[axis]; val t1 = hi[axis]
            for (a in a0..a1) for (c in c0..c1) {
                val start = when (axis) { 0 -> a * g + c; 1 -> a * g * g + c; else -> (a * g + c) * g }
                for (t in t0..t1) line[t] = field[start + t * stride]
                for (t in max(1, t0 + 1)..min(g - 2, t1 - 1)) field[start + t * stride] = 0.25f * (line[t - 1] + 2f * line[t] + line[t + 1])
            }
        }
    }

    private inline fun neighbours6(q: Int, g: Int, f: (Int) -> Unit) {
        val k = q % g; val j = q / g % g; val i = q / (g * g)
        if (i > 0) f(q - g * g); if (i < g - 1) f(q + g * g)
        if (j > 0) f(q - g); if (j < g - 1) f(q + g)
        if (k > 0) f(q - 1); if (k < g - 1) f(q + 1)
    }

    private inline fun neighbours26(q: Int, g: Int, f: (Int) -> Unit) {
        val k = q % g; val j = q / g % g; val i = q / (g * g)
        for (di in -1..1) {
            val ii = i + di; if (ii < 0 || ii >= g) continue
            for (dj in -1..1) {
                val jj = j + dj; if (jj < 0 || jj >= g) continue
                for (dk in -1..1) {
                    val kk = k + dk; if (kk < 0 || kk >= g) continue
                    if (di == 0 && dj == 0 && dk == 0) continue
                    f((ii * g + jj) * g + kk)
                }
            }
        }
    }

    /** A growing ring buffer of cell ids. */
    private class Queue {
        var data = IntArray(1 shl 14); var head = 0; var size = 0
        fun push(x: Int) {
            if (size == data.size) {
                val bigger = IntArray(data.size * 2)
                for (m in 0 until size) bigger[m] = data[(head + m) % data.size]
                data = bigger; head = 0
            }
            data[(head + size) % data.size] = x; size++
        }
        fun pop(): Int { val x = data[head]; head = (head + 1) % data.size; size--; return x }
    }

    /**
     * A sub-box of the grid with its own byte per cell: squared distances in cells, 255 = 255 or more
     * (16 cells). Exact Euclidean distance transform (Felzenszwalb and Huttenlocher), one axis at a time.
     */
    internal class Box(val lo: IntArray, val hi: IntArray, val g: Int) {
        val nx = hi[0] - lo[0] + 1; val ny = hi[1] - lo[1] + 1; val nz = hi[2] - lo[2] + 1
        val size = nx * ny * nz

        inline fun forEach(f: (q: Int, b: Int) -> Unit) {
            var b = 0
            for (x in 0 until nx) for (y in 0 until ny) {
                val row = ((lo[0] + x) * g + lo[1] + y) * g + lo[2]
                for (z in 0 until nz) { f(row + z, b); b++ }
            }
        }

        /** [out] = squared distance to the nearest cell where [source] holds (capped at 255); lines split over [threads]. */
        fun edt(out: ByteArray, threads: Int = 1, source: (Int) -> Boolean) {
            forEach { q, b -> out[b] = if (source(q)) 0 else -1 }
            // Along z: plain distances along each row.
            parallel(nx, threads) { x0, x1 ->
                val f = IntArray(nz)
                for (x in x0 until x1) for (y in 0 until ny) {
                    val base = (x * ny + y) * nz
                    var last = -100_000
                    for (z in 0 until nz) { if (out[base + z].toInt() == 0) last = z; f[z] = z - last }
                    last = 100_000
                    for (z in nz - 1 downTo 0) {
                        if (out[base + z].toInt() == 0) last = z
                        val dd = min(f[z], last - z)
                        out[base + z] = if (dd >= 16) -1 else (dd * dd).toByte()
                    }
                }
            }
            // Along y, then x: lower envelope of parabolas.
            for (axis in 1 downTo 0) {
                val n = if (axis == 1) ny else nx
                val stride = if (axis == 1) nz else ny * nz
                val outer = if (axis == 1) nx else ny
                parallel(outer, threads) { a0, a1 ->
                    val f = IntArray(n); val d = IntArray(n); val v = IntArray(n); val zz = FloatArray(n + 1)
                    for (a in a0 until a1) for (z in 0 until nz) {
                        val start = if (axis == 1) a * ny * nz + z else a * nz + z
                        var any = false
                        for (t in 0 until n) { val x = out[start + t * stride].toInt() and 0xFF; f[t] = x; if (x != 255) any = true }
                        if (!any) continue
                        envelope(f, n, d, v, zz)
                        for (t in 0 until n) out[start + t * stride] = if (d[t] >= 255) -1 else d[t].toByte()
                    }
                }
            }
        }

        /** [body] on slices of 0 until [count], on up to [threads] threads. */
        private fun parallel(count: Int, threads: Int, body: (Int, Int) -> Unit) {
            val t = threads.coerceIn(1, count.coerceAtLeast(1))
            if (t == 1) { body(0, count); return }
            val slab = (count + t - 1) / t
            val pool = java.util.concurrent.Executors.newFixedThreadPool(t)
            try {
                (0 until t).map { k -> pool.submit { body(k * slab, min(count, (k + 1) * slab)) } }.forEach { it.get() }
            } finally { pool.shutdown() }
        }

        private fun envelope(f: IntArray, n: Int, d: IntArray, v: IntArray, z: FloatArray) {
            var k = 0
            v[0] = 0; z[0] = Float.NEGATIVE_INFINITY; z[1] = Float.POSITIVE_INFINITY
            for (q in 1 until n) {
                var s: Float
                while (true) {
                    val p = v[k]
                    s = ((f[q] + q * q) - (f[p] + p * p)).toFloat() / (2 * (q - p))
                    if (s <= z[k]) k-- else break   // z[0] is -inf, so k never goes below 0
                }
                k++
                v[k] = q; z[k] = s; z[k + 1] = Float.POSITIVE_INFINITY
            }
            k = 0
            for (q in 0 until n) {
                while (z[k + 1] < q) k++
                val p = v[k]
                d[q] = (q - p) * (q - p) + f[p]
            }
        }
    }
}
