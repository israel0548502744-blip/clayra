package com.triposr.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** Mask cleanup, mask score, where to point MobileSAM, screenshot strips and the gentle photo tips. */
class SubjectPickTest {
    private fun disc(a: IntArray, w: Int, cx: Int, cy: Int, r: Int, v: Int = 255) {
        val h = a.size / w
        for (y in 0 until h) for (x in 0 until w) if (hypot((x - cx).toDouble(), (y - cy).toDouble()) <= r) a[y * w + x] = v
    }

    // ------------------------------------------------------------------ cleanup

    @Test fun cleanupDropsSpeckAndKeepsBigParts() {
        val w = 200; val h = 200
        val a = IntArray(w * h)
        disc(a, w, 100, 110, 50)            // the object
        disc(a, w, 30, 35, 22)              // a second object, ~19% of the first: kept
        for (y in 0..3) for (x in 190..193) a[y * w + x] = 255  // a speck in the corner: dropped
        val c = MaskTools.cleanup(a, w, h)
        assertEquals(3, c.parts)
        assertEquals(2, c.kept)
        assertEquals(1, c.dropped)
        assertFalse(c.keep[1 * w + 191])
        assertTrue(c.keep[110 * w + 100])
        assertTrue(c.keep[35 * w + 30])
        // The crop box no longer reaches the corner.
        val box = c.box!!
        assertTrue("top ${box[1]}", box[1] in 12..14)
        assertTrue("right ${box[2]}", box[2] <= 151)
    }

    @Test fun cleanupKeepsSmallPartRightNextToTheObject() {
        val w = 200; val h = 200
        val a = IntArray(w * h)
        disc(a, w, 100, 100, 50)
        // A thin handle split off at the threshold: 3 px gap, much smaller than 15%.
        for (y in 90..110) for (x in 153..160) a[y * w + x] = 255
        val c = MaskTools.cleanup(a, w, h)
        assertEquals(2, c.parts)
        assertEquals(0, c.dropped)
        assertTrue(c.keep[100 * w + 158])
    }

    @Test fun cleanupKeepsSoftEdgeOfKeptPartOnly() {
        val w = 100; val h = 100
        val a = IntArray(w * h)
        disc(a, w, 50, 50, 20)
        a[50 * w + 71] = 90                 // soft edge pixel touching the object
        disc(a, w, 90, 10, 2)               // stray blob ...
        a[10 * w + 95] = 90                 // ... with its own soft halo
        val c = MaskTools.cleanup(a, w, h, grow = 1)
        assertTrue(c.keep[50 * w + 71])
        assertFalse(c.keep[10 * w + 95])
        assertFalse(c.keep[10 * w + 90])
    }

    @Test fun applyKeepClearsAlphaAtFullSize() {
        val keep = booleanArrayOf(true, false, true, true)  // 2×2 map
        val W = 4; val H = 4
        val px = IntArray(W * H) { 0xFF112233.toInt() }
        val changed = MaskTools.applyKeep(px, W, H, keep, 2, 2)
        assertEquals(4, changed)
        assertEquals(0x00112233, px[0 * W + 2])
        assertEquals(0x00112233, px[1 * W + 3])
        assertEquals(0xFF112233.toInt(), px[0])
        assertEquals(0xFF112233.toInt(), px[3 * W + 3])
    }

    @Test fun dilateGrowsBySquare() {
        val w = 7; val h = 7
        val m = BooleanArray(w * h).also { it[3 * w + 3] = true }
        val d = MaskTools.dilate(m, w, h, 2)
        assertEquals(25, d.count { it })
        assertTrue(d[1 * w + 1]); assertTrue(d[5 * w + 5]); assertFalse(d[0]); assertFalse(d[3 * w + 6])
    }

    @Test fun resampleNearest() {
        val m = intArrayOf(0, 255, 10, 20)  // 2×2
        assertArrayEquals(intArrayOf(0, 0, 255, 255, 0, 0, 255, 255, 10, 10, 20, 20, 10, 10, 20, 20), MaskTools.resample(m, 2, 2, 4, 4))
    }

    // ------------------------------------------------------------------ score

    @Test fun cleanDiscScoresHigh() {
        val w = 128; val h = 128
        val a = IntArray(w * h)
        disc(a, w, 64, 64, 35)
        val s = MaskTools.score(a, w, h)
        assertTrue(s.describe(), s.value > 0.85f)
        assertEquals(1, s.parts); assertEquals(0, s.sides)
    }

    @Test fun failedMasksScoreLow() {
        val w = 128; val h = 128
        // Kept almost everything.
        val all = IntArray(w * h) { 230 }
        assertTrue(MaskTools.score(all, w, h).describe(), MaskTools.score(all, w, h).value < MaskTools.LOW_SCORE)
        // Unsure everywhere: mid alpha over a large area with scattered blobs.
        val rnd = java.util.Random(3)
        val mush = IntArray(w * h) { if (rnd.nextFloat() < 0.5f) 120 + rnd.nextInt(60) else 0 }
        for (k in 0 until 8) disc(mush, w, 10 + rnd.nextInt(108), 10 + rnd.nextInt(108), 6)
        val s = MaskTools.score(mush, w, h)
        assertTrue(s.describe(), s.value < MaskTools.LOW_SCORE)
        // A user's screenshot: coverage ~0.67 pressed against three sides.
        val shot = IntArray(w * h) { i -> if (i / w > 40) 255 else 0 }
        assertTrue(MaskTools.score(shot, w, h).describe(), MaskTools.score(shot, w, h).value < MaskTools.LOW_SCORE)
        // Empty.
        assertEquals(0f, MaskTools.score(IntArray(w * h), w, h).value)
    }

    @Test fun twoObjectsAreCounted() {
        val w = 160; val h = 100
        val a = IntArray(w * h)
        disc(a, w, 45, 50, 25); disc(a, w, 115, 50, 20)
        val s = MaskTools.score(a, w, h)
        assertEquals(2, s.bigParts)
        assertTrue(s.secondShare > 0.5f)
    }

    // ------------------------------------------------------------------ where to point

    @Test fun pointLandsInsideTheSalientObject() {
        val w = 120; val h = 120
        val a = IntArray(w * h)
        disc(a, w, 80, 60, 18)
        val (x, y) = MaskTools.pickPoint(a, w, h)
        assertTrue("$x,$y", hypot((x - 80).toDouble(), (y - 60).toDouble()) < 12)
    }

    @Test fun withoutSaliencyThePointIsTheRegionCentre() {
        val w = 100; val h = 200
        val full = IntArray(w * h) { 255 }
        val (x, y) = MaskTools.pickPoint(full, w, h, intArrayOf(0, 20, 99, 179))
        assertTrue("$x,$y", kotlin.math.abs(x - 50) <= 2 && kotlin.math.abs(y - 100) <= 2)
        val (x2, y2) = MaskTools.pickPoint(null, w, h, intArrayOf(0, 100, 99, 199))
        assertTrue("$x2,$y2", y2 in 140..160 && x2 in 45..55)
    }

    @Test fun depthPrefersTheNearerObject() {
        val w = 120; val h = 80
        val sal = IntArray(w * h)
        disc(sal, w, 35, 40, 14); disc(sal, w, 85, 40, 14)   // two equally salient, equally central
        val depth = FloatArray(w * h) { i -> if (i % w > 60) 5f else 1f }  // right one is closer
        val (x, _) = MaskTools.pickPoint(sal, w, h, depth = depth)
        assertTrue("$x", x > 60)
    }

    @Test fun normalizeUsesPercentiles() {
        val v = FloatArray(100) { it.toFloat() }
        val n = MaskTools.normalize(v)
        assertEquals(0f, n[0]); assertEquals(1f, n[99]); assertTrue(n[50] in 0.45f..0.55f)
    }

    // ------------------------------------------------------------------ screenshot strips

    @Test fun screenshotBarsAreCutFromTheSearchRegion() {
        val w = 100; val h = 200
        val rnd = java.util.Random(1)
        val px = IntArray(w * h) { rnd.nextInt(0xFFFFFF) or (0xFF shl 24) }  // photo-like noise
        for (y in 0 until 14) for (x in 0 until w) px[y * w + x] = if (x in 5..9 && y in 4..9) -1 else 0xFF202020.toInt()  // status bar + clock
        for (y in 190 until h) for (x in 0 until w) px[y * w + x] = 0xFF000000.toInt()  // navigation bar
        val (top, bottom) = MaskTools.contentRows(px, w, h)
        assertEquals(14, top)
        assertEquals(189, bottom)
    }

    @Test fun plainPhotoKeepsAllRowsAndStripsAreCapped() {
        val w = 80; val h = 100
        val rnd = java.util.Random(2)
        val photo = IntArray(w * h) { rnd.nextInt(0xFFFFFF) }
        assertEquals(0 to 99, MaskTools.contentRows(photo, w, h))
        // A flat white background all the way down is cut at most 15% from each side.
        val white = IntArray(w * h) { -1 }
        for (y in 40..60) for (x in 0 until w) white[y * w + x] = rnd.nextInt(0xFFFFFF)
        val (t, b) = MaskTools.contentRows(white, w, h)
        assertEquals(15, t); assertEquals(84, b)
    }

    // ------------------------------------------------------------------ gentle tips (quality report A6)

    private fun objectPixels(w: Int, h: Int, longSide: Int, colour: (Int, Int) -> Int): ImageCheck.ObjectPixels {
        val a = IntArray(w * h)
        disc(a, w, w / 2, h / 2, minOf(w, h) / 3)
        return ImageCheck.ObjectPixels(w, h, IntArray(w * h) { i -> (a[i] shl 24) or (colour(i % w, i / w) and 0xFFFFFF) }, longSide)
    }

    @Test fun sharpTexturedObjectGetsNoTips() {
        val rnd = java.util.Random(4)
        val o = objectPixels(200, 200, 800) { _, _ -> val g = 60 + rnd.nextInt(120); (g shl 16) or (g shl 8) or g }
        val stats = HashMap<String, Float>()
        assertEquals(emptyList<ImageIssue>(), ImageCheck.objectChecks(o, false, stats))
        assertTrue(stats["blur_lapvar"]!! > ImageCheck.BLUR_LAPVAR)
    }

    @Test fun blurredBlownAndTinyObjectsGetTips() {
        // A smooth gradient with no edges at all: reads as blurred.
        val smooth = objectPixels(200, 200, 800) { x, _ -> val g = 80 + x / 4; (g shl 16) or (g shl 8) or g }
        assertTrue(ImageIssue.BLURRY in ImageCheck.objectChecks(smooth, false, HashMap()))
        val white = objectPixels(100, 100, 800) { _, _ -> 0xFFFFFF }
        assertTrue(ImageIssue.OVEREXPOSED in ImageCheck.objectChecks(white, false, HashMap()))
        val rnd = java.util.Random(5)
        val tiny = objectPixels(120, 120, 120) { _, _ -> rnd.nextInt(0xFFFFFF) }
        assertTrue(ImageIssue.LOW_RES in ImageCheck.objectChecks(tiny, false, HashMap()))
        assertTrue(ImageIssue.LOW_RES_UPSCALE in ImageCheck.objectChecks(tiny, true, HashMap()))
        assertTrue(ImageCheck.objectChecks(tiny, true, HashMap()).all { it.gentle })
    }

    @Test fun laplacianOfSharpEdgeBeatsBlurredEdge() {
        val w = 64; val h = 64
        val sharp = IntArray(w * h) { i -> if (i % w < 32) 40 else 200 }
        val soft = IntArray(w * h) { i -> (40 + (i % w - 16).coerceIn(0, 32) * 5) }
        assertTrue(ImageCheck.laplacianVariance(sharp, w, h) > 10 * ImageCheck.laplacianVariance(soft, w, h))
    }

    @Test fun analyzeAddsTwoObjectsTipAndScore() {
        val w = 160; val h = 100
        val a = IntArray(w * h)
        disc(a, w, 45, 50, 25); disc(a, w, 115, 50, 22)
        val r = ImageCheck.analyze(w, h, a, null, 1600, 1000, SourceInfo(cameraExif = true))
        assertTrue(r.issues.toString(), ImageIssue.TWO_OBJECTS in r.issues)
        assertTrue(r.score != null && r.mask === a && r.maskW == w)
        assertFalse(ImageIssue.BACKGROUND_FAILED in r.issues)
    }

    @Test fun failedBackgroundGetsNoGentleTips() {
        val w = 100; val h = 100
        val a = IntArray(w * h) { 240 }
        val o = objectPixels(100, 100, 100) { _, _ -> 0xFFFFFF }
        val r = ImageCheck.analyze(w, h, a, null, 1000, 1000, SourceInfo(), o, true)
        assertTrue(ImageIssue.BACKGROUND_FAILED in r.issues)
        assertTrue(r.issues.toString(), r.issues.none { it.gentle })
    }
}
