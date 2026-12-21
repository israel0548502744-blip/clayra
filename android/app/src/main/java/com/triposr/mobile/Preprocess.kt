package com.triposr.mobile

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.nio.FloatBuffer

/**
 * Port of TripoSR's run.py preprocessing:
 *   remove_background (rembg / U2-Net) -> resize_foreground(0.85) -> composite on grey 0.5 -> 512x512.
 */
object Preprocess {
    private const val SEG_SIZE = 320
    private const val FOREGROUND_RATIO = 0.85f

    /** rembg's input settings for u2netp (the built-in model). */
    val U2NETP = SegModel(SEG_SIZE, floatArrayOf(0.485f, 0.456f, 0.406f), floatArrayOf(0.229f, 0.224f, 0.225f))
    /** rembg's input settings for ISNet general-use (optional download). */
    val ISNET = SegModel(1024, floatArrayOf(0.5f, 0.5f, 0.5f), floatArrayOf(1f, 1f, 1f))

    class SegModel(val size: Int, val mean: FloatArray, val std: FloatArray)

    /** Returns a copy of [src] whose alpha channel is the foreground mask. */
    fun removeBackground(src: Bitmap, segmenter: OrtSession, model: SegModel = U2NETP): Bitmap {
        if (hasTransparency(src)) return src.copy(Bitmap.Config.ARGB_8888, true)

        // rembg: resize to the model size, divide by the image max, then mean/std.
        val size = model.size
        val small = Bitmap.createScaledBitmap(src, size, size, true)
        val px = IntArray(size * size).also { small.getPixels(it, 0, size, 0, 0, size, size) }
        var maxV = 1
        for (c in px) maxV = maxOf(maxV, Color.red(c), Color.green(c), Color.blue(c))
        val mean = model.mean
        val std = model.std
        val plane = size * size
        val input = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            input[i] = (Color.red(c).toFloat() / maxV - mean[0]) / std[0]
            input[plane + i] = (Color.green(c).toFloat() / maxV - mean[1]) / std[1]
            input[2 * plane + i] = (Color.blue(c).toFloat() / maxV - mean[2]) / std[2]
        }
        val env = OrtEnvironment.getEnvironment()
        val pred = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, size.toLong(), size.toLong())).use { t ->
            segmenter.run(mapOf(segmenter.inputNames.first() to t)).use { out ->
                val fb = (out[0] as OnnxTensor).floatBuffer
                FloatArray(plane).also { fb.get(it) }
            }
        }
        var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
        for (v in pred) { lo = minOf(lo, v); hi = maxOf(hi, v) }
        val maskPx = IntArray(plane) { i ->
            val a = (((pred[i] - lo) / maxOf(hi - lo, 1e-6f)) * 255f).toInt().coerceIn(0, 255)
            Color.argb(a, 0, 0, 0)
        }
        val mask = Bitmap.createBitmap(maskPx, size, size, Bitmap.Config.ARGB_8888)
        val maskFull = Bitmap.createScaledBitmap(mask, src.width, src.height, true)

        val w = src.width; val h = src.height
        val rgb = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
        val alpha = IntArray(w * h).also { maskFull.getPixels(it, 0, w, 0, 0, w, h) }
        for (i in rgb.indices) rgb[i] = (rgb[i] and 0x00FFFFFF) or (Color.alpha(alpha[i]) shl 24)
        return Bitmap.createBitmap(rgb, w, h, Bitmap.Config.ARGB_8888)
    }

    /** resize_foreground + grey composite + resize. Returns the 512x512 preview bitmap. */
    fun frameForeground(rgba: Bitmap, size: Int = TripoEngine.IMAGE_SIZE, objectShare: Float = FOREGROUND_RATIO): Bitmap {
        val w = rgba.width; val h = rgba.height
        val px = IntArray(w * h).also { rgba.getPixels(it, 0, w, 0, 0, w, h) }
        var x1 = w; var y1 = h; var x2 = -1; var y2 = -1
        for (y in 0 until h) for (x in 0 until w) {
            if (Color.alpha(px[y * w + x]) > 127) {
                x1 = minOf(x1, x); x2 = maxOf(x2, x); y1 = minOf(y1, y); y2 = maxOf(y2, y)
            }
        }
        if (x2 < 0) { x1 = 0; y1 = 0; x2 = w - 1; y2 = h - 1 }
        val fgW = x2 - x1 + 1; val fgH = y2 - y1 + 1
        val square = maxOf(fgW, fgH)
        val padded = (square / objectShare).toInt()

        // Place the cropped foreground in the centre of a padded square, then scale onto grey.
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.rgb(128, 128, 128))
        val scale = size.toFloat() / padded
        val left = ((padded - fgW) / 2f) * scale
        val top = ((padded - fgH) / 2f) * scale
        val cropped = Bitmap.createBitmap(rgba, x1, y1, fgW, fgH)
        val dstW = (fgW * scale).toInt().coerceAtLeast(1)
        val dstH = (fgH * scale).toInt().coerceAtLeast(1)
        canvas.drawBitmap(downscale(cropped, dstW, dstH), null,
            Rect(left.toInt(), top.toInt(), left.toInt() + dstW, top.toInt() + dstH),
            Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /**
     * Inputs for [ImageCheck]: the cut-out's alpha at ≤ 256 px (only when there is a mask), and a
     * full-resolution centre crop of the original for the pixel-noise test.
     */
    fun check(src: Bitmap, cut: Bitmap, masked: Boolean, info: SourceInfo, upscaleOffered: Boolean = false): ImageCheck.Result {
        val scale = 256f / maxOf(cut.width, cut.height)
        val w = (cut.width * scale).toInt().coerceAtLeast(1); val h = (cut.height * scale).toInt().coerceAtLeast(1)
        // A failed segmentation can keep almost every pixel, so trust [masked] rather than transparency.
        val alpha = if (masked || hasTransparency(cut)) {
            val small = Bitmap.createScaledBitmap(cut, w, h, true)
            IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }.map { Color.alpha(it) }.toIntArray()
        } else null
        val cw = minOf(src.width, 512); val ch = minOf(src.height, 512)
        val crop = IntArray(cw * ch).also { src.getPixels(it, 0, cw, (src.width - cw) / 2, (src.height - ch) / 2, cw, ch) }
        val obj = alpha?.let { runCatching { objectPixels(cut, it, w, h) }.getOrNull() }
        return ImageCheck.analyze(w, h, alpha, crop, src.width, src.height, info, obj, upscaleOffered)
    }

    /** The object's bounding box (from the small [alpha]) cut from [cut] at up to 512 px, for blur / exposure / size tips. */
    private fun objectPixels(cut: Bitmap, alpha: IntArray, w: Int, h: Int): ImageCheck.ObjectPixels? {
        var x1 = w; var y1 = h; var x2 = -1; var y2 = -1
        for (i in alpha.indices) if (alpha[i] >= MaskTools.CORE) {
            val x = i % w; val y = i / w
            if (x < x1) x1 = x; if (x > x2) x2 = x; if (y < y1) y1 = y; if (y > y2) y2 = y
        }
        if (x2 < 0) return null
        val sx = cut.width / w.toFloat(); val sy = cut.height / h.toFloat()
        val l = (x1 * sx).toInt().coerceIn(0, cut.width - 1); val t = (y1 * sy).toInt().coerceIn(0, cut.height - 1)
        val r = ((x2 + 1) * sx).toInt().coerceIn(l + 1, cut.width); val b = ((y2 + 1) * sy).toInt().coerceIn(t + 1, cut.height)
        val bw = r - l; val bh = b - t
        val f = minOf(1f, 512f / maxOf(bw, bh))
        val ow = (bw * f).toInt().coerceAtLeast(1); val oh = (bh * f).toInt().coerceAtLeast(1)
        val box = Bitmap.createBitmap(cut, l, t, bw, bh)
        val small = if (f < 1f) Bitmap.createScaledBitmap(box, ow, oh, true) else box
        val px = IntArray(ow * oh).also { small.getPixels(it, 0, ow, 0, 0, ow, oh) }
        return ImageCheck.ObjectPixels(ow, oh, px, maxOf(bw, bh))
    }

    /**
     * Mask cleanup before framing (quality report A2): keeps the largest part of the cut-out plus
     * parts at least 15% of its size (and bits right next to them), so a shadow blob or a speck in
     * a corner no longer widens the crop. Works on a ≤ 384 px copy of the mask; returns [cut]
     * itself when nothing is dropped.
     */
    fun cleanCut(cut: Bitmap): Bitmap {
        val t0 = System.nanoTime()
        val scale = minOf(1f, 384f / maxOf(cut.width, cut.height))
        val w = (cut.width * scale).toInt().coerceAtLeast(1); val h = (cut.height * scale).toInt().coerceAtLeast(1)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(cut, w, h, true) else cut
        val alpha = IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }
        for (i in alpha.indices) alpha[i] = alpha[i] ushr 24
        val c = MaskTools.cleanup(alpha, w, h)
        if (c.dropped == 0) return cut
        val W = cut.width; val H = cut.height
        val px = IntArray(W * H).also { cut.getPixels(it, 0, W, 0, 0, W, H) }
        val changed = MaskTools.applyKeep(px, W, H, c.keep, w, h)
        CrashLog.log("Mask cleanup: kept ${c.kept} of ${c.parts} parts, cleared ${changed} px in %.0f ms".format((System.nanoTime() - t0) / 1e6))
        return if (changed == 0) cut else Bitmap.createBitmap(px, W, H, Bitmap.Config.ARGB_8888)
    }

    fun toChw(bmp: Bitmap): FloatArray {
        val s = bmp.width
        val px = IntArray(s * s).also { bmp.getPixels(it, 0, s, 0, 0, s, s) }
        val plane = s * s
        val out = FloatArray(3 * plane)
        for (i in 0 until plane) {
            out[i] = Color.red(px[i]) / 255f
            out[plane + i] = Color.green(px[i]) / 255f
            out[2 * plane + i] = Color.blue(px[i]) / 255f
        }
        return out
    }

    /** Halve repeatedly before the final bilinear resize so large photos don't alias. */
    private fun downscale(src: Bitmap, w: Int, h: Int): Bitmap {
        var cur = src
        while (cur.width / 2 >= w && cur.height / 2 >= h) {
            cur = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
        }
        return Bitmap.createScaledBitmap(cur, w, h, true)
    }

    fun hasTransparency(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        return px.count { Color.alpha(it) < 128 } > px.size / 100
    }
}
