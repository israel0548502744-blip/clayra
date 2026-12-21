package com.triposr.mobile

import android.content.Context
import android.graphics.Bitmap

/**
 * Automatic object pick (quality report A3, UI report item 2): when background removal looks
 * wrong or the image is a screenshot, MobileSAM is run by itself on the most likely object, so the
 * user confirms with one tap instead of switching to tap mode and tapping.
 *
 * The point: the failed cut-out's alpha still marks what stands out (u2netp / ISNet are salient
 * object models), weighed by closeness to the centre of the image (a screenshot's content, without
 * its status and navigation bars), and by nearness when Depth Anything is installed and the
 * cut-out says nothing about where the object is. A second try at the centre runs only when the
 * first mask is poor. Cost: one MobileSAM encode (kept for later taps) and one or two decodes.
 */
object AutoPick {
    class Pick(val mask: IntArray, val point: Pair<Float, Float>, val score: MaskTools.Score, val iou: Float)

    /** Whether the cut-out needs it: background failed, a low mask score, or a screenshot without a clean cut-out. */
    fun wanted(check: ImageCheck.Result): Boolean {
        if (check.mask == null) return false
        val score = check.score?.value ?: 1f
        // A screenshot whose cut-out already looks clean keeps it (MobileSAM's edge is not better).
        return ImageIssue.BACKGROUND_FAILED in check.issues || score < MaskTools.LOW_SCORE ||
            (ImageIssue.SCREENSHOT in check.issues && score < CLEAN_SCORE)
    }

    /** A mask score this high counts as a clean cut-out. */
    const val CLEAN_SCORE = 0.75f

    /** Picks the object in [work]; null when no candidate gives a believable mask. [encode] returns the (cached) SAM embedding of [work]. */
    fun run(ctx: Context, work: Bitmap, check: ImageCheck.Result, encode: () -> Enhance.SamImage): Pick? {
        val t0 = System.nanoTime()
        val w = check.maskW; val h = check.maskH
        val alpha = check.mask ?: return null
        var region = intArrayOf(0, 0, w - 1, h - 1)
        if (ImageIssue.SCREENSHOT in check.issues) {
            // Unfiltered sampling keeps flat UI colours exactly equal, so status / navigation bars read as flat rows.
            val near = Bitmap.createScaledBitmap(work, w, h, false)
            val px = IntArray(w * h).also { near.getPixels(it, 0, w, 0, 0, w, h) }
            val (top, bottom) = MaskTools.contentRows(px, w, h)
            region = intArrayOf(0, top, w - 1, bottom)
        }
        val coverage = check.score?.coverage ?: 0f
        var depthMs = 0.0
        val depth = if (Extras.ready(ctx, Extras.DEPTH) && (coverage > 0.85f || coverage < 0.02f)) {
            val td = System.nanoTime()
            runCatching { Enhance.depth(ctx, work, w, h) }.onFailure { CrashLog.error("auto pick depth", it) }.getOrNull()
                .also { depthMs = (System.nanoTime() - td) / 1e6 }
        } else null
        val first = MaskTools.pickPoint(alpha, w, h, region, depth)
        val centre = (region[0] + region[2]) / 2 to (region[1] + region[3]) / 2
        val candidates = if (MaskTools.apart(first, centre, w, h) > 0.1f) listOf(first, centre) else listOf(first)

        val te = System.nanoTime()
        val emb = encode()
        val encodeMs = (System.nanoTime() - te) / 1e6
        var best: Pick? = null
        var bestValue = 0f
        for (c in candidates) {
            val td = System.nanoTime()
            val p = (c.first + 0.5f) * work.width / w to (c.second + 0.5f) * work.height / h
            // Compared at the check's small size; only the winner is decoded at full size.
            val (small, iou) = Enhance.samMaskScored(ctx, emb, listOf(p), w, h)
            val sc = MaskTools.score(small, w, h)
            val hit = small[c.second * w + c.first] >= MaskTools.CORE
            // A solid rectangle is usually the photo inside a screenshot, not the object in it.
            val panel = sc.rectFill > 0.93f && sc.boxShare > 0.12f
            val value = sc.value * iou.coerceIn(0.3f, 1f) * (if (panel) 0.7f else 1f)
            val ok = hit && sc.coverage in 0.01f..0.85f
            CrashLog.log("Auto pick try at %d,%d of %dx%d: iou=%.2f value=%.2f ok=%s %s in %.0f ms"
                .format(java.util.Locale.US, c.first, c.second, w, h, iou, value, ok, sc.describe(), (System.nanoTime() - td) / 1e6))
            if (ok && value > bestValue) { best = Pick(IntArray(0), p, sc, iou); bestValue = value }
            if (best != null && bestValue >= 0.6f) break
        }
        val pick = best?.takeIf { bestValue >= 0.3f }?.let { Pick(Enhance.samMask(ctx, emb, listOf(it.point)), it.point, it.score, it.iou) }
        CrashLog.log("Auto pick ${if (pick != null) "chose %.0f,%.0f".format(java.util.Locale.US, pick.point.first, pick.point.second) else "found nothing"}" +
            " (region rows ${region[1]}-${region[3]} of $h, depth=${depth != null}) in %.0f ms (encode %.0f ms, depth %.0f ms)"
                .format(java.util.Locale.US, (System.nanoTime() - t0) / 1e6, encodeMs, depthMs))
        return pick
    }
}
