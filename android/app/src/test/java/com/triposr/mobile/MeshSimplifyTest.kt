package com.triposr.mobile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Simplification to a triangle count. The native (meshoptimizer) tests run only where the library
 * loads: in CI check-branch.yml builds it for the host (CLAYRA_HOST_LIB); elsewhere they are skipped
 * and the Kotlin fallback is what runs.
 */
class MeshSimplifyTest {
    @After fun reset() = NativeMesh.forceAvailable(null)

    /** A closed, welded sphere of radius 0.6 (SurfaceNets, like the models), colored by height. */
    private fun sphere(res: Int = 72): Mesh {
        val f = FloatArray(res * res * res)
        val step = 2f / (res - 1)
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res) {
            val x = -1f + i * step; val y = -1f + j * step; val z = -1f + k * step
            f[(i * res + j) * res + k] = 0.6f - sqrt(x * x + y * y + z * z)
        }
        val m = SurfaceNets.extract(f, res, 1f)
        m.colors = FloatArray(m.positions.size) { if (it % 3 == 1) (m.positions[it] + 1f) / 2f else 0.5f }
        m.sizeMm = 42f
        return m
    }

    private fun radiusError(m: Mesh): Float {
        var worst = 0f
        for (v in 0 until m.vertexCount) {
            val r = sqrt(m.positions[v * 3] * m.positions[v * 3] + m.positions[v * 3 + 1] * m.positions[v * 3 + 1] +
                m.positions[v * 3 + 2] * m.positions[v * 3 + 2])
            worst = maxOf(worst, abs(r - 0.6f))
        }
        return worst
    }

    private fun meanRadiusError(m: Mesh): Double {
        var sum = 0.0
        for (v in 0 until m.vertexCount) {
            val r = sqrt(m.positions[v * 3] * m.positions[v * 3] + m.positions[v * 3 + 1] * m.positions[v * 3 + 1] +
                m.positions[v * 3 + 2] * m.positions[v * 3 + 2])
            sum += abs(r - 0.6f)
        }
        return sum / m.vertexCount
    }

    /** Every edge shared by exactly two triangles. */
    private fun closed(m: Mesh): Boolean {
        val count = HashMap<Long, Int>()
        for (t in 0 until m.triangleCount) for (e in 0..2) {
            val a = m.indices[t * 3 + e]; val b = m.indices[t * 3 + (e + 1) % 3]
            val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
            count[key] = (count[key] ?: 0) + 1
        }
        return count.values.all { it == 2 }
    }

    private fun edgeLengthSpread(m: Mesh): Double {
        val l = ArrayList<Double>()
        for (t in 0 until m.triangleCount) for (e in 0..2) {
            val a = m.indices[t * 3 + e] * 3; val b = m.indices[t * 3 + (e + 1) % 3] * 3
            var s = 0.0
            for (c in 0..2) { val d = (m.positions[a + c] - m.positions[b + c]).toDouble(); s += d * d }
            l += sqrt(s)
        }
        val mean = l.average()
        return sqrt(l.sumOf { (it - mean) * (it - mean) } / l.size) / mean
    }

    @Test fun fallbackWhenTheNativeLibraryIsMissing() {
        NativeMesh.forceAvailable(false)
        val src = sphere()
        val out = MeshSimplify.toTriangles(src, src.triangleCount / 4)
        println("Fallback: ${src.triangleCount} -> ${out.triangleCount} (asked ${src.triangleCount / 4})")
        assertTrue("fewer triangles (${src.triangleCount} -> ${out.triangleCount})", out.triangleCount < src.triangleCount / 2)
        assertEquals(out.positions.size, out.colors.size)
        assertEquals("size kept", 42f, out.sizeMm)
        assertTrue("still the sphere (off by ${radiusError(out)})", radiusError(out) < 0.06f)
    }

    @Test fun nothingToDoKeepsTheSameMesh() {
        val src = sphere(res = 24)
        assertSame(src, MeshSimplify.toTriangles(src, src.triangleCount))
        assertSame(src, MeshSimplify.toTriangles(src, src.triangleCount * 2))
        assertSame(src, MeshTools.simplify(src, 0f))
    }

    @Test fun nativeHitsTheCountAndKeepsTheShape() {
        assumeTrue("native library not built for this JVM", NativeMesh.available)
        val src = sphere()
        val target = 4000
        val t0 = System.nanoTime()
        val out = MeshSimplify.toTriangles(src, target)
        println("Simplify ${src.triangleCount} -> ${out.triangleCount} tris in %.3f s (native, CI host)".format((System.nanoTime() - t0) / 1e9))
        assertTrue("at most the target, close to it (${out.triangleCount})", out.triangleCount in target * 9 / 10..target)
        assertTrue("closed", closed(out))
        assertTrue("on the sphere (off by ${radiusError(out)}, source ${radiusError(src)})", radiusError(out) < radiusError(src) + 0.005f)
        assertTrue("colors in range", out.colors.all { it in 0f..1f })
        assertEquals(out.positions.size, out.colors.size)
        assertEquals(out.positions.size, out.normals.size)
        assertEquals("size kept", 42f, out.sizeMm)
        // The height colors follow the simplified vertices.
        for (v in 0 until out.vertexCount) assertEquals((out.positions[v * 3 + 1] + 1f) / 2f, out.colors[v * 3 + 1], 0.03f)
    }

    @Test fun nativeBeatsClusteringOnShape() {
        assumeTrue("native library not built for this JVM", NativeMesh.available)
        val src = sphere()
        NativeMesh.forceAvailable(false)
        val c = MeshSimplify.toTriangles(src, 3000)
        NativeMesh.forceAvailable(null)
        // The same number of triangles each way: QEM stays closer to the surface on average.
        val q = MeshSimplify.toTriangles(src, c.triangleCount)
        println("Sphere ${src.triangleCount} -> QEM ${q.triangleCount}: mean off ${meanRadiusError(q)}; clustering ${c.triangleCount}: ${meanRadiusError(c)}")
        assertTrue("QEM ${meanRadiusError(q)} vs clustering ${meanRadiusError(c)}", meanRadiusError(q) <= meanRadiusError(c))
    }

    @Test fun evenModeGivesEvenTriangles() {
        assumeTrue("native library not built for this JVM", NativeMesh.available)
        val src = sphere()
        val plain = MeshSimplify.toTriangles(src, 3000)
        val even = MeshSimplify.toTriangles(src, 3000, MeshSimplify.Mode.EVEN)
        assertTrue("even count ${even.triangleCount}", even.triangleCount in 2700..3000)
        assertTrue("closed", closed(even))
        println("Edge length spread: even ${edgeLengthSpread(even)}, plain ${edgeLengthSpread(plain)}")
        assertTrue("edge spread even ${edgeLengthSpread(even)} vs plain ${edgeLengthSpread(plain)}",
            edgeLengthSpread(even) <= edgeLengthSpread(plain) * 1.15)
    }

    @Test fun nativeOnADenseModel() {
        assumeTrue("native library not built for this JVM", NativeMesh.available)
        val src = sphere(res = 200)
        for (target in listOf(150_000, 50_000, 20_000)) {
            if (target >= src.triangleCount) continue
            val t0 = System.nanoTime()
            val out = MeshSimplify.toTriangles(src, target)
            println("Simplify ${src.triangleCount} -> ${out.triangleCount} tris in %.3f s (native, CI host)".format((System.nanoTime() - t0) / 1e9))
            assertTrue("${out.triangleCount} for ${target}", out.triangleCount in target * 9 / 10..target)
            assertTrue("closed", closed(out))
        }
    }

    @Test fun nativeRejectsBadInput() {
        assumeTrue("native library not built for this JVM", NativeMesh.available)
        assertEquals(-1, NativeMesh.simplify(intArrayOf(0, 1, 99), FloatArray(9), null, null, 3, 1f, 0, null))
        assertEquals(-1, NativeMesh.simplify(intArrayOf(0, 1), FloatArray(9), null, null, 3, 1f, 0, null))
        assertEquals(-1, NativeMesh.simplify(intArrayOf(0, 1, 2), FloatArray(9), FloatArray(5), FloatArray(2), 3, 1f, 0, null))
    }

    @Test fun reductionGoesThroughTheTriangleCount() {
        NativeMesh.forceAvailable(false)
        val src = sphere(res = 48)
        val out = MeshTools.simplify(src, 0.75f)
        assertTrue(out.triangleCount < src.triangleCount * 0.6)
    }

    @Test fun compactKeepsOnlyUsedVerticesInFirstUseOrder() {
        val pos = FloatArray(8 * 3) { it.toFloat() }
        val col = FloatArray(8 * 3) { if (it == 7 * 3) 1.4f else 0.25f }
        val idx = intArrayOf(5, 2, 7, 2, 5, 0, /* past the count: */ 1, 3, 4)
        val m = MeshSimplify.compact(pos, col, idx, 6)
        assertEquals(4, m.vertexCount)
        assertEquals(listOf(0, 1, 2, 1, 0, 3), m.indices.toList())
        assertEquals(listOf(15f, 16f, 17f), m.positions.slice(0..2))  // old vertex 5
        assertEquals(listOf(0f, 1f, 2f), m.positions.slice(9..11))   // old vertex 0
        assertEquals("clamped", 1f, m.colors[2 * 3])
        assertEquals(12, m.normals.size)
        val grey = MeshSimplify.compact(pos, null, idx, 3)
        assertTrue(grey.colors.all { it == 0.82f })
    }

    @Test fun budgetsAndChoices() {
        assertEquals(listOf(20_000, 50_000, 150_000, null), MeshBudget.exportChoices(600_000))
        assertEquals(listOf(20_000, 50_000, null), MeshBudget.exportChoices(150_000))
        assertEquals(listOf(20_000, null), MeshBudget.exportChoices(30_000))
        assertEquals(listOf<Int?>(null), MeshBudget.exportChoices(21_000))
        assertEquals("20K", MeshBudget.label(20_000))
        assertEquals("150K", MeshBudget.label(150_000))
        assertEquals("מקסימום", MeshBudget.label(null))
        assertEquals(200_000, MeshBudget.engineTarget(600_000, native = true))
        assertEquals(600_000, MeshBudget.engineTarget(600_000, native = false))
        assertEquals(120_000, MeshBudget.engineTarget(120_000, native = true))
        assertEquals(MeshBudget.EVEN, MeshBudget.evenTarget(400_000))
        assertEquals(80_000, MeshBudget.evenTarget(100_000))
        assertEquals(MeshBudget.MIN, MeshBudget.evenTarget(500))
    }

    @Test fun optionsAndFallbackReduction() {
        assertEquals(NativeMesh.PRUNE, MeshSimplify.options(MeshSimplify.Mode.DEFAULT))
        assertEquals(NativeMesh.PRUNE or NativeMesh.REGULARIZE, MeshSimplify.options(MeshSimplify.Mode.EVEN))
        assertEquals(0, MeshSimplify.options(MeshSimplify.Mode.DEFAULT, prune = false))
        assertEquals(0.75f, MeshSimplify.fallbackReduction(400_000, 100_000), 1e-6f)
        assertEquals(0.95f, MeshSimplify.fallbackReduction(1_000_000, 1_000), 1e-6f)
        assertEquals(0f, MeshSimplify.fallbackReduction(1_000, 5_000), 1e-6f)
        // Asked for 25%, kept 50%: the next try keeps half as much.
        assertEquals(0.875f, MeshSimplify.nextReduction(0.75f, 200_000, 100_000), 1e-6f)
        assertEquals(0.95f, MeshSimplify.nextReduction(0.9f, 1_000_000, 10_000), 1e-6f)
        assertEquals(0.5f, MeshSimplify.nextReduction(0.5f, 0, 10), 1e-6f)
        assertFalse(MeshSimplify.useNative(nativeAvailable = false))
    }

    @Test fun sizeEstimatesMatchRealFiles() {
        val m = sphere(res = 48)
        for (f in listOf(ExportFormat.PLY, ExportFormat.GLB, ExportFormat.OBJ)) {
            val real = ByteArrayOutputStream().also { MeshTools.write(m, f, it) }.size().toLong()
            val est = ExportSize.estimate(f, m.vertexCount, m.triangleCount)!!
            assertTrue("${f}: estimate ${est} vs real ${real}", abs(est - real) <= real * 0.25)
        }
        assertEquals(84L + 50L * 1000, ExportSize.estimate(ExportFormat.STL, 500, 1000))
        assertEquals(null, ExportSize.estimate(ExportFormat.SVG, 500, 1000))
        assertEquals("850 KB", ExportSize.format(850_000))
        assertEquals("1 KB", ExportSize.format(12))
        assertEquals("12.4 MB", ExportSize.format(12_400_000))
    }

    @Test fun exportLineShowsCountAndSize() {
        val m = sphere(res = 24)
        val line = com.triposr.mobile.ui.exportDetailLine(m, ExportFormat.STL)
        assertTrue(line, line.startsWith(com.triposr.mobile.ui.triangleText(m.triangleCount) + " משולשים"))
        assertTrue(line, line.contains("STL") && line.contains("KB"))
        assertEquals("מפשט…", com.triposr.mobile.ui.exportDetailLine(null, ExportFormat.GLB))
        assertEquals("1,234,567", com.triposr.mobile.ui.triangleText(1_234_567))
    }
}
