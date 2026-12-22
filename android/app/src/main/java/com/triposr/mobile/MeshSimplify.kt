package com.triposr.mobile

import kotlin.math.max

/** Triangle budgets (quality research ב4): how dense a model is kept for each use. */
object MeshBudget {
    /** A fresh result above this is simplified to it (QEM keeps it looking the same): viewing, editing, printing. */
    const val DISPLAY = 200_000
    /** Before UV unwrapping and texture work (Hunyuan's own pipeline uses 40K). */
    const val TEXTURE = 50_000
    /** "Even mesh for editing": regular triangles for the brushes. */
    const val EVEN = 100_000
    /** Below this a simplifier is not asked to go (a model needs some triangles to stay a model). */
    const val MIN = 1_000

    /** The export choices: a triangle count, null = the project's full model. */
    val EXPORT_CHOICES: List<Int?> = listOf(20_000, 50_000, 150_000, null)

    /** The export choices worth offering for a model of [triangles]: those clearly below it, then the full model. */
    fun exportChoices(triangles: Int): List<Int?> = EXPORT_CHOICES.filter { it == null || it < triangles * 9L / 10 }

    /** "20K", "150K", or "מקסימום" for the full model. */
    fun label(target: Int?): String = if (target == null) tr("מקסימום") else "${target / 1000}K"

    /**
     * What a new result is simplified to: the device's memory cap, and also [DISPLAY] when the native
     * (QEM) simplifier is there. The Kotlin fallback (vertex clustering) blurs details, so without
     * the native library only the memory cap applies, as before.
     */
    fun engineTarget(maxTriangles: Int, native: Boolean): Int = if (native) minOf(maxTriangles, DISPLAY) else maxTriangles

    /** "Even mesh": down to [EVEN], or a fifth fewer triangles for a model already lighter than that (regularizing needs collapses). */
    fun evenTarget(triangles: Int): Int = if (triangles > EVEN * 5 / 4) EVEN else max(MIN, triangles * 4 / 5)
}

/**
 * Simplification to a triangle count: meshoptimizer's QEM in native code ([NativeMesh]), which keeps
 * corners and silhouettes; vertex clustering in Kotlin ([MeshTools.cluster]) when the native library
 * is missing or fails. The result keeps vertex colors, size and plan, but not a baked texture (its
 * per-triangle atlas does not survive merged triangles).
 */
object MeshSimplify {
    enum class Mode {
        /** Best shape for the count; tiny loose bits are dropped. */
        DEFAULT,
        /** Even triangle sizes and shapes (for brush editing), at some cost in shape. */
        EVEN,
    }

    /** How much the vertex colors count against the shape (colors are 0..1, the shape is scaled to 1). */
    private const val COLOR_WEIGHT = 0.5f

    /**
     * The most a simplification may move the surface, relative to the model's size (5%). Without a cap
     * an extreme target let the error grow past the model's own size, and Prune (which drops pieces
     * smaller than the error) then deleted the whole model (seen on a test sphere at 500 triangles).
     */
    const val MAX_ERROR = 0.05f

    /** meshoptimizer options for [mode]. */
    fun options(mode: Mode, prune: Boolean = true): Int =
        (if (prune) NativeMesh.PRUNE else 0) or (if (mode == Mode.EVEN) NativeMesh.REGULARIZE else 0)

    /** The fraction of vertices the clustering fallback removes to get from [triangles] to about [target]. */
    fun fallbackReduction(triangles: Int, target: Int): Float =
        if (triangles <= 0) 0f else (1f - target.toFloat() / triangles).coerceIn(0f, 0.95f)

    /** Which way a simplification goes: native when the library is there, else the Kotlin fallback. */
    fun useNative(nativeAvailable: Boolean = NativeMesh.available) = nativeAvailable

    /**
     * [mesh] with about [target] triangles (never fewer than [MeshBudget.MIN]); [mesh] itself when
     * it has no more than that. Logs which way it went and how long it took.
     */
    fun toTriangles(mesh: Mesh, target: Int, mode: Mode = Mode.DEFAULT, prune: Boolean = true): Mesh {
        val goal = max(target, MeshBudget.MIN)
        val from = mesh.triangleCount
        if (from <= goal || mesh.vertexCount < 100) return mesh
        val t0 = System.nanoTime()
        var how = "native"
        val err = FloatArray(1)
        val out = (if (useNative()) runCatching { native(mesh, goal, mode, prune, err) }
            .onFailure { CrashLog.log("Native simplify failed, using the Kotlin simplifier: ${it}") }.getOrNull() else null)
            ?: cluster(mesh, goal).also { how = "kotlin fallback" }
        out.sizeMm = mesh.sizeMm
        out.plan = mesh.plan
        CrashLog.log("Simplify %s -> %s tris in %.2f s (%s%s%s)".format(
            kilo(from), kilo(out.triangleCount), (System.nanoTime() - t0) / 1e9, how,
            if (mode == Mode.EVEN) ", even" else "",
            if (how == "native") ", error %.3f%%".format(err[0] * 100) else ""))
        return out
    }

    /**
     * The clustering fallback aimed at [goal] triangles: its grid guess misses on rounded shapes (a
     * sphere kept about half its triangles when asked for a quarter), so the reduction is corrected
     * from what each try gave, up to three tries.
     */
    private fun cluster(mesh: Mesh, goal: Int): Mesh {
        var r = fallbackReduction(mesh.triangleCount, goal)
        var out = MeshTools.cluster(mesh, r)
        repeat(2) {
            if (out.triangleCount <= goal * 13 / 10 || r >= 0.95f) return out
            r = nextReduction(r, out.triangleCount, goal)
            out = MeshTools.cluster(mesh, r)
        }
        return out
    }

    /** The next clustering reduction after [reduction] gave [got] triangles instead of [goal]: keep goal/got as much. */
    fun nextReduction(reduction: Float, got: Int, goal: Int): Float =
        if (got <= 0) reduction else (1f - (1f - reduction) * goal / got).coerceIn(reduction, 0.95f)

    private fun kilo(n: Int) = if (n >= 10_000) "${n / 1000}K" else n.toString()

    private fun native(mesh: Mesh, target: Int, mode: Mode, prune: Boolean, err: FloatArray): Mesh {
        val idx = mesh.indices.copyOf()
        val pos = mesh.positions.copyOf()
        val colors = mesh.colors.takeIf { it.size == pos.size }?.copyOf()
        val weights = colors?.let { FloatArray(3) { COLOR_WEIGHT } }
        val n = NativeMesh.simplify(idx, pos, colors, weights, target * 3, MAX_ERROR, options(mode, prune), err)
        check(n > 0) { "native simplify returned ${n}" }
        return compact(pos, colors, idx, n)
    }

    /**
     * A mesh of only the vertices the first [count] of [indices] use, in first-use order, with new
     * normals. [colors] (rgb per vertex) are clamped to 0..1 (the simplifier may overshoot them);
     * null gives the app's plain grey.
     */
    fun compact(positions: FloatArray, colors: FloatArray?, indices: IntArray, count: Int): Mesh {
        val nv = positions.size / 3
        val remap = IntArray(nv) { -1 }
        val out = IntArray(count)
        var n = 0
        for (i in 0 until count) {
            val v = indices[i]
            if (remap[v] < 0) remap[v] = n++
            out[i] = remap[v]
        }
        val pos = FloatArray(n * 3)
        val col = FloatArray(n * 3) { 0.82f }
        for (v in 0 until nv) {
            val r = remap[v]
            if (r < 0) continue
            for (c in 0..2) {
                pos[r * 3 + c] = positions[v * 3 + c]
                if (colors != null) col[r * 3 + c] = colors[v * 3 + c].coerceIn(0f, 1f)
            }
        }
        return Mesh(pos, MeshTools.normals(pos, out), col, out)
    }
}

/** About how big an export file gets, so the export screen can show it before writing anything. */
object ExportSize {
    /**
     * Estimated bytes of [format] for a model of [vertices] and [triangles]; [texturePx] is the side of
     * a baked texture that goes along (GLB and OBJ+PNG), null or 0 without one. Null for SVG (it does
     * not depend on the triangles).
     */
    fun estimate(format: ExportFormat, vertices: Int, triangles: Int, texturePx: Int? = null): Long? {
        val v = vertices.toLong(); val t = triangles.toLong()
        val tex = texturePx?.takeIf { it > 0 }?.toLong()
        // A PNG of a photo-like texture packs to about 1.5 bytes per pixel.
        val png = tex?.let { it * it * 3 / 2 } ?: 0L
        return when (format) {
            // Textured: one vertex per (vertex, uv) pair, about 1.5 per triangle; else pos + normal + color.
            ExportFormat.GLB -> 1600 + t * 12 + if (tex != null) t * 3 / 2 * 32 + png else v * 36
            ExportFormat.OBJ -> v * 105 + t * 45
            ExportFormat.OBJ_ZIP -> ((t * 3 / 2) * 110 + t * 60) * 35 / 100 + png
            ExportFormat.STL -> 84 + t * 50
            ExportFormat.THREE_MF -> (v * 60 + t * 50) * 30 / 100 + 1000
            ExportFormat.WRL -> v * 60 + t * 28 + 300
            ExportFormat.PLY -> 300 + v * 15 + t * 13
            ExportFormat.SVG -> null
        }
    }

    /** "850 KB", "12.4 MB". */
    fun format(bytes: Long): String = when {
        bytes < 1_000_000 -> "${max(1L, (bytes + 500) / 1000)} KB"
        else -> "%.1f MB".format(java.util.Locale.US, bytes / 1e6)
    }
}
