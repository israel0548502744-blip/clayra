package com.triposr.mobile

/**
 * A reason the 3D result may disappoint. Shown as a warning; never blocks the user. [gentle] ones
 * are tips (a softer card): the model may still do fine.
 */
enum class ImageIssue(val title: String, val detail: String, val gentle: Boolean = false) {
    NO_OBJECT(tr("לא זוהה אובייקט"),
        tr("הסרת הרקע לא מצאה אובייקט ברור. נסה תמונה עם אובייקט אחד במרכז, או כבה את הסרת הרקע.")),
    BACKGROUND_FAILED(tr("הסרת הרקע כנראה נכשלה"),
        tr("רוב התמונה נשארה, או שהגבולות לא ברורים. הרקע ייכנס למודל. רקע פשוט וניגודיות טובה עוזרים.")),
    FLAT(tr("נראה כמו תמונה שטוחה"),
        tr("ציור, פוסטר, מסך או תמונה של תמונה ייצאו כמו לוח שטוח, כי זה מה שהמודל רואה.")),
    SCREENSHOT(tr("נראה כמו צילום מסך"),
        tr("צילום מסך כולל ממשק ורקע. עדיף לחתוך רק את האובייקט או להשתמש בתמונה המקורית.")),
    CUT_OFF(tr("האובייקט נחתך בשולי התמונה"),
        tr("חלקים שלא נראים בתמונה יושלמו בניחוש. עדיף שכל האובייקט ייכנס לתמונה.")),
    SMALL(tr("האובייקט קטן מאוד בתמונה"),
        tr("מעט פיקסלים על האובייקט אומר פחות פרטים. התקרב או חתוך את התמונה.")),
    BLURRY(tr("התמונה קצת מטושטשת"),
        tr("פרטים קטנים עלולים לצאת רכים. אם אפשר, צלם שוב ביד יציבה או באור חזק יותר."), true),
    LOW_RES(tr("לאובייקט מעט פיקסלים"),
        tr("פחות מ-300 פיקסלים לאורכו, אז פרטים קטנים יאבדו. אם אפשר, צלם מקרוב יותר."), true),
    LOW_RES_UPSCALE(tr("לאובייקט מעט פיקסלים"),
        tr("פחות מ-300 פיקסלים לאורכו. התוסף \"שיפור תמונה\" (עוד › מודלים ומעבדים) מגדיל תמונה כזו פי 4 לפני היצירה."), true),
    OVEREXPOSED(tr("חלקים שרופים מאור"),
        tr("באזורים לבנים לגמרי אין פרטים, אז הצורה שם תנוחש. אור רך או בלי פלאש עוזר."), true),
    TWO_OBJECTS(tr("נראה שיש כאן שני אובייקטים"),
        tr("שניהם ייכנסו לאותו מודל. כדי לבחור רק אחד, אפשר לגעת בו."), true),
}

/** Facts about where the image came from, used for the screenshot check. */
data class SourceInfo(val name: String? = null, val cameraExif: Boolean = false)

/**
 * Heuristic checks on the image and the background-removal mask. Pure Kotlin on ARGB / alpha
 * arrays so it can be tested on the JVM; the Android side passes a downscaled copy (≤ 256 px)
 * plus a full-resolution centre crop for the pixel-noise test.
 */
object ImageCheck {

    /**
     * [mask] is the w×h alpha the checks looked at (null without background removal), kept for the
     * automatic object pick; [score] its [MaskTools.score].
     */
    class Result(val issues: List<ImageIssue>, val stats: Map<String, Float>, val mask: IntArray? = null, val maskW: Int = 0, val maskH: Int = 0,
                 val score: MaskTools.Score? = null)

    /**
     * The object's own pixels for the cheap input checks: its bounding box cut from the image at up
     * to 512 px ([argb], alpha = the mask, or 255 everywhere without one), and its longest side in
     * the processed image's pixels.
     */
    class ObjectPixels(val w: Int, val h: Int, val argb: IntArray, val longSide: Int)

    /** Variance of the 4-neighbour Laplacian on grey levels, over [use] pixels (all when null). */
    fun laplacianVariance(grey: IntArray, w: Int, h: Int, use: BooleanArray? = null): Float {
        var n = 0; var sum = 0.0; var sq = 0.0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            if (use != null && !use[i]) continue
            val l = (grey[i - 1] + grey[i + 1] + grey[i - w] + grey[i + w] - 4 * grey[i]).toDouble()
            sum += l; sq += l * l; n++
        }
        if (n < 50) return Float.NaN
        val mean = sum / n
        return (sq / n - mean * mean).toFloat()
    }

    /** Blur, blown-out share and the object's size. Adds entries to [stats]; returns the tips that apply. */
    fun objectChecks(o: ObjectPixels, upscaleOffered: Boolean, stats: MutableMap<String, Float>): List<ImageIssue> {
        val out = ArrayList<ImageIssue>()
        val n = o.w * o.h
        val grey = IntArray(n) { i -> val c = o.argb[i]; (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000 }
        val obj = BooleanArray(n) { (o.argb[it] ushr 24) >= MaskTools.CORE }
        // The outline counts too: a smooth object is sharp at its silhouette, and blur softens exactly that.
        val near = MaskTools.dilate(obj, o.w, o.h, 2)
        val lap = laplacianVariance(grey, o.w, o.h, near)
        if (!lap.isNaN()) stats["blur_lapvar"] = lap
        var objPx = 0; var blown = 0
        for (i in 0 until n) if (obj[i]) {
            objPx++
            val c = o.argb[i]
            if (minOf((c shr 16) and 255, (c shr 8) and 255, c and 255) >= 250) blown++
        }
        val blownShare = if (objPx > 0) blown / objPx.toFloat() else 0f
        stats["blown"] = blownShare
        stats["obj_px"] = o.longSide.toFloat()
        if (!lap.isNaN() && lap < BLUR_LAPVAR) out += ImageIssue.BLURRY
        if (objPx > 0 && blownShare > 0.05f) out += ImageIssue.OVEREXPOSED
        if (o.longSide in 1 until 300) out += if (upscaleOffered) ImageIssue.LOW_RES_UPSCALE else ImageIssue.LOW_RES
        return out
    }

    /** Below this Laplacian variance (on ≤ 512 px) a photo reads as blurred. A first guess, logged as blur_lapvar to tune. */
    const val BLUR_LAPVAR = 60f

    /**
     * @param alpha mask 0..255 for each pixel of the w×h image, or null when the background was not removed.
     * @param crop ARGB pixels of an unscaled crop of the original (for the "flat colours" screenshot cue).
     * @param srcW / srcH size of the original image.
     */
    fun analyze(w: Int, h: Int, alpha: IntArray?, crop: IntArray?, srcW: Int, srcH: Int, source: SourceInfo,
                obj: ObjectPixels? = null, upscaleOffered: Boolean = false): Result {
        val issues = ArrayList<ImageIssue>()
        val stats = LinkedHashMap<String, Float>()
        val score = alpha?.let { MaskTools.score(it, w, h) }

        if (alpha != null) {
            var fg = 0; var soft = 0
            var x1 = w; var y1 = h; var x2 = -1; var y2 = -1
            for (y in 0 until h) for (x in 0 until w) {
                val a = alpha[y * w + x]
                if (a in 40..215) soft++
                if (a > 127) {
                    fg++
                    if (x < x1) x1 = x; if (x > x2) x2 = x; if (y < y1) y1 = y; if (y > y2) y2 = y
                }
            }
            val area = (w * h).toFloat()
            val coverage = fg / area
            stats["coverage"] = coverage
            stats["soft"] = if (fg > 0) soft / fg.toFloat() else 0f
            when {
                coverage < 0.01f -> issues += ImageIssue.NO_OBJECT
                coverage > 0.92f || (fg > 0 && soft / fg.toFloat() > 0.25f) -> issues += ImageIssue.BACKGROUND_FAILED
            }
            if (x2 >= 0) {
                val bw = x2 - x1 + 1; val bh = y2 - y1 + 1
                val fill = fg / (bw * bh).toFloat()
                val boxShare = bw * bh / area
                stats["rect_fill"] = fill
                stats["box_share"] = boxShare
                // A cut-out that is a solid axis-aligned rectangle: a picture, poster, screen or book cover.
                if (fill > 0.93f && boxShare > 0.12f && ImageIssue.BACKGROUND_FAILED !in issues) issues += ImageIssue.FLAT
                if (coverage in 0.01f..0.03f) issues += ImageIssue.SMALL
                // Foreground pressed against two or more image edges.
                var sides = 0
                fun edge(count: Int, len: Int) { if (count > len / 10) sides++ }
                edge((0 until w).count { alpha[it] > 127 }, w)
                edge((0 until w).count { alpha[(h - 1) * w + it] > 127 }, w)
                edge((0 until h).count { alpha[it * w] > 127 }, h)
                edge((0 until h).count { alpha[it * w + w - 1] > 127 }, h)
                stats["edges"] = sides.toFloat()
                if (sides >= 2 && ImageIssue.BACKGROUND_FAILED !in issues && ImageIssue.FLAT !in issues) issues += ImageIssue.CUT_OFF
            }
        }

        // Screenshots: the file name says so, or a phone-shaped image without camera EXIF made of
        // flat UI colours (photos have sensor noise, so neighbouring pixels are rarely identical).
        val flat = crop?.let { flatRatio(it) } ?: 0f
        stats["flat"] = flat
        val aspect = maxOf(srcW, srcH) / minOf(srcW, srcH).coerceAtLeast(1).toFloat()
        val named = source.name?.contains("screenshot", ignoreCase = true) == true ||
            source.name?.contains("צילום מסך") == true
        if (named || (!source.cameraExif && aspect >= 1.9f && flat > 0.45f)) issues += ImageIssue.SCREENSHOT

        // Gentle tips (quality report A6), only when the mask itself is believable.
        if (score != null) {
            stats["score"] = score.value
            stats["parts"] = score.parts.toFloat()
            stats["uncertain"] = score.uncertain
            stats["second"] = score.secondShare
        }
        val maskOk = ImageIssue.BACKGROUND_FAILED !in issues && ImageIssue.NO_OBJECT !in issues
        if (obj != null && maskOk) for (t in objectChecks(obj, upscaleOffered, stats)) {
            if ((t == ImageIssue.LOW_RES || t == ImageIssue.LOW_RES_UPSCALE) && ImageIssue.SMALL in issues) continue
            issues += t
        }
        if (score != null && maskOk && score.secondShare >= 0.3f && score.bigParts >= 2) issues += ImageIssue.TWO_OBJECTS

        return Result(issues, stats, alpha, w, h, score)
    }

    /** Share of horizontally adjacent pixel pairs with exactly the same RGB. */
    fun flatRatio(px: IntArray): Float {
        if (px.size < 2) return 0f
        var same = 0
        for (i in 1 until px.size) if ((px[i] xor px[i - 1]) and 0xFFFFFF == 0) same++
        return same / (px.size - 1).toFloat()
    }
}
