package com.triposr.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The print wizard's geometry (PrintFix, PlaceOnFace, the camera angle): traffic light, size
 * suggestion, loose parts joined or deleted, a base, ways to stand, on synthetic shapes.
 */
class PrintWizardTest {
    /** A closed surface from a signed distance (negative inside) on a [res]³ grid over [-1, 1]³. */
    private fun shape(res: Int = 48, sdf: (Float, Float, Float) -> Float): Mesh {
        val step = 2f / (res - 1)
        val f = FloatArray(res * res * res) { idx ->
            val i = idx / (res * res); val j = idx / res % res; val k = idx % res
            val edge = i == 0 || j == 0 || k == 0 || i == res - 1 || j == res - 1 || k == res - 1
            if (edge) -1f else -sdf(-1f + i * step, -1f + j * step, -1f + k * step)
        }
        return SurfaceNets.extract(f, res, 1f)
    }

    private fun len(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)
    private fun box(x: Float, y: Float, z: Float, a: Float, b: Float, c: Float) = maxOf(abs(x) - a, maxOf(abs(y) - b, abs(z) - c))

    // ------------------------------------------------------------------ light and size

    @Test fun lightFollowsTheSize() {
        // Walls measured at 0.8 mm for 90% of the surface, 5 mm for the rest.
        val t = FloatArray(1000) { if (it < 900) 0.8f else 5f }
        assertEquals(PrintFix.Light.RED, PrintFix.check(t, 1f, 1.2f, true).light)
        assertEquals("twice the size: 1.6 mm walls", PrintFix.Light.GREEN, PrintFix.check(t, 2f, 1.2f, true).light)
        assertEquals("resin takes 0.5 mm", PrintFix.Light.GREEN, PrintFix.check(t, 1f, 0.5f, true).light)
        assertEquals("not closed is never green", PrintFix.Light.ORANGE, PrintFix.check(t, 2f, 1.2f, false).light)
        // A few thin spots: orange.
        val few = FloatArray(1000) { if (it < 30) 0.9f else 3f }
        assertEquals(PrintFix.Light.ORANGE, PrintFix.check(few, 1f, 1.2f, true).light)
    }

    @Test fun suggestedHeightIsTheSmallestThatPasses() {
        val t = FloatArray(1000) { if (it < 900) 0.8f else 5f }
        val h = PrintFix.suggestHeight(t, 100f, 1.2f)!!
        assertEquals("0.8 mm at 100 mm needs 150 mm", 150f, h, 1e-3f)
        assertEquals("passes there", PrintFix.Light.GREEN, PrintFix.check(t, h / 100f, 1.2f, true).light)
        assertFalse("5 mm less does not", PrintFix.check(t, (h - 5f) / 100f, 1.2f, true).light == PrintFix.Light.GREEN)
        assertEquals("already fine: stays", 100f, PrintFix.suggestHeight(FloatArray(10) { 3f }, 100f, 1.2f)!!, 1e-3f)
        assertNull("would need over 400 mm", PrintFix.suggestHeight(FloatArray(10) { 0.1f }, 100f, 1.2f))
        assertNull("nothing measured", PrintFix.suggestHeight(FloatArray(10) { Float.NaN }, 100f, 1.2f))
    }

    // ------------------------------------------------------------------ loose parts

    @Test fun twoBlobsAreJoinedIntoOneSolid() {
        // A big ball and a smaller one beside it, a gap between them; and a speck.
        val m = shape { x, y, z -> minOf(len(x + 0.35f, y, z) - 0.45f, minOf(len(x - 0.55f, y, z) - 0.25f, len(x, y - 0.8f, z) - 0.05f)) }
        val (_, n) = PrintFix.components(m)
        assertEquals(3, n)
        val parts = PrintFix.parts(m, minShare = 0.05f)
        assertEquals("the second ball; the speck is under 5%", 1, parts.size)
        val ball = parts[0]
        assertTrue("big enough to keep by default", ball.connectByDefault)
        assertTrue("a gap: ${ball.gapShare}", ball.gapShare > 0.01f)
        assertEquals("one speck", 1, PrintFix.specks(m, minShare = 0.05f))
        val speck = (1 until n).first { it != ball.id }
        val joined = PrintFix.applyParts(m, delete = setOf(speck), connect = setOf(ball.id), rodRadius = 0.06f)
        assertEquals("the two balls and the rod (overlapping both); the speck is gone", 3, PrintFix.components(joined).second)
        // The rebuild makes one closed solid of them.
        val solid = Solidify.run(joined, 100f, maxTriangles = 120_000).mesh
        val r = Printability.prepare(solid).report
        assertEquals("one piece", 1, PrintFix.components(solid).second)
        assertTrue(r.watertight)
    }

    @Test fun weldJoinsCopiesOfAPointOnly() {
        // Two triangles sharing an edge through copied vertices, and a third apart.
        val p = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f,   1f, 0f, 0f, 0f, 1f, 0f, 1f, 1f, 0f,   5f, 5f, 5f, 6f, 5f, 5f, 5f, 6f, 5f)
        val w = PrintFix.weld(p, IntArray(9) { it })
        assertEquals(w[1], w[3]); assertEquals(w[2], w[4])
        assertEquals("7 distinct points", 7, w.toSet().size)
        val m = Mesh(p, FloatArray(p.size), FloatArray(p.size), IntArray(9) { it })
        assertEquals(2, PrintFix.components(m).second)
    }

    @Test fun deletingAPartRemovesOnlyIt() {
        val m = shape { x, y, z -> minOf(len(x + 0.35f, y, z) - 0.45f, len(x - 0.6f, y, z) - 0.2f) }
        val before = m.triangleCount
        val parts = PrintFix.parts(m)
        assertEquals(1, parts.size)
        val out = PrintFix.applyParts(m, delete = setOf(parts[0].id), connect = emptySet(), rodRadius = 0.05f)
        assertEquals(1, PrintFix.components(out).second)
        assertEquals(before - parts[0].triangles, out.triangleCount)
    }

    @Test fun rodIsClosedAndOutward() {
        val rod = PrintFix.rod(floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 2f, 0.5f), 0.1f, floatArrayOf(1f, 0f, 0f))
        val e = Printability.countEdges(rod.indices)
        assertEquals(0, e.open); assertEquals(0, e.nonManifold); assertEquals(0, e.misoriented)
        assertTrue(Printability.signedVolume(rod.positions, rod.indices) > 0)
    }

    // ------------------------------------------------------------------ base

    @Test fun baseIsClosedUnderTheFootAndKeptByTheCheck() {
        val cup = shape { x, y, z -> box(x, y, z, 0.3f, 0.6f, 0.3f) }
        val lowBefore = PrintFix.bounds(cup.positions).first[1]
        for (round in listOf(true, false)) {
            val m = PrintFix.addBase(cup, round, thickness = 0.06f, margin = 0.05f)
            val base = Mesh(m.positions, m.normals, m.colors, m.indices.copyOfRange(cup.indices.size, m.indices.size))
            val e = Printability.countEdges(base.indices)
            assertEquals("closed base ($round)", 0, e.open + e.nonManifold + e.misoriented)
            assertTrue("outward", Printability.signedVolume(base.positions, base.indices) > 0)
            val (lo, hi) = PrintFix.bounds(m.positions)
            assertEquals("2/3 of its thickness below the foot", lowBefore - 0.04f, lo[1], 1e-3f)
            assertTrue("wider than the foot", hi[0] - lo[0] > 0.6f + 0.09f)
            assertTrue("enough triangles to count as a part: ${base.triangleCount} vs ${cup.triangleCount}",
                base.triangleCount >= cup.triangleCount * 0.02f)
            val r = Printability.prepare(m).report
            assertEquals("the check keeps the base", 0, r.floatersRemoved)
        }
    }

    @Test fun mergeKeepsTheTexture() {
        val a = shape(24) { x, y, z -> len(x, y, z) - 0.5f }
        a.uvs = FloatArray(a.indices.size * 2) { 0.25f }
        a.texture = Texture(2, IntArray(4))
        val m = PrintFix.addBase(a, true, 0.05f, 0.05f)
        assertNotNull(m.texture)
        assertEquals(m.indices.size * 2, m.uvs!!.size)
    }

    // ------------------------------------------------------------------ receipt

    @Test fun receiptSaysWhatWasDone() {
        val text = PrintFix.receipt(PrintFix.Fixed(holes = 3, connected = 2, deleted = 0, specks = 0,
            wallBeforeMm = 0.4f, wallAfterMm = 1.4f, wallMm = 1.2f, hadTexture = false))
        assertEquals("סגרתי 3 חורים, חיברתי 2 חלקים צפים, עיביתי דפנות ל-1.4 מ״מ, הצבעים נשמרו", text)
        val one = PrintFix.receipt(PrintFix.Fixed(1, 1, 1, 2, 2f, 2f, 1.2f, true))
        assertEquals("סגרתי חור אחד, חיברתי חלק צף אחד, מחקתי 3 חלקים צפים, הצבעים נשמרו (בלי הטקסטורה החדה)", one)
        assertTrue(PrintFix.receipt(PrintFix.Fixed(0, 0, 0, 0, 2f, 2f, 1.2f, false)).startsWith("בניתי"))
    }

    // ------------------------------------------------------------------ standing

    @Test fun hullOfACubeHasTwelveOutwardTriangles() {
        val p = FloatArray(8 * 3) { val v = it / 3; val c = it % 3; if (v shr c and 1 == 1) 1f else 0f }
        // Inner points must not change it.
        val inner = FloatArray(300) { 0.2f + 0.6f * ((it * 7919) % 101) / 100f }
        val h = PlaceOnFace.hull(p + inner)
        assertEquals(12, h.size / 3)
        val e = Printability.countEdges(h)
        assertEquals(0, e.open + e.nonManifold + e.misoriented)
        assertTrue(Printability.signedVolume(p + inner, h) > 0.99)
    }

    @Test fun hullOfASphereIsClosed() {
        val m = shape(32) { x, y, z -> len(x, y, z) - 0.7f }
        val h = PlaceOnFace.hull(m.positions)
        val e = Printability.countEdges(h)
        assertEquals(0, e.open + e.nonManifold + e.misoriented)
        val vol = Printability.signedVolume(m.positions, h)
        assertTrue("hull holds the sphere: $vol", vol >= Printability.signedVolume(m.positions, m.indices) * 0.999)
    }

    @Test fun boxStandsOnItsLargeFaces() {
        // A slab 1.2 x 0.3 x 0.8, tilted 30 degrees: the best stands are its two big faces.
        val slab = shape { x, y, z -> box(x, y, z, 0.6f, 0.15f, 0.4f) }
        val tilt = Upright.rotationTo(floatArrayOf(0f, -1f, 0f), floatArrayOf(0f, -0.866f, 0.5f))
        val p = Upright.apply(tilt, slab.positions)
        val stands = PlaceOnFace.stands(p, slab.indices)
        assertTrue(stands.size >= 2)
        for (s in stands.take(2)) {
            assertTrue("a big face: ${s.areaShare}", s.areaShare > 0.25f)
            assertTrue(s.stable)
            // Turned, the face is at the bottom: the model's lowest points lie flat.
            val q = PlaceOnFace.apply(p, s)
            val ys = (0 until q.size / 3).map { q[it * 3 + 1] }
            val low = ys.min(); val height = ys.max() - low
            assertTrue("lies flat: height ${height}", abs(height - 0.3f) < 0.06f)
        }
    }

    @Test fun mushroomDoesNotStandOnItsCap() {
        // A thin stem under a wide cap: on the stem it stands only because the mass is above it;
        // the side of the cap is not a face (curved), and the top of the cap is.
        val m = shape { x, y, z ->
            val cap = maxOf(len(x, 0f, z) - 0.7f, abs(y - 0.35f) - 0.15f)
            val stem = maxOf(len(x, 0f, z) - 0.15f, abs(y + 0.25f) - 0.45f)
            minOf(cap, stem)
        }
        val stands = PlaceOnFace.stands(m.positions, m.indices)
        assertTrue(stands.isNotEmpty())
        val best = stands[0]
        assertTrue("best is the cap's flat top (down = +y): ${best.down.toList()}", best.down[1] > 0.95f)
        assertTrue("every offer is stable", stands.all { it.stable && it.margin > 0f })
    }

    @Test fun centreOfMassOfAnOffsetBall() {
        val m = shape { x, y, z -> len(x - 0.3f, y, z + 0.2f) - 0.4f }
        val c = PlaceOnFace.centreOfMass(m.positions, m.indices)
        assertEquals(0.3, c[0], 0.02); assertEquals(0.0, c[1], 0.02); assertEquals(-0.2, c[2], 0.02)
    }

    @Test fun photoAngleLetsASmallBaseStandTheModelUp() {
        // A ball with a small flat foot (1-3% of the surface), leaning 20 degrees as a photo from above leaves it.
        val m = shape(64) { x, y, z -> maxOf(len(x, y, z) - 0.5f, -0.485f - y) }
        val lean = Upright.rotationTo(floatArrayOf(0f, -1f, 0f), floatArrayOf(0f, -0.94f, 0.342f))
        val p = Upright.apply(lean, m.positions)
        val plain = Upright.find(p, m.indices)!!
        assertTrue("foot ${plain.baseShare} between the two limits",
            plain.baseShare < Upright.MIN_BASE_SHARE && plain.baseShare >= Upright.PITCH_BASE_SHARE)
        assertEquals(20f, plain.tiltDeg, 3f)
        assertNull("too small a base without the photo's angle", plain.rotation)
        assertNotNull("with it, the lean matches the photo", Upright.find(p, m.indices, pitchDeg = 22f)!!.rotation)
        assertNull("an angle far from the lean changes nothing", Upright.find(p, m.indices, pitchDeg = 60f)!!.rotation)
    }

    @Test fun cameraPitchFromGravity() {
        assertEquals(90f, CaptureTilt.pitchDown(0f, 0f, 9.81f), 0.01f)       // flat, camera at the floor
        assertEquals(0f, CaptureTilt.pitchDown(0f, 9.81f, 0f), 0.01f)        // upright
        assertEquals(30f, CaptureTilt.pitchDown(0f, 9.81f * 0.866f, 9.81f * 0.5f), 0.1f)
        assertEquals(-20f, CaptureTilt.pitchDown(0f, 9.2f, -3.36f), 0.5f)    // pointing up
        assertTrue(CaptureTilt.pitchDown(0f, 9.81f * 0.866f, 9.81f * 0.5f) > CaptureTilt.HINT_DEG)
    }
}
