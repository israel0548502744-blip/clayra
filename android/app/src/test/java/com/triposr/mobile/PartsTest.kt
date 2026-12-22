package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Cutting a print model into parts: both halves must come out closed (every edge shared by exactly
 * two triangles, also after the slicer merges points by position), the volumes must add up, pins
 * must fit their holes with the gap promised, and separate bodies must be counted right.
 */
class PartsTest {
    // ---------------------------------------------------------------- test shapes (closed, outward)

    private fun mesh(pos: List<Float>, idx: List<Int>): Mesh {
        val p = pos.toFloatArray(); var t = idx.toIntArray()
        if (Printability.signedVolume(p, t) < 0) t = IntArray(t.size) { i -> t[i - i % 3 + listOf(0, 2, 1)[i % 3]] }
        return Mesh(p, MeshTools.normals(p, t), FloatArray(p.size) { 0.5f }, t)
    }

    /** UV sphere of [r] around ([cx], [cy], [cz]); [rings] × [seg] gives about 2·rings·seg triangles. */
    private fun sphere(r: Float, cx: Float = 0f, cy: Float = 0f, cz: Float = r, rings: Int = 48, seg: Int = 64, inward: Boolean = false): Mesh {
        val pos = ArrayList<Float>(); val idx = ArrayList<Int>()
        pos += listOf(cx, cy, cz + r)
        for (j in 1 until rings) {
            val th = PI * j / rings
            for (k in 0 until seg) {
                val ph = 2 * PI * k / seg
                pos += listOf(cx + (r * sin(th) * cos(ph)).toFloat(), cy + (r * sin(th) * sin(ph)).toFloat(), cz + (r * cos(th)).toFloat())
            }
        }
        pos += listOf(cx, cy, cz - r)
        val south = pos.size / 3 - 1
        fun at(j: Int, k: Int) = 1 + (j - 1) * seg + (k % seg)
        for (k in 0 until seg) idx += listOf(0, at(1, k), at(1, k + 1))
        for (j in 1 until rings - 1) for (k in 0 until seg) {
            idx += listOf(at(j, k), at(j + 1, k), at(j + 1, k + 1)); idx += listOf(at(j, k), at(j + 1, k + 1), at(j, k + 1))
        }
        for (k in 0 until seg) idx += listOf(south, at(rings - 1, k + 1), at(rings - 1, k))
        val m = mesh(pos, idx)
        if (!inward) return m
        val t = m.indices
        val f = IntArray(t.size) { i -> t[i - i % 3 + listOf(0, 2, 1)[i % 3]] }
        return Mesh(m.positions, MeshTools.normals(m.positions, f), m.colors, f)
    }

    /** Torus around the Z axis: ring radius [big], tube radius [small], centred at height [cz]. */
    private fun torus(big: Float = 30f, small: Float = 10f, cz: Float = 10f, a: Int = 96, b: Int = 48): Mesh {
        val pos = ArrayList<Float>(); val idx = ArrayList<Int>()
        for (i in 0 until a) for (j in 0 until b) {
            val u = 2 * PI * i / a; val v = 2 * PI * j / b
            val rr = big + small * cos(v)
            pos += listOf((rr * cos(u)).toFloat(), (rr * sin(u)).toFloat(), (cz + small * sin(v)).toFloat())
        }
        fun at(i: Int, j: Int) = (i % a) * b + (j % b)
        for (i in 0 until a) for (j in 0 until b) {
            idx += listOf(at(i, j), at(i + 1, j), at(i + 1, j + 1)); idx += listOf(at(i, j), at(i + 1, j + 1), at(i, j + 1))
        }
        return mesh(pos, idx)
    }

    private fun closed(m: Mesh, what: String) {
        val e = Printability.countEdges(m.indices)
        assertTrue("$what: open ${e.open}, non-manifold ${e.nonManifold}, misoriented ${e.misoriented}",
            e.open == 0 && e.nonManifold == 0 && e.misoriented == 0)
        // As a slicer reads it: points merged by position.
        val w = Printability.countEdges(Printability.weld(m.positions, m.indices))
        assertTrue("$what (merged by position): open ${w.open}, non-manifold ${w.nonManifold}, misoriented ${w.misoriented}",
            w.open == 0 && w.nonManifold == 0 && w.misoriented == 0)
    }

    private fun vol(m: Mesh) = Printability.signedVolume(m.positions, m.indices)

    /** Volume of one pin hole: a prism over the [Parts] polygon whose flat sides sit at holeRadius. */
    private fun holeVolume(p: Parts.Pin): Double {
        val n = 24
        val rr = p.holeRadius / cos(PI / n)
        return n / 2.0 * rr * rr * sin(2 * PI / n) * p.depth
    }

    private fun level(z: Double) = Parts.Plane(0.0, 0.0, 1.0, z)

    // ---------------------------------------------------------------- plane cut

    @Test fun sphereCutLevelGivesTwoClosedHalvesThatAddUp() {
        val s = sphere(30f)
        val v = vol(s)
        val c = Parts.cut(s, level(27.3), pins = 0)
        closed(c.below, "lower half"); closed(c.above, "upper half")
        assertTrue(c.watertight)
        assertEquals(1, c.loops); assertEquals(1, c.regions)
        assertEquals(v, vol(c.below) + vol(c.above), v * 1e-4)
        assertTrue("both halves have volume", vol(c.below) > 0 && vol(c.above) > 0)
        // Everything of the lower half is at or under the plane.
        for (i in 0 until c.below.vertexCount) assertTrue(c.below.positions[i * 3 + 2] <= 27.3f + 1e-3f)
    }

    @Test fun cutThroughVerticesStaysClosed() {
        // The plane through a whole ring of the sphere's vertices (z of ring 24 = centre height).
        val s = sphere(30f)
        val c = Parts.cut(s, level(30.0), pins = 0)
        closed(c.below, "lower"); closed(c.above, "upper")
        assertEquals(vol(s), vol(c.below) + vol(c.above), vol(s) * 1e-4)
    }

    @Test fun tiltedCutWithPinsFitsAndAddsUp() {
        val s = sphere(40f, rings = 64, seg = 96)
        val n = Parts.normal(2, 25f, 40f)
        val plane = Parts.planeAt(s, n, 0.45f)
        val c = Parts.cut(s, plane, pins = -1)
        closed(c.below, "lower"); closed(c.above, "upper")
        assertTrue("got pins", c.pins.isNotEmpty())
        val holes = c.pins.sumOf { holeVolume(it) } * 2
        assertEquals(vol(s) - holes, vol(c.below) + vol(c.above), vol(s) * 1e-4)
        for (p in c.pins) {
            assertEquals(Parts.TOLERANCE_MM, p.holeRadius - p.radius, 1e-5f)
            assertTrue("diameter 3-6 mm (${p.radius * 2})", p.radius * 2 in 3f..6f)
            assertTrue("hole at least 3 mm deep (${p.depth})", p.depth >= 3f)
            assertEquals(p.depth * 2 - Parts.PIN_SHORT_MM, p.length, 1e-5f)
            val pin = Parts.pinMesh(p)
            closed(pin, "pin")
            assertTrue("pin points outward", vol(pin) > 0)
            // The pin's widest point stays inside the hole's narrowest, with the gap.
            var widest = 0.0
            for (i in 0 until pin.vertexCount) widest = maxOf(widest, sqrt((pin.positions[i * 3] * pin.positions[i * 3] + pin.positions[i * 3 + 1] * pin.positions[i * 3 + 1]).toDouble()))
            val narrowest = holeNarrowest(c.below, p, n)
            assertTrue("gap ${narrowest - widest} >= ${Parts.TOLERANCE_MM}", narrowest - widest >= Parts.TOLERANCE_MM - 1e-3)
            // The pin goes no further than the two holes, and the holes stay inside the sphere with a wall.
            assertTrue(p.length < p.depth * 2)
            val dc = sqrt(((p.x) * p.x + p.y * p.y + (p.z - 40f) * (p.z - 40f)).toDouble())
            assertTrue("hole bottom inside the shell", dc + p.depth < 40.0)
        }
    }

    /** Smallest distance from the pin's axis to the hole's side points in [half] (its inscribed radius). */
    private fun holeNarrowest(half: Mesh, p: Parts.Pin, n: DoubleArray): Double {
        var best = Double.MAX_VALUE
        for (i in 0 until half.vertexCount) {
            val dx = half.positions[i * 3] - p.x.toDouble(); val dy = half.positions[i * 3 + 1] - p.y.toDouble(); val dz = half.positions[i * 3 + 2] - p.z.toDouble()
            val along = dx * n[0] + dy * n[1] + dz * n[2]
            if (along > 1e-3 || along < -p.depth - 1e-3) continue
            val rx = dx - along * n[0]; val ry = dy - along * n[1]; val rz = dz - along * n[2]
            val r = sqrt(rx * rx + ry * ry + rz * rz)
            if (r < 1e-3 || r > p.holeRadius * 1.5) continue  // the bottom centre, or not part of this hole
            best = minOf(best, r * cos(PI / 24))
        }
        return best
    }

    @Test fun torusCutLevelGivesRingCaps() {
        val t = torus()
        val c = Parts.cut(t, level(10.37), pins = 0)
        closed(c.below, "lower"); closed(c.above, "upper")
        assertEquals("outside and hole", 2, c.loops)
        assertEquals("one ring-shaped area", 1, c.regions)
        assertEquals(vol(t), vol(c.below) + vol(c.above), vol(t) * 1e-4)
        // The cap is a ring of area 4πRr: cutting 0.37 mm above the middle moves that much volume down.
        val ring = 4 * PI * 30 * 10
        assertEquals(vol(t) / 2 + ring * 0.37, vol(c.below), vol(t) * 0.005)
    }

    @Test fun torusCutLevelWithPinsInTheRing() {
        val t = torus(big = 40f, small = 12f, cz = 12f)
        val c = Parts.cut(t, level(12.21), pins = 3)
        closed(c.below, "lower"); closed(c.above, "upper")
        assertEquals(3, c.pins.size)
        val holes = c.pins.sumOf { holeVolume(it) } * 2
        assertEquals(vol(t) - holes, vol(c.below) + vol(c.above), vol(t) * 1e-4)
        for (p in c.pins) {
            val r = sqrt((p.x * p.x + p.y * p.y).toDouble())
            assertTrue("pin on the ring (r=$r)", abs(r - 40) + p.holeRadius + Parts.WALL_MM <= 12.0 + 0.5)
        }
    }

    @Test fun torusCutThroughTheMiddleGivesTwoAreas() {
        val t = torus()
        val c = Parts.cut(t, Parts.Plane(1.0, 0.0, 0.0, 0.131), pins = -1)
        closed(c.below, "left"); closed(c.above, "right")
        assertEquals(2, c.loops); assertEquals(2, c.regions)
        assertTrue("a pin in each area", c.pins.size >= 2)
        val holes = c.pins.sumOf { holeVolume(it) } * 2
        assertEquals(vol(t) - holes, vol(c.below) + vol(c.above), vol(t) * 1e-4)
    }

    @Test fun tooThinForPinsGetsNone() {
        val s = sphere(3f)  // 6 mm ball: no room for a 3 mm pin plus walls
        val c = Parts.cut(s, level(3.1), pins = 2)
        closed(c.below, "lower"); closed(c.above, "upper")
        assertTrue(c.pins.isEmpty())
        assertTrue(c.pinsSkipped > 0)
        assertEquals(0f, c.pinRadius)
    }

    @Test fun realReconstructionCutsClosed() {
        // A bumpy blob through the same path as a generated model: field -> surface -> print repair.
        val res = 72
        val f = FloatArray(res * res * res)
        val step = 2f / (res - 1)
        for (i in 0 until res) for (j in 0 until res) for (k in 0 until res) {
            val x = -1f + i * step; val y = -1f + j * step; val z = -1f + k * step
            val r = sqrt(x * x + y * y + z * z)
            val bump = 0.08f * sin(7 * x) * sin(5 * y) * cos(6 * z)
            f[(i * res + j) * res + k] = 0.7f + bump - r
        }
        val pm = Printability.prepare(SurfaceNets.extract(f, res, 1f))
        assertTrue(pm.report.watertight)
        for ((axis, tilt) in listOf(2 to 0f, 0 to 15f, 1 to -30f)) {
            val n = Parts.normal(axis, tilt, 70f)
            val c = Parts.cut(pm.mesh, Parts.planeAt(pm.mesh, n, 0.5f), pins = -1)
            closed(c.below, "lower $axis/$tilt"); closed(c.above, "upper $axis/$tilt")
            assertTrue(c.pins.isNotEmpty())
            val v = vol(pm.mesh)
            assertEquals(v - c.pins.sumOf { holeVolume(it) } * 2, vol(c.below) + vol(c.above), v * 1e-3)
        }
    }

    @Test fun bigMeshCutsInTime() {
        val s = sphere(50f, rings = 400, seg = 760)  // about 600K triangles
        assertTrue(s.triangleCount > 590_000)
        val t0 = System.nanoTime()
        val c = Parts.cut(s, Parts.planeAt(s, Parts.normal(2, 10f, 0f), 0.4f), pins = -1)
        val sec = (System.nanoTime() - t0) / 1e9
        println("600K cut in %.2fs, pins ${c.pins.size}".format(sec))
        closed(c.below, "lower"); closed(c.above, "upper")
        assertTrue("took ${sec}s", sec < 30)
    }

    // ---------------------------------------------------------------- flat outlines

    @Test fun capFillsSquareWithTwoHoles() {
        // 0..10 square (counter-clockwise), holes 2..4 and 6..8 (clockwise).
        val xs = doubleArrayOf(0.0, 10.0, 10.0, 0.0, 2.0, 2.0, 4.0, 4.0, 6.0, 6.0, 8.0, 8.0)
        val ys = doubleArrayOf(0.0, 0.0, 10.0, 10.0, 2.0, 4.0, 4.0, 2.0, 6.0, 8.0, 8.0, 6.0)
        val loops = listOf(intArrayOf(0, 1, 2, 3), intArrayOf(4, 5, 6, 7), intArrayOf(8, 9, 10, 11))
        val r = Cap2D.triangulate(xs, ys, loops)
        assertEquals(0, r.fans)
        var area = 0.0
        for (t in 0 until r.tris.size / 3) {
            val a = r.tris[t * 3]; val b = r.tris[t * 3 + 1]; val c = r.tris[t * 3 + 2]
            val ar = ((xs[b] - xs[a]) * (ys[c] - ys[a]) - (ys[b] - ys[a]) * (xs[c] - xs[a])) / 2
            assertTrue("counter-clockwise", ar >= 0)
            area += ar
        }
        assertEquals(100.0 - 8.0, area, 1e-9)
        // Every outline edge once, in its own direction; nothing else open.
        val e = Printability.countEdges(r.tris + intArrayOf(1, 0, 3, 2, 1, 3, 5, 4, 7, 6, 5, 7, 9, 8, 11, 10, 9, 11))
        assertEquals(0, e.open); assertEquals(0, e.misoriented)
    }

    @Test fun capFillsCombShape() {
        // A comb: many deep notches (lots of reflex corners).
        val px = ArrayList<Double>(); val py = ArrayList<Double>()
        val teeth = 40
        px += 0.0; py += 0.0
        px += teeth * 2.0; py += 0.0
        for (i in teeth - 1 downTo 0) {
            px += i * 2.0 + 2; py += 10.0
            px += i * 2.0 + 1; py += 10.0
            px += i * 2.0 + 1; py += 1.0
            px += i * 2.0; py += 1.0
        }
        // Last point (0, 1) back to (0, 0) closes it.
        val xs = px.toDoubleArray(); val ys = py.toDoubleArray()
        val loop = IntArray(xs.size) { it }
        val r = Cap2D.triangulate(xs, ys, listOf(loop))
        var area = 0.0
        for (t in 0 until r.tris.size / 3) {
            val a = r.tris[t * 3]; val b = r.tris[t * 3 + 1]; val c = r.tris[t * 3 + 2]
            area += ((xs[b] - xs[a]) * (ys[c] - ys[a]) - (ys[b] - ys[a]) * (xs[c] - xs[a])) / 2
        }
        assertEquals(Cap2D.signedArea(xs, ys, loop), area, 1e-9)
        assertEquals(0, r.fans)
    }

    // ---------------------------------------------------------------- separate bodies

    @Test fun splitCountsBodiesAndKeepsHollowShellsWhole() {
        val a = sphere(20f, cx = 0f, rings = 16, seg = 24)
        val b = sphere(10f, cx = 60f, rings = 16, seg = 24)
        // A hollow ball: an outer skin and an inner skin facing in; one body, not two.
        val outer = sphere(15f, cx = -60f, rings = 16, seg = 24)
        val inner = sphere(12f, cx = -60f, cz = 15f, rings = 16, seg = 24, inward = true)
        val all = listOf(a, b, outer, inner)
        val pos = FloatList(); val idx = IntList()
        for (m in all) {
            val base = pos.size / 3
            for (x in m.positions) pos.add(x)
            for (i in m.indices) idx.add(base + i)
        }
        val pa = pos.toArray(); val ia = idx.toArray()
        val joined = Mesh(pa, MeshTools.normals(pa, ia), FloatArray(pa.size) { 0.5f }, ia)
        val parts = Parts.components(joined)
        assertEquals(3, parts.size)
        assertTrue("the hollow ball is one part", parts.any { it.triangleCount == outer.triangleCount + inner.triangleCount })
        for (p in parts) closed(p, "body")
        assertEquals(vol(joined), parts.sumOf { vol(it) }, 1e-3)
        assertEquals(1, Parts.components(a).size)
    }

    // ---------------------------------------------------------------- plate and files

    @Test fun layoutPutsCutFacesDownWithoutOverlap() {
        val s = sphere(30f)
        val c = Parts.cut(s, level(25.0), pins = 2)
        val parts = listOf(Parts.Part("a", c.below, c.normal), Parts.Part("b", c.above, DoubleArray(3) { -c.normal[it] })) +
            c.pins.mapIndexed { i, p -> Parts.Part("pin $i", Parts.pinMesh(p)) }
        val laid = Parts.layout(parts)
        val boxes = laid.map { p ->
            val q = p.mesh.positions
            val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
            for (v in 0 until p.mesh.vertexCount) for (k in 0..2) { lo[k] = minOf(lo[k], q[v * 3 + k]); hi[k] = maxOf(hi[k], q[v * 3 + k]) }
            lo to hi
        }
        for ((lo, hi) in boxes) {
            assertEquals(0f, lo[2], 1e-3f)
            assertTrue("on the plate", lo[0] >= 0f && lo[1] >= 0f && hi[0] <= 256f && hi[1] <= 256f)
        }
        for (i in boxes.indices) for (j in i + 1 until boxes.size) {
            val (a0, a1) = boxes[i]; val (b0, b1) = boxes[j]
            val apart = a1[0] <= b0[0] || b1[0] <= a0[0] || a1[1] <= b0[1] || b1[1] <= a0[1]
            assertTrue("parts $i and $j overlap", apart)
        }
        // The cut face is on the plate: many points of each half at z = 0, sizes kept.
        for (k in 0..1) {
            val m = laid[k].mesh
            val onBed = (0 until m.vertexCount).count { m.positions[it * 3 + 2] < 1e-3f }
            assertTrue("half $k lies on its cut face ($onBed points on the bed)", onBed > 20)
            closed(m, "laid half $k")
            assertEquals(vol(parts[k].mesh), vol(m), abs(vol(m)) * 1e-4)
        }
        // Upper half of a 60 mm ball cut at 25 mm: 35 mm tall once its face is down.
        assertEquals(35f, Parts.size(laid[1].mesh)[2], 0.3f)
    }

    @Test fun threeMfHoldsEveryPart() {
        val parts = listOf(Parts.Part("a & b", sphere(5f, rings = 6, seg = 8)), Parts.Part("<c>", sphere(4f, rings = 6, seg = 8)))
        val bytes = java.io.ByteArrayOutputStream().also { Parts.write3mf(Parts.layout(parts), it) }.toByteArray()
        val zip = java.util.zip.ZipInputStream(bytes.inputStream())
        var model = ""
        while (true) { val e = zip.nextEntry ?: break; if (e.name == "3D/3dmodel.model") model = zip.readBytes().toString(Charsets.UTF_8) }
        assertEquals(2, Regex("<object ").findAll(model).count())
        assertTrue(model.contains("name=\"a &amp; b\"") && model.contains("name=\"&lt;c&gt;\""))
        assertEquals(2, Regex("<item ").findAll(model).count())
        val stl = java.io.ByteArrayOutputStream().also { Parts.writeStl(parts[0].mesh, it) }.toByteArray()
        assertEquals(84 + parts[0].mesh.triangleCount * 50, stl.size)
    }

    @Test fun savedListReadsBack() {
        val list = listOf(Parts.Saved("part_1.bin", Parts.KIND_HALF, "חלק תחתון"), Parts.Saved("part_2.bin", Parts.KIND_PIN, "פין\t1"))
        val back = Parts.decode(Parts.encode(list))
        assertEquals(2, back.size)
        assertEquals("חלק תחתון", back[0].name)
        assertEquals("פין 1", back[1].name)
        assertTrue(Parts.decode("../x.bin\thalf\tx\n").isEmpty())
    }
}
