package com.triposr.mobile

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Export formats. Texture support: GLB embeds the baked texture; OBJ_ZIP carries it as
 * OBJ + MTL + PNG; OBJ and PLY keep per-vertex colors only; STL has no color at all.
 */
enum class ExportFormat(val ext: String, val mime: String, val label: String, val keepsTexture: Boolean) {
    GLB("glb", "model/gltf-binary", "GLB", true),
    OBJ_ZIP("zip", "application/zip", "OBJ+PNG", true),
    OBJ("obj", "text/plain", "OBJ", false),
    STL("stl", "model/stl", "STL", false),
    THREE_MF("3mf", "model/3mf", "3MF", false),
    /** VRML 97 with per-vertex colours, in millimetres: what full-colour print services take. */
    WRL("wrl", "model/vrml", "WRL", false),
    /** Outline (cut) and raised parts (engrave) of 2D-designed parts, in millimetres, for laser and vinyl cutters. */
    SVG("svg", "image/svg+xml", "SVG", false),
    PLY("ply", "application/octet-stream", "PLY", false);

    companion object {
        /** OBJ_ZIP only makes sense when there is a texture to put in it. */
        fun available(mesh: Mesh) = entries.filter { (it != OBJ_ZIP || mesh.texture != null) && (it != SVG || mesh.plan != null) }
    }
}

/** Mesh editing (smoothing, simplification), extra export formats and project storage. */
object MeshTools {

    fun normals(p: FloatArray, idx: IntArray): FloatArray {
        val n = FloatArray(p.size)
        for (t in 0 until idx.size / 3) {
            val a = idx[t * 3] * 3; val b = idx[t * 3 + 1] * 3; val c = idx[t * 3 + 2] * 3
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]; val vy = p[c + 1] - p[a + 1]; val vz = p[c + 2] - p[a + 2]
            val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
            n[a] += nx; n[a + 1] += ny; n[a + 2] += nz
            n[b] += nx; n[b + 1] += ny; n[b + 2] += nz
            n[c] += nx; n[c + 1] += ny; n[c + 2] += nz
        }
        for (v in 0 until n.size / 3) {
            val l = sqrt(n[v * 3] * n[v * 3] + n[v * 3 + 1] * n[v * 3 + 1] + n[v * 3 + 2] * n[v * 3 + 2])
            if (l > 0f) { n[v * 3] /= l; n[v * 3 + 1] /= l; n[v * 3 + 2] /= l }
        }
        return n
    }

    /** Taubin smoothing (lambda/mu), which smooths without shrinking the model. */
    fun smooth(mesh: Mesh, iterations: Int): Mesh {
        if (iterations <= 0) return mesh
        val nv = mesh.vertexCount
        // Neighbour lists in CSR form, built from the triangle edges.
        val deg = IntArray(nv)
        val idx = mesh.indices
        for (t in 0 until idx.size / 3) for (e in 0..2) deg[idx[t * 3 + e]] += 2
        val start = IntArray(nv + 1)
        for (v in 0 until nv) start[v + 1] = start[v] + deg[v]
        val nbr = IntArray(start[nv])
        val fill = start.copyOf(nv)
        for (t in 0 until idx.size / 3) for (e in 0..2) {
            val v = idx[t * 3 + e]
            nbr[fill[v]++] = idx[t * 3 + (e + 1) % 3]
            nbr[fill[v]++] = idx[t * 3 + (e + 2) % 3]
        }
        var p = mesh.positions.copyOf()
        var tmp = FloatArray(p.size)
        repeat(iterations * 2) { it ->
            val f = if (it % 2 == 0) 0.5f else -0.53f
            for (v in 0 until nv) {
                val s = start[v]; val e = start[v + 1]
                if (e == s) { tmp[v * 3] = p[v * 3]; tmp[v * 3 + 1] = p[v * 3 + 1]; tmp[v * 3 + 2] = p[v * 3 + 2]; continue }
                var sx = 0f; var sy = 0f; var sz = 0f
                for (k in s until e) { val o = nbr[k] * 3; sx += p[o]; sy += p[o + 1]; sz += p[o + 2] }
                val inv = 1f / (e - s)
                for (c in 0..2) {
                    val cur = p[v * 3 + c]
                    val avg = (if (c == 0) sx else if (c == 1) sy else sz) * inv
                    tmp[v * 3 + c] = cur + f * (avg - cur)
                }
            }
            val sw = p; p = tmp; tmp = sw
        }
        return Mesh(p, normals(p, idx), mesh.colors, idx).withTextureOf(mesh)
    }

    /**
     * Simplification by [reduction] 0..0.95, the fraction of triangles to remove: QEM in native code
     * (MeshSimplify), vertex clustering when the native library is missing.
     */
    fun simplify(mesh: Mesh, reduction: Float): Mesh {
        if (reduction <= 0.01f || mesh.vertexCount < 100) return mesh
        return MeshSimplify.toTriangles(mesh, (mesh.triangleCount * (1f - reduction.coerceAtMost(0.95f))).toInt())
    }

    /**
     * Vertex-clustering simplification (the fallback): snaps vertices to a grid and merges each cell.
     * [reduction] 0..0.95 is the fraction of vertices to remove (approximately).
     */
    fun cluster(mesh: Mesh, reduction: Float): Mesh {
        if (reduction <= 0.01f || mesh.vertexCount < 100) return mesh
        val p = mesh.positions
        val min = FloatArray(3) { Float.MAX_VALUE }
        val maxv = FloatArray(3) { -Float.MAX_VALUE }
        for (v in 0 until mesh.vertexCount) for (c in 0..2) {
            min[c] = minOf(min[c], p[v * 3 + c]); maxv[c] = maxOf(maxv[c], p[v * 3 + c])
        }
        val extent = max(max(maxv[0] - min[0], maxv[1] - min[1]), maxv[2] - min[2])
        // A surface with N vertices on a grid of g^3 cells touches roughly 6 g^2 of them.
        val target = mesh.vertexCount * (1f - reduction)
        val g = max(4, sqrt(target / 6f).toInt() * 2)
        val cell = extent / g * 1.0001f

        val cellOf = HashMap<Long, Int>()
        val remap = IntArray(mesh.vertexCount)
        val acc = FloatList(); val colAcc = FloatList(); val counts = IntList()
        for (v in 0 until mesh.vertexCount) {
            val ix = ((p[v * 3] - min[0]) / cell).toLong()
            val iy = ((p[v * 3 + 1] - min[1]) / cell).toLong()
            val iz = ((p[v * 3 + 2] - min[2]) / cell).toLong()
            val key = (ix shl 42) or (iy shl 21) or iz
            val id = cellOf.getOrPut(key) {
                counts.add(0)
                repeat(3) { acc.add(0f); colAcc.add(0f) }
                counts.size - 1
            }
            remap[v] = id
        }
        val sum = acc.toArray(); val col = colAcc.toArray(); val cnt = IntArray(counts.size)
        for (v in 0 until mesh.vertexCount) {
            val id = remap[v]
            cnt[id]++
            for (c in 0..2) { sum[id * 3 + c] += p[v * 3 + c]; col[id * 3 + c] += mesh.colors[v * 3 + c] }
        }
        for (id in cnt.indices) for (c in 0..2) { sum[id * 3 + c] /= cnt[id]; col[id * 3 + c] /= cnt[id] }

        val out = IntList()
        val seen = HashSet<Long>()
        for (t in 0 until mesh.triangleCount) {
            val a = remap[mesh.indices[t * 3]]; val b = remap[mesh.indices[t * 3 + 1]]; val c = remap[mesh.indices[t * 3 + 2]]
            if (a == b || b == c || a == c) continue
            // Drop duplicate triangles that collapse onto the same cells.
            val lo = minOf(a, b, c).toLong(); val hi = maxOf(a, b, c).toLong(); val mid = (a.toLong() + b + c) - lo - hi
            if (!seen.add((lo shl 42) or (mid shl 21) or hi)) continue
            out.add(a); out.add(b); out.add(c)
        }
        val indices = out.toArray()
        return Mesh(sum, normals(sum, indices), col, indices)
    }

    fun write(mesh: Mesh, format: ExportFormat, out: OutputStream) = when (format) {
        ExportFormat.GLB -> mesh.writeGlb(out)
        ExportFormat.OBJ_ZIP -> mesh.writeObjZip(out)
        ExportFormat.OBJ -> mesh.writeObj(out)
        // Print formats get the repaired, millimetre-scaled, Z-up model.
        ExportFormat.STL -> writeStl(Printability.prepared(mesh).mesh, out)
        ExportFormat.THREE_MF -> {
            // Reduced to filaments: the print copy of the mesh they were reduced from, coloured.
            val palette = mesh.filaments; val base = mesh.filamentBase
            if (palette != null && base != null) {
                val pm = Printability.prepared(base)
                Printability.write3mf(pm.mesh, out, palette, Printability.filamentLabels(pm, mesh.colors, palette))
            } else Printability.write3mf(Printability.prepared(mesh).mesh, out)
        }
        ExportFormat.WRL -> writeVrml(Printability.prepared(mesh).mesh, out)
        ExportFormat.SVG -> out.write(planSvg(mesh.plan!!).toByteArray())
        ExportFormat.PLY -> writePly(mesh, out)
    }

    /**
     * SVG of a [Plan]: the part's outline as red cut lines and its raised areas (letters, QR
     * modules) filled black for engraving. Boundaries are traced along cell edges into closed
     * loops (even-odd fill keeps holes).
     */
    fun planSvg(p: Plan): String {
        val solid = BooleanArray(p.w * p.h) { p.heights[it] > 0f }
        val base = p.heights.filter { it > 0f }.minOrNull() ?: 0f
        val raised = BooleanArray(p.w * p.h) { p.heights[it] > base + 1e-4f }
        val c = p.cellMm
        fun f(x: Float) = "%.3f".format(java.util.Locale.US, x)
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"${f(p.w * c)}mm\" height=\"${f(p.h * c)}mm\" viewBox=\"0 0 ${f(p.w * c)} ${f(p.h * c)}\">\n")
        if (raised.any { it }) sb.append(" <path id=\"engrave\" fill=\"#000\" fill-rule=\"evenodd\" d=\"${loops(raised, p.w, p.h, c)}\"/>\n")
        sb.append(" <path id=\"cut\" fill=\"none\" stroke=\"#f00\" stroke-width=\"0.1\" d=\"${loops(solid, p.w, p.h, c)}\"/>\n")
        sb.append("</svg>\n")
        return sb.toString()
    }

    /** Closed boundary loops of the set cells as SVG path data (corners only). */
    private fun loops(m: BooleanArray, w: Int, h: Int, c: Float): String {
        fun set(x: Int, y: Int) = x in 0 until w && y in 0 until h && m[y * w + x]
        fun key(x: Int, y: Int) = y.toLong() * (w + 1) + x
        // Directed boundary edges, solid on the right when walking (screen coordinates).
        val next = HashMap<Long, ArrayList<Long>>()
        fun edge(x0: Int, y0: Int, x1: Int, y1: Int) { next.getOrPut(key(x0, y0)) { ArrayList(1) }.add(key(x1, y1)) }
        for (y in 0 until h) for (x in 0 until w) if (m[y * w + x]) {
            if (!set(x, y - 1)) edge(x, y, x + 1, y)
            if (!set(x + 1, y)) edge(x + 1, y, x + 1, y + 1)
            if (!set(x, y + 1)) edge(x + 1, y + 1, x, y + 1)
            if (!set(x - 1, y)) edge(x, y + 1, x, y)
        }
        val sb = StringBuilder()
        fun fmt(k: Long) = "%.3f %.3f".format(java.util.Locale.US, (k % (w + 1)) * c, (k / (w + 1)) * c)
        while (next.isNotEmpty()) {
            val start = next.keys.first()
            val pts = ArrayList<Long>()
            var cur = start
            while (true) {
                pts.add(cur)
                val outs = next[cur] ?: break
                val nx = outs.removeAt(outs.size - 1)
                if (outs.isEmpty()) next.remove(cur)
                cur = nx
                if (cur == start) break
            }
            // Keep only corners (direction changes).
            val n = pts.size
            var first = true
            for (i in 0 until n) {
                val a = pts[(i - 1 + n) % n]; val b = pts[i]; val d = pts[(i + 1) % n]
                val dx1 = (b % (w + 1)) - (a % (w + 1)); val dy1 = (b / (w + 1)) - (a / (w + 1))
                val dx2 = (d % (w + 1)) - (b % (w + 1)); val dy2 = (d / (w + 1)) - (b / (w + 1))
                if (dx1 == dx2 && dy1 == dy2) continue
                sb.append(if (first) "M" else "L").append(fmt(b)).append(' ')
                first = false
            }
            if (!first) sb.append("Z ")
        }
        return sb.toString().trim()
    }

    /** VRML 97 IndexedFaceSet with colorPerVertex, coordinates in millimetres. */
    fun writeVrml(m: Mesh, out: OutputStream) {
        val w = out.bufferedWriter(Charsets.US_ASCII)
        fun f(x: Float) = "%.4f".format(java.util.Locale.US, x)
        w.write("#VRML V2.0 utf8\n# Units: millimetres\nShape {\n appearance Appearance { material Material { diffuseColor 1 1 1 } }\n")
        w.write(" geometry IndexedFaceSet {\n  solid TRUE\n  colorPerVertex TRUE\n  coord Coordinate { point [\n")
        for (v in 0 until m.vertexCount) w.write("   ${f(m.positions[v * 3])} ${f(m.positions[v * 3 + 1])} ${f(m.positions[v * 3 + 2])},\n")
        w.write("  ] }\n  color Color { color [\n")
        for (v in 0 until m.vertexCount) w.write("   ${f(m.colors[v * 3])} ${f(m.colors[v * 3 + 1])} ${f(m.colors[v * 3 + 2])},\n")
        w.write("  ] }\n  coordIndex [\n")
        for (t in 0 until m.triangleCount) w.write("   ${m.indices[t * 3]}, ${m.indices[t * 3 + 1]}, ${m.indices[t * 3 + 2]}, -1,\n")
        w.write("  ]\n }\n}\n")
        w.flush()
    }

    private fun writeStl(m: Mesh, out: OutputStream) {
        val header = ByteArray(80).also { "TripoSR mobile".toByteArray().copyInto(it) }
        out.write(header)
        val buf = ByteBuffer.allocate(4 + m.triangleCount * 50).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(m.triangleCount)
        val p = m.positions
        for (t in 0 until m.triangleCount) {
            val a = m.indices[t * 3] * 3; val b = m.indices[t * 3 + 1] * 3; val c = m.indices[t * 3 + 2] * 3
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]; val vy = p[c + 1] - p[a + 1]; val vz = p[c + 2] - p[a + 2]
            var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
            val l = sqrt(nx * nx + ny * ny + nz * nz).takeIf { it > 0f } ?: 1f
            nx /= l; ny /= l; nz /= l
            buf.putFloat(nx).putFloat(ny).putFloat(nz)
            for (o in intArrayOf(a, b, c)) buf.putFloat(p[o]).putFloat(p[o + 1]).putFloat(p[o + 2])
            buf.putShort(0)
        }
        out.write(buf.array())
        out.flush()
    }

    private fun writePly(m: Mesh, out: OutputStream) {
        val header = """
            ply
            format binary_little_endian 1.0
            comment TripoSR mobile
            element vertex ${m.vertexCount}
            property float x
            property float y
            property float z
            property uchar red
            property uchar green
            property uchar blue
            element face ${m.triangleCount}
            property list uchar int vertex_indices
            end_header
        """.trimIndent() + "\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        val buf = ByteBuffer.allocate(m.vertexCount * 15 + m.triangleCount * 13).order(ByteOrder.LITTLE_ENDIAN)
        for (v in 0 until m.vertexCount) {
            buf.putFloat(m.positions[v * 3]).putFloat(m.positions[v * 3 + 1]).putFloat(m.positions[v * 3 + 2])
            for (c in 0..2) buf.put((m.colors[v * 3 + c].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
        }
        for (t in 0 until m.triangleCount) {
            buf.put(3).putInt(m.indices[t * 3]).putInt(m.indices[t * 3 + 1]).putInt(m.indices[t * 3 + 2])
        }
        out.write(buf.array())
        out.flush()
    }

    private const val UV_MAGIC = 0x55565331 // "UVS1"

    /**
     * Compact binary format for saved projects. A baked texture adds a UV block after the
     * indices and a texture.bin next to [file].
     */
    fun save(mesh: Mesh, file: File) {
        val nv = mesh.positions.size; val ni = mesh.indices.size
        val uvs = mesh.uvs?.takeIf { mesh.texture != null }
        val buf = ByteBuffer.allocate(12 + (nv * 3 + ni) * 4 + (uvs?.let { 4 + it.size * 4 } ?: 0)).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x4D525354).putInt(nv).putInt(ni)
        buf.asFloatBuffer().put(mesh.positions).put(mesh.normals).put(mesh.colors)
        buf.position(12 + nv * 3 * 4)
        buf.asIntBuffer().put(mesh.indices)
        if (uvs != null) {
            buf.position(12 + (nv * 3 + ni) * 4)
            buf.putInt(UV_MAGIC)
            buf.asFloatBuffer().put(uvs)
        }
        val texFile = File(file.parentFile, "texture.bin")
        if (uvs != null) mesh.texture!!.save(texFile) else texFile.delete()
        val planFile = File(file.parentFile, "plan.bin")
        mesh.plan?.let { p ->
            val b = ByteBuffer.allocate(12 + p.heights.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(p.w).putInt(p.h).putFloat(p.cellMm); b.asFloatBuffer().put(p.heights)
            planFile.writeBytes(b.array())
        } ?: planFile.delete()
        val sizeFile = File(file.parentFile, "size_mm.txt")
        mesh.sizeMm?.let { sizeFile.writeText(it.toString()) } ?: sizeFile.delete()
        buf.rewind()
        FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING).use { it.write(buf) }
    }

    fun load(file: File): Mesh {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(buf.int == 0x4D525354) { "bad project file" }
        val nv = buf.int; val ni = buf.int
        val fb = buf.slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val pos = FloatArray(nv); val nor = FloatArray(nv); val col = FloatArray(nv)
        fb.get(pos); fb.get(nor); fb.get(col)
        val ib = ByteBuffer.wrap(bytes, 12 + nv * 12, ni * 4).slice().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        val idx = IntArray(ni).also { ib.get(it) }
        val mesh = Mesh(pos, nor, col, idx)
        val uvAt = 12 + (nv * 3 + ni) * 4
        if (bytes.size >= uvAt + 4 + ni * 8 && buf.getInt(uvAt) == UV_MAGIC) {
            val uvs = FloatArray(ni * 2)
            ByteBuffer.wrap(bytes, uvAt + 4, ni * 8).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(uvs)
            val tex = Texture.load(File(file.parentFile, "texture.bin"))
            if (tex != null) { mesh.uvs = uvs; mesh.texture = tex }
        }
        File(file.parentFile, "plan.bin").takeIf { it.exists() }?.let { f ->
            val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val w = b.int; val h = b.int; val cell = b.float
            mesh.plan = Plan(w, h, cell, FloatArray(w * h).also { b.asFloatBuffer().get(it) })
        }
        mesh.sizeMm = File(file.parentFile, "size_mm.txt").takeIf { it.exists() }?.readText()?.toFloatOrNull()
        return mesh
    }
}
