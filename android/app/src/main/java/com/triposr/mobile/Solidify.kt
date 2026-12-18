package com.triposr.mobile

import java.util.BitSet
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Makes a model printable whatever state its surface is in: closed, one piece of solid, and no wall
 * thinner than [wallMm] at the size it will be printed.
 *
 * The models come from a voxel field whose walls are often a single cell thick (a mug's side, a
 * leaf, a thin handle). Joining loose corners and closing holes keeps such a wall at about 0.05 mm,
 * which no printer can make. Here the solid is rebuilt instead: every point closer than half the
 * wall to the surface becomes solid, together with whatever that encloses, and the new surface is
 * taken where that solid ends. Thin walls grow to the full wall; thick parts grow by half a wall
 * on each side, which the print size then scales back out. Gaps narrower than the wall close up.
 *
 * The surface is extracted with Surface Nets after the solid is made free of the corner shapes
 * that give an edge four faces or a corner two fans, so the result is a closed manifold.
 */
object Solidify {
    class Result(val mesh: Mesh, val wallMm: Float, val cellMm: Float, val seconds: Float)

    /**
     * @param sizeMm the longest side the model is printed at (what the print check uses).
     * @param maxTriangles the most triangles the new surface may have (the device profile's limit).
     */
    fun run(src: Mesh, sizeMm: Float, wallMm: Float = 1.2f, maxTriangles: Int = 600_000,
            threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
            progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): Result {
        val t0 = System.nanoTime()
        val p = src.positions; val tri = src.indices
        val nt = tri.size / 3
        require(nt > 0) { "empty model" }
        val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
        for (v in tri) for (c in 0..2) { lo[c] = min(lo[c], p[v * 3 + c]); hi[c] = max(hi[c], p[v * 3 + c]) }
        val longest = max(hi[0] - lo[0], max(hi[1] - lo[1], hi[2] - lo[2])).coerceAtLeast(1e-6f)
        val mmPerUnit = sizeMm / longest
        var area = 0.0
        for (t in 0 until nt) area += triArea(p, tri[t * 3], tri[t * 3 + 1], tri[t * 3 + 2])
        val areaMm = area * mmPerUnit * mmPerUnit

        // Cell size from the surface it will carry. A first guess from the model's area; when the
        // solid's surface turns out larger (thin walls get two sides), the cells grow and it is redone.
        val maxQuads = maxTriangles / 2 * 9 / 10
        var hMm = max(0.25, sqrt(areaMm / maxQuads)).toFloat()
        var g: Grid
        var attempt = 0
        while (true) {
            g = build(p, tri, lo, hi, mmPerUnit, hMm, wallMm, threads, progress, cancelled)
            if (g.surfaceCells <= maxQuads * 11 / 10 || attempt == 2) break
            hMm *= sqrt(g.surfaceCells.toFloat() / maxQuads) * 1.03f
            attempt++
        }
        val h = g.h; val r = g.r; val far = g.far; val org = g.org
        val nx = g.nx; val ny = g.ny; val nz = g.nz
        val dist = g.dist; val outside = g.outside; val filled = g.filled; val rMm = g.rMm
        hMm = g.hMm
        fun at(i: Int, j: Int, k: Int) = (i * ny + j) * nz + k
        fun d(id: Int) = (dist[id].toInt() and 0xFF) * far / 254f

        // 4. Surface Nets on the solid. The field is the distance beyond half a wall: negative outside.
        val eps = 0.02f * h
        fun f(id: Int): Float = if (outside[id]) r - d(id) else max(r - d(id), eps)
        val cx = nx - 1; val cy = ny - 1; val cz = nz - 1
        // Vertex of each surface cell: an open-addressed table, so only surface cells take memory.
        var cap = 1024; while (cap < g.surfaceCells * 2) cap = cap shl 1
        val keys = IntArray(cap) { -1 }; val vals = IntArray(cap)
        fun slot(key: Int): Int { var s = (key * -0x61c88647) ushr 1 and (cap - 1); while (keys[s] != -1 && keys[s] != key) s = (s + 1) and (cap - 1); return s }
        fun cell(i: Int, j: Int, k: Int) = (i * cy + j) * cz + k
        val pos = FloatList()
        val v = FloatArray(8)
        for (i in 0 until cx) for (j in 0 until cy) for (k in 0 until cz) {
            var mask = 0
            for (c in 0..7) {
                val id = at(i + (c and 1), j + (c shr 1 and 1), k + (c shr 2 and 1))
                if (!outside[id]) mask = mask or (1 shl c)
            }
            if (mask == 0 || mask == 0xFF) continue
            for (c in 0..7) v[c] = f(at(i + (c and 1), j + (c shr 1 and 1), k + (c shr 2 and 1)))
            var sx = 0f; var sy = 0f; var sz = 0f; var cnt = 0
            for (e in EDGES) {
                val a = e[0]; val b = e[1]
                if ((mask shr a and 1) == (mask shr b and 1)) continue
                val t = (v[a] / (v[a] - v[b])).coerceIn(0f, 1f)
                sx += (a and 1) + t * ((b and 1) - (a and 1))
                sy += (a shr 1 and 1) + t * ((b shr 1 and 1) - (a shr 1 and 1))
                sz += (a shr 2 and 1) + t * ((b shr 2 and 1) - (a shr 2 and 1))
                cnt++
            }
            val sl = slot(cell(i, j, k)); keys[sl] = cell(i, j, k); vals[sl] = pos.size / 3
            // Kept just inside its own cell: two cells whose crossings all lie on the face between them
            // would otherwise get the same point, and the print check merges equal points.
            pos.add(org[0] + (i + 0.02f + 0.96f * sx / cnt) * h)
            pos.add(org[1] + (j + 0.02f + 0.96f * sy / cnt) * h)
            pos.add(org[2] + (k + 0.02f + 0.96f * sz / cnt) * h)
        }
        val idx = IntList()
        fun quad(a: Int, b: Int, c: Int, d: Int, flip: Boolean) {
            // Split along the shorter diagonal: fewer slivers.
            val ac = len2(pos, a, c); val bd = len2(pos, b, d)
            if (ac <= bd) {
                if (!flip) { idx.add(a); idx.add(b); idx.add(c); idx.add(a); idx.add(c); idx.add(d) }
                else { idx.add(a); idx.add(c); idx.add(b); idx.add(a); idx.add(d); idx.add(c) }
            } else {
                if (!flip) { idx.add(b); idx.add(c); idx.add(d); idx.add(b); idx.add(d); idx.add(a) }
                else { idx.add(b); idx.add(d); idx.add(c); idx.add(b); idx.add(a); idx.add(d) }
            }
        }
        fun cv(i: Int, j: Int, k: Int) = vals[slot(cell(i, j, k))]
        for (i in 0 until nx) for (j in 0 until ny) for (k in 0 until nz) {
            val in0 = !outside[at(i, j, k)]
            if (i < cx && j in 1 until cy && k in 1 until cz && in0 != !outside[at(i + 1, j, k)])
                quad(cv(i, j - 1, k - 1), cv(i, j, k - 1), cv(i, j, k), cv(i, j - 1, k), !in0)
            if (j < cy && i in 1 until cx && k in 1 until cz && in0 != !outside[at(i, j + 1, k)])
                quad(cv(i - 1, j, k - 1), cv(i - 1, j, k), cv(i, j, k), cv(i, j, k - 1), !in0)
            if (k < cz && i in 1 until cx && j in 1 until cy && in0 != !outside[at(i, j, k + 1)])
                quad(cv(i - 1, j - 1, k), cv(i, j - 1, k), cv(i, j, k), cv(i - 1, j, k), !in0)
        }
        progress(0.95f)
        val (positions, indices) = dropSpecks(pos.toArray(), idx.toArray())
        val colors = nearestColors(src, positions, h * 2f)
        val mesh = Mesh(positions, MeshTools.normals(positions, indices), colors, indices).also { it.sizeMm = src.sizeMm }
        CrashLog.log("Solidify: cell %.2f mm, wall %.2f mm, grid %dx%dx%d, %d corners filled, %d triangles in %.1fs"
            .format(hMm, 2 * rMm, nx, ny, nz, filled, mesh.triangleCount, (System.nanoTime() - t0) / 1e9))
        progress(1f)
        return Result(mesh, 2 * rMm, hMm, ((System.nanoTime() - t0) / 1e9).toFloat())
    }

    /**
     * Drops pieces under 2% of the largest one: specks the model left around itself grow into small
     * balls here, which the print check would drop anyway. Whole closed pieces go, so it stays closed.
     */
    private fun dropSpecks(pos: FloatArray, idx: IntArray): Pair<FloatArray, IntArray> {
        val nv = pos.size / 3; val nt = idx.size / 3
        val parent = IntArray(nv) { it }
        fun find(x: Int): Int { var a = x; while (parent[a] != a) { parent[a] = parent[parent[a]]; a = parent[a] }; return a }
        for (t in 0 until nt) {
            val a = find(idx[t * 3]); val b = find(idx[t * 3 + 1]); val c = find(idx[t * 3 + 2])
            parent[b] = a; parent[find(c)] = a
        }
        val count = IntArray(nv)
        for (t in 0 until nt) count[find(idx[t * 3])]++
        val biggest = count.maxOrNull() ?: 0
        val keepTri = BooleanArray(nt) { count[find(idx[it * 3])] * 50 >= biggest }
        if (keepTri.all { it }) return pos to idx
        val map = IntArray(nv) { -1 }
        val newPos = FloatList(); val newIdx = IntList()
        for (t in 0 until nt) if (keepTri[t]) for (c in 0..2) {
            val v = idx[t * 3 + c]
            if (map[v] < 0) { map[v] = newPos.size / 3; newPos.add(pos[v * 3]); newPos.add(pos[v * 3 + 1]); newPos.add(pos[v * 3 + 2]) }
            newIdx.add(map[v])
        }
        return newPos.toArray() to newIdx.toArray()
    }

    private class Grid(val nx: Int, val ny: Int, val nz: Int, val org: FloatArray, val h: Float, val r: Float,
                       val far: Float, val hMm: Float, val rMm: Float, val dist: ByteArray, val outside: BitSet,
                       val filled: Int, val surfaceCells: Int)

    /** Steps 1-3 at a cell of [hMm0]: distances, the solid, and its manifold fix. */
    private fun build(p: FloatArray, tri: IntArray, lo: FloatArray, hi: FloatArray, mmPerUnit: Float, hMm0: Float,
                      wallMm: Float, threads: Int, progress: (Float) -> Unit, cancelled: () -> Boolean): Grid {
        val nt = tri.size / 3
        var hMm = hMm0
        // The wall needs at least 1.2 cells on each side.
        var rMm = max(wallMm / 2f, 1.2f * hMm)
        var dims: IntArray
        while (true) {
            val pad = rMm + 3f * hMm
            dims = IntArray(3) { ceil(((hi[it] - lo[it]) * mmPerUnit + 2 * pad) / hMm).toInt() + 1 }
            if (dims[0].toLong() * dims[1] * dims[2] <= 48_000_000L) break
            hMm *= 1.1f; rMm = max(wallMm / 2f, 1.2f * hMm)
        }
        val h = hMm / mmPerUnit; val r = rMm / mmPerUnit
        val far = r + 1.5f * h                       // distances are worked out up to here
        val org = FloatArray(3) { lo[it] - (rMm + 3f * hMm) / mmPerUnit }
        val nx = dims[0]; val ny = dims[1]; val nz = dims[2]
        val n = nx * ny * nz
        fun at(i: Int, j: Int, k: Int) = (i * ny + j) * nz + k

        // 1. Distance to the surface, 0..254 for 0..far, 255 beyond: one slab of x per thread.
        val dist = ByteArray(n) { -1 }
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val slab = (nx + threads - 1) / threads
            val done = java.util.concurrent.atomic.AtomicInteger()
            val jobs = (0 until threads).map { s ->
                Callable {
                    val x0 = s * slab; val x1 = min(nx, x0 + slab)
                    val q = FloatArray(3)
                    for (t in 0 until nt) {
                        if (t and 4095 == 0) {
                            if (cancelled()) return@Callable
                            if (s == 0) progress(0.7f * done.addAndGet(4096 * threads).coerceAtMost(nt * threads) / (nt.toFloat() * threads))
                        }
                        val a = tri[t * 3]; val b = tri[t * 3 + 1]; val c = tri[t * 3 + 2]
                        val bxLo = min(p[a * 3], min(p[b * 3], p[c * 3])) - far
                        val bxHi = max(p[a * 3], max(p[b * 3], p[c * 3])) + far
                        val i0 = max(x0, ceil((bxLo - org[0]) / h).toInt()); val i1 = min(x1 - 1, floor((bxHi - org[0]) / h).toInt())
                        if (i0 > i1) continue
                        val j0 = max(0, ceil((min(p[a * 3 + 1], min(p[b * 3 + 1], p[c * 3 + 1])) - far - org[1]) / h).toInt())
                        val j1 = min(ny - 1, floor((max(p[a * 3 + 1], max(p[b * 3 + 1], p[c * 3 + 1])) + far - org[1]) / h).toInt())
                        val k0 = max(0, ceil((min(p[a * 3 + 2], min(p[b * 3 + 2], p[c * 3 + 2])) - far - org[2]) / h).toInt())
                        val k1 = min(nz - 1, floor((max(p[a * 3 + 2], max(p[b * 3 + 2], p[c * 3 + 2])) + far - org[2]) / h).toInt())
                        // Plane of the triangle: points farther than [far] from it are skipped at once.
                        val ux = p[b * 3] - p[a * 3]; val uy = p[b * 3 + 1] - p[a * 3 + 1]; val uz = p[b * 3 + 2] - p[a * 3 + 2]
                        val vx = p[c * 3] - p[a * 3]; val vy = p[c * 3 + 1] - p[a * 3 + 1]; val vz = p[c * 3 + 2] - p[a * 3 + 2]
                        var mx = uy * vz - uz * vy; var my = uz * vx - ux * vz; var mz = ux * vy - uy * vx
                        val ml = sqrt(mx * mx + my * my + mz * mz)
                        val planar = ml > 1e-20f
                        if (planar) { mx /= ml; my /= ml; mz /= ml }
                        for (i in i0..i1) {
                            val x = org[0] + i * h
                            for (j in j0..j1) {
                                val y = org[1] + j * h
                                for (k in k0..k1) {
                                    val z = org[2] + k * h
                                    if (planar && Math.abs((x - p[a * 3]) * mx + (y - p[a * 3 + 1]) * my + (z - p[a * 3 + 2]) * mz) >= far) continue
                                    closest(x, y, z, p, a, b, c, q)
                                    val dx = x - q[0]; val dy = y - q[1]; val dz = z - q[2]
                                    val d = sqrt(dx * dx + dy * dy + dz * dz)
                                    if (d >= far) continue
                                    val code = (d / far * 254f).toInt()
                                    val id = at(i, j, k)
                                    if (code < (dist[id].toInt() and 0xFF)) dist[id] = code.toByte()
                                }
                            }
                        }
                    }
                }
            }
            pool.invokeAll(jobs).forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        if (cancelled()) throw java.util.concurrent.CancellationException()
        val rCode = (r / far * 254f).toInt()
        fun d(id: Int) = (dist[id].toInt() and 0xFF) * far / 254f

        // 2. Outside: everything farther than half a wall that can be reached from the grid's border.
        val outside = BitSet(n)
        run {
            var queue = IntArray(1 shl 16); var head = 0; var tail = 0; var size = 0
            fun push(id: Int) {
                if (outside[id] || (dist[id].toInt() and 0xFF) <= rCode) return
                outside.set(id)
                if (size == queue.size) {
                    val bigger = IntArray(queue.size * 2)
                    for (m in 0 until size) bigger[m] = queue[(head + m) % queue.size]
                    queue = bigger; head = 0; tail = size
                }
                queue[tail] = id; tail = (tail + 1) % queue.size; size++
            }
            for (i in 0 until nx) for (j in 0 until ny) for (k in 0 until nz)
                if (i == 0 || j == 0 || k == 0 || i == nx - 1 || j == ny - 1 || k == nz - 1) push(at(i, j, k))
            while (size > 0) {
                val id = queue[head]; head = (head + 1) % queue.size; size--
                val k = id % nz; val j = id / nz % ny; val i = id / (ny * nz)
                if (i > 0) push(id - ny * nz); if (i < nx - 1) push(id + ny * nz)
                if (j > 0) push(id - nz); if (j < ny - 1) push(id + nz)
                if (k > 0) push(id - 1); if (k < nz - 1) push(id + 1)
            }
        }
        progress(0.78f)

        // 3. No cell may have an edge with four faces or a corner with two fans: where a cell's
        // solid or empty corners are not joined along its edges, its least-empty corner is filled.
        val good = GOOD
        var filled = 0
        for (pass in 0 until 64) {
            var changed = 0
            for (i in 0 until nx - 1) for (j in 0 until ny - 1) for (k in 0 until nz - 1) {
                var mask = 0
                for (c in 0..7) if (!outside[at(i + (c and 1), j + (c shr 1 and 1), k + (c shr 2 and 1))]) mask = mask or (1 shl c)
                if (good[mask]) continue
                var best = -1; var bestD = -1
                for (c in 0..7) if (mask and (1 shl c) == 0) {
                    val id = at(i + (c and 1), j + (c shr 1 and 1), k + (c shr 2 and 1))
                    val dd = 255 - (dist[id].toInt() and 0xFF)
                    if (dd > bestD) { bestD = dd; best = id }
                }
                outside.clear(best); changed++
            }
            filled += changed
            if (changed == 0) break
        }
        if (cancelled()) throw java.util.concurrent.CancellationException()
        progress(0.85f)

        var surface = 0
        for (i in 0 until nx - 1) for (j in 0 until ny - 1) for (k in 0 until nz - 1) {
            var m = 0
            for (c in 0..7) if (!outside[at(i + (c and 1), j + (c shr 1 and 1), k + (c shr 2 and 1))]) m = m or (1 shl c)
            if (m != 0 && m != 0xFF) surface++
        }
        return Grid(nx, ny, nz, org, h, r, far, hMm, rMm, dist, outside, filled, surface)
    }

    // Corners c = x + 2y + 4z of a cell, and its twelve edges.
    private val EDGES = arrayOf(
        intArrayOf(0, 1), intArrayOf(2, 3), intArrayOf(4, 5), intArrayOf(6, 7),
        intArrayOf(0, 2), intArrayOf(1, 3), intArrayOf(4, 6), intArrayOf(5, 7),
        intArrayOf(0, 4), intArrayOf(1, 5), intArrayOf(2, 6), intArrayOf(3, 7),
    )
    private val FACES = arrayOf(
        intArrayOf(0, 2, 6, 4), intArrayOf(1, 3, 7, 5), intArrayOf(0, 1, 5, 4),
        intArrayOf(2, 3, 7, 6), intArrayOf(0, 1, 3, 2), intArrayOf(4, 5, 7, 6),
    )

    /** For each pattern of solid corners: true when Surface Nets makes a manifold patch of it. */
    private val GOOD = BooleanArray(256) { m -> joined(m) && joined(m.inv() and 0xFF) && FACES.none { f -> diagonal(m, f) } }

    private fun joined(m: Int): Boolean {
        if (m == 0) return true
        var seen = Integer.lowestOneBit(m)
        while (true) {
            var grow = seen
            for (e in EDGES) {
                val a = 1 shl e[0]; val b = 1 shl e[1]
                if (m and a != 0 && m and b != 0 && (seen and a != 0 || seen and b != 0)) grow = grow or a or b
            }
            if (grow == seen) return seen == m
            seen = grow
        }
    }

    private fun diagonal(m: Int, f: IntArray): Boolean {
        val s = IntArray(4) { m shr f[it] and 1 }
        return s[0] == s[2] && s[1] == s[3] && s[0] != s[1]
    }

    private fun triArea(p: FloatArray, a: Int, b: Int, c: Int): Double {
        val ux = p[b * 3] - p[a * 3]; val uy = p[b * 3 + 1] - p[a * 3 + 1]; val uz = p[b * 3 + 2] - p[a * 3 + 2]
        val vx = p[c * 3] - p[a * 3]; val vy = p[c * 3 + 1] - p[a * 3 + 1]; val vz = p[c * 3 + 2] - p[a * 3 + 2]
        val x = uy * vz - uz * vy; val y = uz * vx - ux * vz; val z = ux * vy - uy * vx
        return 0.5 * sqrt((x * x + y * y + z * z).toDouble())
    }

    private fun len2(pos: FloatList, a: Int, b: Int): Float {
        val dx = pos[a * 3] - pos[b * 3]; val dy = pos[a * 3 + 1] - pos[b * 3 + 1]; val dz = pos[a * 3 + 2] - pos[b * 3 + 2]
        return dx * dx + dy * dy + dz * dz
    }

    /** Closest point to (x, y, z) on triangle a-b-c (Ericson, Real-Time Collision Detection 5.1.5). */
    private fun closest(x: Float, y: Float, z: Float, p: FloatArray, a: Int, b: Int, c: Int, out: FloatArray) {
        val ax = p[a * 3]; val ay = p[a * 3 + 1]; val az = p[a * 3 + 2]
        val bx = p[b * 3]; val by = p[b * 3 + 1]; val bz = p[b * 3 + 2]
        val cx = p[c * 3]; val cy = p[c * 3 + 1]; val cz = p[c * 3 + 2]
        val abx = bx - ax; val aby = by - ay; val abz = bz - az
        val acx = cx - ax; val acy = cy - ay; val acz = cz - az
        val apx = x - ax; val apy = y - ay; val apz = z - az
        val d1 = abx * apx + aby * apy + abz * apz; val d2 = acx * apx + acy * apy + acz * apz
        if (d1 <= 0f && d2 <= 0f) { out[0] = ax; out[1] = ay; out[2] = az; return }
        val bpx = x - bx; val bpy = y - by; val bpz = z - bz
        val d3 = abx * bpx + aby * bpy + abz * bpz; val d4 = acx * bpx + acy * bpy + acz * bpz
        if (d3 >= 0f && d4 <= d3) { out[0] = bx; out[1] = by; out[2] = bz; return }
        val vc = d1 * d4 - d3 * d2
        if (vc <= 0f && d1 >= 0f && d3 <= 0f) {
            val t = d1 / (d1 - d3); out[0] = ax + t * abx; out[1] = ay + t * aby; out[2] = az + t * abz; return
        }
        val cpx = x - cx; val cpy = y - cy; val cpz = z - cz
        val d5 = abx * cpx + aby * cpy + abz * cpz; val d6 = acx * cpx + acy * cpy + acz * cpz
        if (d6 >= 0f && d5 <= d6) { out[0] = cx; out[1] = cy; out[2] = cz; return }
        val vb = d5 * d2 - d1 * d6
        if (vb <= 0f && d2 >= 0f && d6 <= 0f) {
            val t = d2 / (d2 - d6); out[0] = ax + t * acx; out[1] = ay + t * acy; out[2] = az + t * acz; return
        }
        val va = d3 * d6 - d5 * d4
        if (va <= 0f && d4 - d3 >= 0f && d5 - d6 >= 0f) {
            val t = (d4 - d3) / ((d4 - d3) + (d5 - d6))
            out[0] = bx + t * (cx - bx); out[1] = by + t * (cy - by); out[2] = bz + t * (cz - bz); return
        }
        val denom = va + vb + vc
        if (Math.abs(denom) < 1e-30f) { out[0] = ax; out[1] = ay; out[2] = az; return }
        val v = vb / denom; val w = vc / denom
        out[0] = ax + abx * v + acx * w; out[1] = ay + aby * v + acy * w; out[2] = az + abz * v + acz * w
    }

    /** Colour of the nearest vertex of [src] for each new vertex (grey where none is near). */
    private fun nearestColors(src: Mesh, out: FloatArray, cell: Float): FloatArray {
        val n = src.vertexCount; val sp = src.positions
        fun ci(x: Float) = floor(x / cell).toInt() + 1_000_000
        fun key(i: Int, j: Int, l: Int) = (i.toLong() shl 42) or (j.toLong() shl 21) or l.toLong()
        val grid = HashMap<Long, Int>(n)
        val next = IntArray(n)
        for (v in 0 until n) {
            val kk = key(ci(sp[v * 3]), ci(sp[v * 3 + 1]), ci(sp[v * 3 + 2]))
            next[v] = grid[kk] ?: -1
            grid[kk] = v
        }
        val colors = FloatArray(out.size) { 0.8f }
        for (v in 0 until out.size / 3) {
            val x = out[v * 3]; val y = out[v * 3 + 1]; val z = out[v * 3 + 2]
            val i0 = ci(x); val j0 = ci(y); val l0 = ci(z)
            var best = -1; var bestD = Float.MAX_VALUE
            for (r in 0..3) {
                for (dx in -r..r) for (dy in -r..r) for (dz in -r..r) {
                    if (maxOf(Math.abs(dx), Math.abs(dy), Math.abs(dz)) != r) continue
                    var c = grid[key(i0 + dx, j0 + dy, l0 + dz)] ?: continue
                    while (c >= 0) {
                        val ex = sp[c * 3] - x; val ey = sp[c * 3 + 1] - y; val ez = sp[c * 3 + 2] - z
                        val d = ex * ex + ey * ey + ez * ez
                        if (d < bestD) { bestD = d; best = c }
                        c = next[c]
                    }
                }
                if (best >= 0) break
            }
            if (best >= 0) System.arraycopy(src.colors, best * 3, colors, v * 3, 3)
        }
        return colors
    }
}
