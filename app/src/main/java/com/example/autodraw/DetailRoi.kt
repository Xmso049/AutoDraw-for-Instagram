package com.example.autodraw

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v49: generalisation of the face pass. The main map (≈400 px) loses thin areas such as the fingers of a hand, cords and text.
 * The region(s) with the highest error (colour difference between the source image and the palettised main map) are found and, like the face,
 * drawn separately at screen resolution with their own palette. Offline test: region error ΔE 15 → 9–11, ~+700 strokes per region.
 * No detector is needed: the error is computed from the image itself.
 */
class DetailPass(val cl: ColorLayers, val rect: RectF)

object DetailRoi {
    const val SIDE_FRAC = 0.16f     // region side = 16% of the longest side
    const val MIN_RATIO = 1.35f     // region error must be at least this multiple of the average error of the rest of the area

    /** Difference between the source and the palettised map (redmean RGB distance), downsampled to a half-resolution error grid. */
    private fun errGrid(bmp: Bitmap, cl: ColorLayers): Triple<FloatArray, Int, Int> {
        val hw = min(bmp.width, cl.w * 2)
        val hh = max(1, (hw.toLong() * bmp.height / bmp.width).toInt())
        val sb = Bitmap.createScaledBitmap(bmp, hw, hh, true)
        val px = IntArray(hw * hh)
        sb.getPixels(px, 0, hw, 0, 0, hw, hh)
        if (sb !== bmp) sb.recycle()
        val gw = hw / 2
        val gh = hh / 2
        val g = FloatArray(gw * gh)
        for (gy in 0 until gh) {
            val my = min(cl.h - 1, (gy * 2) * cl.h / hh)
            for (gx in 0 until gw) {
                val mx = min(cl.w - 1, (gx * 2) * cl.w / hw)
                val c = cl.colors[cl.labels[my * cl.w + mx].toInt() and 0xFF]
                val p = px[(gy * 2) * hw + gx * 2]
                val dr = ((p shr 16) and 0xFF) - ((c shr 16) and 0xFF)
                val dg = ((p shr 8) and 0xFF) - ((c shr 8) and 0xFF)
                val db = (p and 0xFF) - (c and 0xFF)
                val rm = (((p shr 16) and 0xFF) + ((c shr 16) and 0xFF)) / 2f
                g[gy * gw + gx] = sqrt((2f + rm / 256f) * dr * dr + 4f * dg * dg + (2f + (255f - rm) / 256f) * db * db)
            }
        }
        return Triple(g, gw, gh)
    }

    /** The [count] regions with the highest error (normalised 0..1). [exclude]: face region (not chosen again). */
    fun pick(bmp: Bitmap, cl: ColorLayers, exclude: RectF?, count: Int): List<RectF> {
        if (count <= 0) return emptyList()
        val (g, gw, gh) = errGrid(bmp, cl)
        if (gw < 16 || gh < 16) return emptyList()
        val mask = BooleanArray(gw * gh)
        fun block(r: RectF, grow: Float) {
            val x0 = ((r.left - grow) * gw).toInt().coerceIn(0, gw)
            val x1 = ((r.right + grow) * gw).toInt().coerceIn(0, gw)
            val y0 = ((r.top - grow) * gh).toInt().coerceIn(0, gh)
            val y1 = ((r.bottom + grow) * gh).toInt().coerceIn(0, gh)
            for (y in y0 until y1) for (x in x0 until x1) mask[y * gw + x] = true
        }
        if (exclude != null) block(exclude, 0f)
        val side = (SIDE_FRAC * max(gw, gh)).roundToInt()
        val ww = min(side, gw)
        val wh = min(side, gh)
        val res = ArrayList<RectF>()
        for (round in 0 until count) {
            // integral image (masked cells are 0)
            val ii = DoubleArray((gw + 1) * (gh + 1))
            var tot = 0.0
            var cnt = 0
            for (y in 0 until gh) {
                var row = 0.0
                for (x in 0 until gw) {
                    val v = if (mask[y * gw + x]) 0f else g[y * gw + x]
                    if (!mask[y * gw + x]) { tot += v; cnt++ }
                    row += v
                    ii[(y + 1) * (gw + 1) + x + 1] = ii[y * (gw + 1) + x + 1] + row
                }
            }
            if (cnt < ww * wh) break
            val mean = tot / cnt
            var best = -1.0
            var bx = 0
            var by = 0
            var y = 0
            while (y + wh <= gh) {
                var x = 0
                while (x + ww <= gw) {
                    val s = ii[(y + wh) * (gw + 1) + x + ww] - ii[y * (gw + 1) + x + ww] - ii[(y + wh) * (gw + 1) + x] + ii[y * (gw + 1) + x]
                    if (s > best) { best = s; bx = x; by = y }
                    x += 2
                }
                y += 2
            }
            val score = best / (ww * wh)
            DrawLog.log("DETAIL pick round=$round score=%.1f mean=%.1f ratio=%.2f at=%d,%d".format(score, mean, if (mean > 0) score / mean else 0.0, bx, by))
            if (mean <= 0 || score < MIN_RATIO * mean) break
            val r = RectF(bx.toFloat() / gw, by.toFloat() / gh, (bx + ww).toFloat() / gw, (by + wh).toFloat() / gh)
            res.add(r)
            block(r, 0.02f)
        }
        return res
    }

    /** Builds the region at screen resolution with its own palette. [scr]: screen pixels / source pixels. */
    fun buildPass(bmp: Bitmap, r: RectF, n: Int, dark: Boolean, scr: Float): ColorLayers? {
        val x0 = (r.left * bmp.width).toInt().coerceIn(0, bmp.width - 2)
        val y0 = (r.top * bmp.height).toInt().coerceIn(0, bmp.height - 2)
        val cw = (r.width() * bmp.width).toInt().coerceIn(2, bmp.width - x0)
        val ch = (r.height() * bmp.height).toInt().coerceIn(2, bmp.height - y0)
        if (cw < 48 || ch < 48) return null
        val crop = Bitmap.createBitmap(bmp, x0, y0, cw, ch)
        val side = (max(cw, ch) * scr).roundToInt().coerceIn(100, 600)
        return ColorQuant.build(crop, min(8, max(6, n)), side, dark, HybridLabel.FACE_LAMBDA)
    }
}
