package com.triposr.mobile

import android.content.Context
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** How the model is printed: the thinnest wall that process makes. */
enum class PrintProcess(val wallMm: Float) { FDM(1.2f), RESIN(0.5f) }

/** The print wizard's choices, kept for the next model (and read by print mode in the engines). */
object PrintPrefs {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Print mode: the engines repair the field for printing before taking the surface (FieldRepair). */
    fun printMode(ctx: Context) = prefs(ctx).getBoolean("print_mode", false)
    fun setPrintMode(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("print_mode", on).apply()
    fun process(ctx: Context) = runCatching { PrintProcess.valueOf(prefs(ctx).getString("print_process", "FDM")!!) }.getOrDefault(PrintProcess.FDM)
    fun setProcess(ctx: Context, p: PrintProcess) = prefs(ctx).edit().putString("print_process", p.name).apply()
    /** The last printed height the user typed; null = the default size (longest side [Printability.TARGET_MM]). */
    fun heightMm(ctx: Context): Float? = prefs(ctx).getFloat("print_height_mm", 0f).takeIf { it > 0f }
    fun setHeightMm(ctx: Context, mm: Float) = prefs(ctx).edit().putFloat("print_height_mm", mm).apply()
}

/**
 * The print wizard's geometry (pure, JVM-tested): the traffic light at a chosen size, the smallest
 * size where the walls pass, loose parts and what to do with each, a base, and the receipt.
 * Model space is the viewer's: +y up.
 */
object PrintFix {
    enum class Light { GREEN, ORANGE, RED }

    /** The light, the robust thinnest wall (2nd percentile) and the share of thin samples, at [scale] times the measured size. */
    class Check(val light: Light, val minWallMm: Float, val thinShare: Float)

    /**
     * [thickness]: wall thickness per vertex in mm at the size it was measured (Printability, NaN where
     * unknown); [scale]: the chosen size over that size. Walls grow with the print.
     */
    fun check(thickness: FloatArray, scale: Float, wallMm: Float, watertight: Boolean): Check {
        val t = thickness.filter { it.isFinite() }.map { it * scale }.sorted()
        if (t.isEmpty()) return Check(if (watertight) Light.ORANGE else Light.RED, Float.NaN, 0f)
        val minWall = t[(t.size * 0.02f).toInt().coerceAtMost(t.size - 1)]
        val thin = t.count { it < wallMm } / t.size.toFloat()
        val light = when {
            thin > 0.25f || (minWall < wallMm * 0.5f && thin > 0.05f) -> Light.RED
            minWall < wallMm || !watertight -> Light.ORANGE
            else -> Light.GREEN
        }
        return Check(light, minWall, thin)
    }

    /**
     * The smallest height (a multiple of [stepMm], at least [heightMm]) at which the thinnest walls
     * (the same 2nd percentile as [check]) reach [wallMm]; null when nothing was measured or it would
     * be taller than [maxMm] (then the walls need thickening instead).
     */
    fun suggestHeight(thickness: FloatArray, heightMm: Float, wallMm: Float, maxMm: Float = 400f, stepMm: Float = 5f): Float? {
        val t = thickness.filter { it.isFinite() && it > 0f }.sorted()
        if (t.isEmpty() || heightMm <= 0f) return null
        val m0 = t[(t.size * 0.02f).toInt().coerceAtMost(t.size - 1)]
        val need = heightMm * wallMm / m0
        val h = max(heightMm, ceil(need / stepMm - 1e-4f) * stepMm)
        return if (h > maxMm) null else h
    }

    // ------------------------------------------------------------------ loose parts

    /** A piece besides the main one: its triangles, its size against the main piece, and where it is. */
    class Part(val id: Int, val triangles: Int, val share: Float, val center: FloatArray, val gapShare: Float) {
        /** Big pieces are part of the object (a sword, a hand) and get joined; small ones are specks. */
        val connectByDefault get() = share >= 0.03f
    }

    /**
     * Piece of each triangle (vertices at the same position count as one), numbered by size: 0 is the
     * largest. Returns the numbers and how many pieces there are.
     */
    fun components(m: Mesh): Pair<IntArray, Int> {
        val tri = weld(m.positions, m.indices)
        val nv = (tri.maxOrNull() ?: -1) + 1
        val parent = IntArray(nv) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (t in 0 until tri.size / 3) {
            val a = find(tri[t * 3]); parent[find(tri[t * 3 + 1])] = a; parent[find(tri[t * 3 + 2])] = a
        }
        val count = HashMap<Int, Int>()
        for (t in 0 until tri.size / 3) { val r = find(tri[t * 3]); count[r] = (count[r] ?: 0) + 1 }
        val order = count.entries.sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key }).map { it.key }
        val rank = HashMap<Int, Int>(); order.forEachIndexed { i, r -> rank[r] = i }
        return IntArray(tri.size / 3) { rank[find(tri[it * 3])]!! } to order.size
    }

    /** The pieces besides the main one, largest first, leaving out specks under [minShare] of the main one. */
    fun parts(m: Mesh, minShare: Float = 0.002f, max: Int = 8): List<Part> {
        val (comp, n) = components(m)
        if (n <= 1) return emptyList()
        val tris = IntArray(n); for (c in comp) tris[c]++
        val (lo, hi) = bounds(m.positions)
        val size = (0..2).maxOf { hi[it] - lo[it] }.coerceAtLeast(1e-6f)
        val out = ArrayList<Part>()
        for (c in 1 until n) {
            val share = tris[c] / tris[0].toFloat()
            if (share < minShare || out.size >= max) continue
            val ctr = FloatArray(3); var k = 0
            for (t in comp.indices) if (comp[t] == c) for (e in 0..2) { val v = m.indices[t * 3 + e]; for (a in 0..2) ctr[a] += m.positions[v * 3 + a]; k++ }
            for (a in 0..2) ctr[a] /= k
            val gap = closestPair(m, comp, 0, c).let { (a, b) -> dist(m.positions, a, b) } / size
            out += Part(c, tris[c], share, ctr, gap)
        }
        return out
    }

    /** How many pieces under [minShare] there are (the specks [parts] leaves out; the fix drops them). */
    fun specks(m: Mesh, minShare: Float = 0.002f): Int {
        val (comp, n) = components(m)
        if (n <= 1) return 0
        val tris = IntArray(n); for (c in comp) tris[c]++
        return (1 until n).count { tris[it] / tris[0].toFloat() < minShare }
    }

    /**
     * [m] without the pieces in [delete] (numbers as [components] gives them) and with a rod of
     * [rodRadius] from each piece in [connect] to the main piece, across their closest points. The
     * rods overlap both, so rebuilding the solid (Solidify) makes one body of them.
     */
    fun applyParts(m: Mesh, delete: Set<Int>, connect: Set<Int>, rodRadius: Float): Mesh {
        val (comp, _) = components(m)
        val keep = IntList()
        for (t in comp.indices) if (comp[t] !in delete) { keep.add(m.indices[t * 3]); keep.add(m.indices[t * 3 + 1]); keep.add(m.indices[t * 3 + 2]) }
        var out = Mesh(m.positions, m.normals, m.colors, keep.toArray())
        for (c in connect) {
            if (c == 0 || c in delete) continue
            val (a, b) = closestPair(m, comp, 0, c)
            val pa = FloatArray(3) { m.positions[a * 3 + it] }; val pb = FloatArray(3) { m.positions[b * 3 + it] }
            val color = FloatArray(3) { (m.colors[a * 3 + it] + m.colors[b * 3 + it]) / 2 }
            out = merge(out, rod(pa, pb, rodRadius, color))
        }
        return out
    }

    /** Vertex of piece [ca] and vertex of piece [cb] closest to each other (subsampled for large pieces). */
    fun closestPair(m: Mesh, comp: IntArray, ca: Int, cb: Int): Pair<Int, Int> {
        fun verts(c: Int, cap: Int): IntArray {
            val s = java.util.BitSet(m.vertexCount)
            for (t in comp.indices) if (comp[t] == c) for (e in 0..2) s.set(m.indices[t * 3 + e])
            val all = IntList(); var v = s.nextSetBit(0); while (v >= 0) { all.add(v); v = s.nextSetBit(v + 1) }
            val a = all.toArray()
            if (a.size <= cap) return a
            val step = a.size / cap.toFloat()
            return IntArray(cap) { a[(it * step).toInt()] }
        }
        val va = verts(ca, 20_000); val vb = verts(cb, 2_000)
        var best = Float.MAX_VALUE; var ba = va.firstOrNull() ?: 0; var bb = vb.firstOrNull() ?: 0
        val p = m.positions
        for (b in vb) for (a in va) {
            val dx = p[a * 3] - p[b * 3]; val dy = p[a * 3 + 1] - p[b * 3 + 1]; val dz = p[a * 3 + 2] - p[b * 3 + 2]
            val d = dx * dx + dy * dy + dz * dz
            if (d < best) { best = d; ba = a; bb = b }
        }
        return ba to bb
    }

    /**
     * A closed cylinder from [a] to [b] (each end pushed [r] further, into the parts it joins), 12 sides.
     */
    fun rod(a: FloatArray, b: FloatArray, r: Float, color: FloatArray, sides: Int = 12): Mesh {
        var dx = b[0] - a[0]; var dy = b[1] - a[1]; var dz = b[2] - a[2]
        var l = sqrt(dx * dx + dy * dy + dz * dz)
        if (l < 1e-9f) { dx = 0f; dy = 1f; dz = 0f; l = 1f } else { dx /= l; dy /= l; dz /= l }
        val s = floatArrayOf(a[0] - dx * r, a[1] - dy * r, a[2] - dz * r)
        val e = floatArrayOf(b[0] + dx * r, b[1] + dy * r, b[2] + dz * r)
        // Two directions across the rod.
        val ref = if (abs(dy) < 0.9f) floatArrayOf(0f, 1f, 0f) else floatArrayOf(1f, 0f, 0f)
        var ux = dy * ref[2] - dz * ref[1]; var uy = dz * ref[0] - dx * ref[2]; var uz = dx * ref[1] - dy * ref[0]
        val ul = sqrt(ux * ux + uy * uy + uz * uz); ux /= ul; uy /= ul; uz /= ul
        val wx = dy * uz - dz * uy; val wy = dz * ux - dx * uz; val wz = dx * uy - dy * ux
        val pos = FloatList(); val idx = IntList()
        for (end in listOf(s, e)) for (k in 0 until sides) {
            val t = 2 * PI * k / sides; val c = cos(t).toFloat() * r; val n = sin(t).toFloat() * r
            pos.add(end[0] + ux * c + wx * n); pos.add(end[1] + uy * c + wy * n); pos.add(end[2] + uz * c + wz * n)
        }
        pos.add(s[0]); pos.add(s[1]); pos.add(s[2]); pos.add(e[0]); pos.add(e[1]); pos.add(e[2])
        val cs = 2 * sides; val ce = cs + 1
        for (k in 0 until sides) {
            val k1 = (k + 1) % sides
            // Side: outward when seen from outside (the ring turns counter-clockwise around the axis).
            idx.add(k); idx.add(k1); idx.add(sides + k1); idx.add(k); idx.add(sides + k1); idx.add(sides + k)
            idx.add(cs); idx.add(k1); idx.add(k)                       // start cap faces back
            idx.add(ce); idx.add(sides + k); idx.add(sides + k1)       // end cap faces forward
        }
        val p = pos.toArray(); val i = idx.toArray()
        if (Printability.signedVolume(p, i) < 0) for (t in 0 until i.size / 3) { val x = i[t * 3 + 1]; i[t * 3 + 1] = i[t * 3 + 2]; i[t * 3 + 2] = x }
        return Mesh(p, MeshTools.normals(p, i), FloatArray(p.size) { color[it % 3] }, i)
    }

    /** [a] and [b] as one mesh. A texture of [a] stays: [b]'s corners take the texel of [a]'s lowest vertex. */
    fun merge(a: Mesh, b: Mesh): Mesh {
        val nv = a.vertexCount
        val pos = a.positions + b.positions
        val idx = IntArray(a.indices.size + b.indices.size) { if (it < a.indices.size) a.indices[it] else b.indices[it - a.indices.size] + nv }
        val out = Mesh(pos, a.normals + b.normals, a.colors + b.colors, idx)
        out.sizeMm = a.sizeMm
        val uv = a.uvs
        if (uv != null && a.texture != null && uv.size == a.indices.size * 2) {
            var low = 0; var lowY = Float.MAX_VALUE
            for (c in a.indices.indices) { val y = a.positions[a.indices[c] * 3 + 1]; if (y < lowY) { lowY = y; low = c } }
            out.uvs = FloatArray(idx.size * 2) { if (it < uv.size) uv[it] else uv[low * 2 + (it % 2)] }
            out.texture = a.texture
        }
        return out
    }

    // ------------------------------------------------------------------ base

    /**
     * [m] on a base (round or square) under its foot: [thickness] high, reaching [margin] past the
     * foot, sunk a third into the model so a slicer joins them. The base gets enough triangles that the
     * print check keeps it as a real part, and the colour of the model's foot.
     */
    fun addBase(m: Mesh, round: Boolean, thickness: Float, margin: Float): Mesh {
        val p = m.positions; val nv = m.vertexCount
        val (lo, hi) = bounds(p)
        val h = (hi[1] - lo[1]).coerceAtLeast(1e-6f)
        // The foot: vertices in the lowest 6% of the height.
        var cx = 0.0; var cz = 0.0; var k = 0
        val color = FloatArray(3)
        for (v in 0 until nv) if (p[v * 3 + 1] <= lo[1] + 0.06f * h) {
            cx += p[v * 3]; cz += p[v * 3 + 2]; k++; for (c in 0..2) color[c] += m.colors[v * 3 + c]
        }
        if (k == 0) return m
        for (c in 0..2) color[c] /= k
        val ox = (cx / k).toFloat(); val oz = (cz / k).toFloat()
        var reach = 0f; var rx = 0f; var rz = 0f
        for (v in 0 until nv) if (p[v * 3 + 1] <= lo[1] + 0.06f * h) {
            val dx = p[v * 3] - ox; val dz = p[v * 3 + 2] - oz
            reach = max(reach, sqrt(dx * dx + dz * dz)); rx = max(rx, abs(dx)); rz = max(rz, abs(dz))
        }
        val top = lo[1] + thickness / 3f; val bottom = top - thickness
        val sides = 64
        // Rings so the base has at least 3% of the model's triangles (the print check drops smaller parts).
        val rings = ((m.triangleCount * 0.03f) / (4f * sides)).toInt().coerceIn(2, 200)
        val pos = FloatList(); val idx = IntList()
        fun ring(y: Float, f: Float) {
            for (s in 0 until sides) {
                val t = 2 * PI * s / sides; val c = cos(t).toFloat(); val n = sin(t).toFloat()
                if (round) { pos.add(ox + c * (reach + margin) * f); pos.add(y); pos.add(oz + n * (reach + margin) * f) }
                else {
                    // A square ring (rectangle around the foot), points spread by angle.
                    val sx = (rx + margin) * f; val sz = (rz + margin) * f
                    val k2 = 1f / max(abs(c) / sx.coerceAtLeast(1e-6f), abs(n) / sz.coerceAtLeast(1e-6f))
                    pos.add(ox + c * k2); pos.add(y); pos.add(oz + n * k2)
                }
            }
        }
        // Top: centre, then rings outward; bottom the same; the outer rings joined by the side.
        for (y in listOf(top, bottom)) {
            pos.add(ox); pos.add(y); pos.add(oz)
            for (r in 1..rings) ring(y, r / rings.toFloat())
        }
        val per = 1 + rings * sides
        fun at(face: Int, r: Int, s: Int) = face * per + 1 + (r - 1) * sides + (s % sides)
        for (face in 0..1) {
            val ctr = face * per
            val up = face == 0
            for (s in 0 until sides) {
                if (up) { idx.add(ctr); idx.add(at(face, 1, s + 1)); idx.add(at(face, 1, s)) }
                else { idx.add(ctr); idx.add(at(face, 1, s)); idx.add(at(face, 1, s + 1)) }
            }
            for (r in 1 until rings) for (s in 0 until sides) {
                val a = at(face, r, s); val b = at(face, r, s + 1); val c = at(face, r + 1, s + 1); val d = at(face, r + 1, s)
                if (up) { idx.add(a); idx.add(b); idx.add(c); idx.add(a); idx.add(c); idx.add(d) }
                else { idx.add(a); idx.add(c); idx.add(b); idx.add(a); idx.add(d); idx.add(c) }
            }
        }
        for (s in 0 until sides) {
            val a = at(0, rings, s); val b = at(0, rings, s + 1); val c = at(1, rings, s + 1); val d = at(1, rings, s)
            idx.add(a); idx.add(b); idx.add(c); idx.add(a); idx.add(c); idx.add(d)
        }
        val bp = pos.toArray(); val bi = idx.toArray()
        // Wound so the volume is positive (outward), whichever way the rings turn.
        if (Printability.signedVolume(bp, bi) < 0) for (t in 0 until bi.size / 3) { val x = bi[t * 3 + 1]; bi[t * 3 + 1] = bi[t * 3 + 2]; bi[t * 3 + 2] = x }
        val base = Mesh(bp, MeshTools.normals(bp, bi), FloatArray(bp.size) { color[it % 3] }, bi)
        return merge(m, base)
    }

    // ------------------------------------------------------------------ receipt

    /** What "make printable" did, for its receipt. */
    class Fixed(
        val holes: Int, val connected: Int, val deleted: Int, val specks: Int,
        val wallBeforeMm: Float, val wallAfterMm: Float, val wallMm: Float,
        val hadTexture: Boolean,
    )

    /** "סגרתי 3 חורים, חיברתי 2 חלקים צפים, עיביתי ל-1.4 מ״מ, הצבעים נשמרו" */
    fun receipt(f: Fixed): String {
        val parts = ArrayList<String>()
        if (f.holes == 1) parts += tr("סגרתי חור אחד") else if (f.holes > 1) parts += tr("סגרתי {0} חורים", f.holes)
        if (f.connected == 1) parts += tr("חיברתי חלק צף אחד") else if (f.connected > 1) parts += tr("חיברתי {0} חלקים צפים", f.connected)
        val gone = f.deleted + f.specks
        if (gone == 1) parts += tr("מחקתי חלק צף אחד") else if (gone > 1) parts += tr("מחקתי {0} חלקים צפים", gone)
        if (!(f.wallBeforeMm >= f.wallMm) && f.wallAfterMm.isFinite()) parts += tr("עיביתי דפנות ל-{0} מ״מ", "%.1f".format(java.util.Locale.US, f.wallAfterMm))
        if (parts.isEmpty()) parts += tr("בניתי את המודל מחדש כגוף אחד סגור")
        parts += if (f.hadTexture) tr("הצבעים נשמרו (בלי הטקסטורה החדה)") else tr("הצבעים נשמרו")
        return parts.joinToString(", ")
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Triangles of [tris] with vertices at the same position (to 1/2^20 of the size) made one, as
     * [Printability.weld] does, but with two long arrays instead of a hash map of boxed keys: dense
     * meshes (800k triangles) stay far from the heap limit.
     */
    fun weld(p: FloatArray, tris: IntArray): IntArray {
        val nv = p.size / 3
        if (nv == 0) return tris.copyOf()
        val (lo, hi) = bounds(p)
        val size = (0..2).maxOf { hi[it] - lo[it] }.coerceAtLeast(1e-12f)
        val q = ((1 shl 20) - 1) / size
        val keys = LongArray(nv) { v ->
            var k = 0L
            for (c in 0..2) k = (k shl 21) or ((p[v * 3 + c] - lo[c]) * q).toLong().coerceIn(0L, (1L shl 21) - 1)
            k
        }
        val sorted = keys.copyOf(); sorted.sort()
        var u = 0
        for (i in sorted.indices) if (i == 0 || sorted[i] != sorted[i - 1]) sorted[u++] = sorted[i]
        val map = IntArray(nv) { java.util.Arrays.binarySearch(sorted, 0, u, keys[it]) }
        return IntArray(tris.size) { map[tris[it]] }
    }

    fun bounds(p: FloatArray): Pair<FloatArray, FloatArray> {
        val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
        for (v in 0 until p.size / 3) for (c in 0..2) { lo[c] = min(lo[c], p[v * 3 + c]); hi[c] = max(hi[c], p[v * 3 + c]) }
        return lo to hi
    }

    /** The model's height (y) over its longest side: turns a printed height into the size the exports use. */
    fun longestForHeight(m: Mesh, heightMm: Float): Float {
        val (lo, hi) = bounds(m.positions)
        val h = (hi[1] - lo[1]).coerceAtLeast(1e-6f)
        return heightMm * (0..2).maxOf { hi[it] - lo[it] } / h
    }

    private fun dist(p: FloatArray, a: Int, b: Int): Float {
        val dx = p[a * 3] - p[b * 3]; val dy = p[a * 3 + 1] - p[b * 3 + 1]; val dz = p[a * 3 + 2] - p[b * 3 + 2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}
