package com.triposr.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Multi-colour printing: colours reduced to filaments (k-means in Lab, same result every time,
 * specks merged away) and the 3MF that carries them, read back as a slicer would.
 */
class FilamentsTest {
    private fun sphere(res: Int = 64): Mesh {
        val f = FloatArray(res * res * res)
        val step = 2f / (res - 1)
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res) {
            val x = -1f + i * step; val y = -1f + j * step; val z = -1f + k * step
            f[(i * res + j) * res + k] = 0.8f - sqrt(x * x + y * y + z * z)
        }
        return SurfaceNets.extract(f, res, 1f)
    }

    /** Paints [m] by position: [color] gives sRGB for (x, y, z). */
    private fun painted(m: Mesh, color: (Float, Float, Float) -> FloatArray): Mesh {
        val c = FloatArray(m.vertexCount * 3)
        for (v in 0 until m.vertexCount) System.arraycopy(color(m.positions[v * 3], m.positions[v * 3 + 1], m.positions[v * 3 + 2]), 0, c, v * 3, 3)
        return Mesh(m.positions, m.normals, c, m.indices)
    }

    private val red = floatArrayOf(0.85f, 0.1f, 0.1f)
    private val blue = floatArrayOf(0.1f, 0.2f, 0.9f)
    private val yellow = floatArrayOf(0.95f, 0.85f, 0.1f)

    private fun near(p: FloatArray, i: Int, c: FloatArray, tol: Float = 0.08f) = (0..2).all { abs(p[i * 3 + it] - c[it]) < tol }

    @Test fun kmeansIsDeterministicAndFindsTheColours() {
        val rnd = java.util.Random(3)
        // Three bands with a little noise, as a photo's colours are.
        val m = painted(sphere()) { _, y, _ ->
            val base = when { y > 0.4f -> yellow; y < -0.4f -> blue; else -> red }
            FloatArray(3) { (base[it] + (rnd.nextFloat() - 0.5f) * 0.06f).coerceIn(0f, 1f) }
        }
        val a = Filaments.reduce(m, 3)
        val b = Filaments.reduce(m, 3)
        assertArrayEquals(a.palette, b.palette, 0f)
        assertArrayEquals(a.faceLabels, b.faceLabels)
        assertEquals(3, a.count)
        for (c in listOf(red, blue, yellow)) assertTrue("palette has ${c.toList()}: ${a.palette.toList()}",
            (0 until a.count).any { near(a.palette, it, c) })
        // The middle band covers half the ball: filament 1.
        assertTrue("filament 1 is the most used (red): ${a.hex(0)}", near(a.palette, 0, red))
        val s = a.shares(); assertTrue(s[0] >= s[1] && s[1] >= s[2])
        // One filament: one colour, every triangle on it.
        val one = Filaments.reduce(m, 1)
        assertEquals(1, one.count); assertTrue(one.faceLabels.all { it == 0 })
        // More filaments than colours: no empty filament.
        val eight = Filaments.reduce(painted(sphere()) { _, y, _ -> if (y > 0f) red else blue }, 8)
        assertEquals(2, eight.count)
    }

    @Test fun specksJoinTheColourAroundThemButBigAreasStay() {
        // A red ball with a big blue cap and five blue specks (a few triangles each, ~0.1% of the surface).
        val specks = listOf(floatArrayOf(0.8f, 0f, 0f), floatArrayOf(-0.8f, 0f, 0f), floatArrayOf(0f, 0f, 0.8f),
            floatArrayOf(0f, 0f, -0.8f), floatArrayOf(0f, -0.8f, 0f))
        val m = painted(sphere()) { x, y, z ->
            if (y > 0.5f || specks.any { (x - it[0]) * (x - it[0]) + (y - it[1]) * (y - it[1]) + (z - it[2]) * (z - it[2]) < 0.05f * 0.05f }) blue else red
        }
        val r = Filaments.reduce(m, 2)
        assertTrue("specks merged: ${r.merged}", r.merged >= specks.size)
        val blueLabel = (0 until r.count).first { near(r.palette, it, blue, 0.15f) }
        val idx = m.indices
        var capBlue = 0; var capAll = 0; var lowBlue = 0
        for (t in 0 until m.triangleCount) {
            val y = (0..2).map { m.positions[idx[t * 3 + it] * 3 + 1] }.average()
            if (y > 0.6) { capAll++; if (r.faceLabels[t] == blueLabel) capBlue++ }
            if (y < 0.3 && r.faceLabels[t] == blueLabel) lowBlue++
        }
        assertEquals("no speck left below the cap", 0, lowBlue)
        assertTrue("the cap stays blue: $capBlue / $capAll", capBlue > capAll * 0.95)
        // The preview mesh: every vertex exactly one of the filaments.
        val p = Filaments.applied(m, r)
        assertTrue(p.filamentBase === m && p.filaments === r.palette)
        for (v in 0 until p.vertexCount) assertTrue((0 until r.count).any { near(p.colors, v, floatArrayOf(r.palette[it * 3], r.palette[it * 3 + 1], r.palette[it * 3 + 2]), 1e-6f) })
    }

    @Test fun adjacencyFindsEveryEdgeOfAClosedMesh() {
        val m = sphere(32)
        val a = Filaments.adjacency(m.indices, m.vertexCount)
        // A closed manifold surface: three neighbours per triangle (Surface Nets can pinch an edge to four).
        var three = 0
        for (t in 0 until m.triangleCount) if (a.start[t + 1] - a.start[t] == 3) three++
        assertTrue("$three of ${m.triangleCount}", three > m.triangleCount * 0.99)
    }

    @Test fun paintCodesMatchTheSlicers() {
        assertEquals("", Printability.paintCode(0))
        assertEquals("4", Printability.paintCode(1))
        assertEquals("8", Printability.paintCode(2))
        assertEquals("0C", Printability.paintCode(3))
        assertEquals("1C", Printability.paintCode(4))
        assertEquals("5C", Printability.paintCode(8))
        assertEquals("DC", Printability.paintCode(16))
        for (s in 1..16) assertEquals(s, decode(Printability.paintCode(s)))
    }

    /** TriangleSelector's reading of one unsplit triangle (Bambu Studio / OrcaSlicer / PrusaSlicer). */
    private fun decode(str: String): Int {
        val bits = ArrayList<Boolean>()
        for (ch in str.reversed()) { val d = ch.digitToInt(16); for (i in 0..3) bits += (d shr i) and 1 == 1 }
        var at = 0
        fun nibble(): Int { var n = 0; for (i in 0..3) if (bits[at + i]) n = n or (1 shl i); at += 4; return n }
        val code = nibble()
        assertEquals("not split", 0, code and 0b11)
        return if (code and 0b1100 == 0b1100) nibble() + 3 else code shr 2
    }

    private fun model3mf(bytes: ByteArray): Element {
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            var e = z.nextEntry
            val names = ArrayList<String>()
            while (e != null) {
                names += e.name
                if (e.name == "3D/3dmodel.model") {
                    val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                    return f.newDocumentBuilder().parse(ByteArrayInputStream(z.readBytes())).documentElement
                }
                e = z.nextEntry
            }
            throw AssertionError("no model in $names")
        }
    }

    @Test fun threeMfCarriesTheFilamentsAndParsesBack() {
        val CORE = "http://schemas.microsoft.com/3dmanufacturing/core/2015/02"
        val SLIC3R = "http://schemas.slic3r.org/3mf/2017/06"
        // Top half blue, bottom red, through the real export path (print repair, mm, Z up).
        val m = painted(sphere()) { _, y, _ -> if (y > 0.1f) blue else red }
        val r = Filaments.reduce(m, 4)
        assertEquals(2, r.count)
        val shown = Filaments.applied(m, r)
        val out = ByteArrayOutputStream()
        MeshTools.write(shown, ExportFormat.THREE_MF, out)
        val root = model3mf(out.toByteArray())
        assertEquals("model", root.localName); assertEquals(CORE, root.namespaceURI)
        val bases = root.getElementsByTagNameNS(CORE, "base")
        assertEquals(2, bases.length)
        for (i in 0 until 2) assertEquals(r.hex(i), (bases.item(i) as Element).getAttribute("displaycolor"))
        val obj = root.getElementsByTagNameNS(CORE, "object").item(0) as Element
        val mat = root.getElementsByTagNameNS(CORE, "basematerials").item(0) as Element
        assertEquals(mat.getAttribute("id"), obj.getAttribute("pid")); assertEquals("0", obj.getAttribute("pindex"))
        val verts = root.getElementsByTagNameNS(CORE, "vertex")
        val z = FloatArray(verts.length) { (verts.item(it) as Element).getAttribute("z").toFloat() }
        val tris = root.getElementsByTagNameNS(CORE, "triangle")
        val pm = Printability.prepared(m)
        assertEquals(pm.mesh.triangleCount, tris.length)
        val height = z.max()
        val topLabel = (0 until 2).first { near(r.palette, it, blue, 0.15f) }
        var wrong = 0; var painted = 0
        for (t in 0 until tris.length) {
            val e = tris.item(t) as Element
            val label = if (e.hasAttribute("p1")) e.getAttribute("p1").toInt() else 0
            val paint = e.getAttribute("paint_color")
            assertEquals(paint, e.getAttributeNS(SLIC3R, "mmu_segmentation"))
            if (label == 0) assertEquals("", paint) else { painted++; assertEquals(label + 1, decode(paint)) }
            val zt = listOf("v1", "v2", "v3").map { z[e.getAttribute(it).toInt()] }.average()
            // y = 0.1 on a ball of radius 0.8 stood on its bottom: 0.9 / 1.6 of the height.
            val cut = height * 0.9 / 1.6
            val expected = if (zt > cut + 1.0) topLabel else if (zt < cut - 1.0) 1 - topLabel else continue
            if (label != expected) wrong++
        }
        assertTrue("some triangles painted", painted > 0)
        assertTrue("triangles on the right filament: $wrong wrong of ${tris.length}", wrong < tris.length * 0.01)
        // Without filaments: the plain 3MF as before.
        val plain = ByteArrayOutputStream()
        MeshTools.write(m, ExportFormat.THREE_MF, plain)
        val p = model3mf(plain.toByteArray())
        assertEquals(0, p.getElementsByTagNameNS(CORE, "basematerials").length)
        val pt = p.getElementsByTagNameNS(CORE, "triangle")
        for (t in 0 until pt.length) assertTrue(!(pt.item(t) as Element).hasAttribute("paint_color"))
    }

    @Test fun snappedCopyTakesTheSamePaletteAndExports() {
        // The lighter export copy: its averaged colours snap to the filaments found on the full model.
        val m = painted(sphere()) { _, y, _ -> if (y > 0.1f) blue else red }
        val r = Filaments.reduce(m, 4)
        val coarse = painted(sphere(40)) { _, y, _ ->
            // Averaged by a simplifier: a little off the original colours.
            if (y > 0.1f) floatArrayOf(0.15f, 0.25f, 0.85f) else floatArrayOf(0.8f, 0.15f, 0.12f)
        }
        val s = Filaments.snapped(coarse, r.palette)
        assertTrue(s.filaments === r.palette && s.filamentBase === coarse)
        val blueLabel = (0 until r.count).first { near(r.palette, it, blue, 0.15f) }
        for (v in 0 until s.vertexCount) {
            val want = if (coarse.positions[v * 3 + 1] > 0.1f) blueLabel else 1 - blueLabel
            // Vertices on the border may go either way after the triangle vote.
            if (abs(coarse.positions[v * 3 + 1] - 0.1f) < 0.1f) continue
            assertTrue("vertex $v", near(s.colors, v, floatArrayOf(r.palette[want * 3], r.palette[want * 3 + 1], r.palette[want * 3 + 2]), 1e-6f))
        }
        val out = ByteArrayOutputStream()
        MeshTools.write(s, ExportFormat.THREE_MF, out)
        val root = model3mf(out.toByteArray())
        assertEquals(2, root.getElementsByTagNameNS("http://schemas.microsoft.com/3dmanufacturing/core/2015/02", "base").length)
    }
}
