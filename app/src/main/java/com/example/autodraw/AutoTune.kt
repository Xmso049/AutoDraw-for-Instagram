package com.example.autodraw

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Looks at the image at a small size and picks the app settings itself:
 * drawing style, detail, edges, hatch density, shading and number of colors.
 * (Values use the same scale as the sliders; they can be changed by hand afterwards.)
 */
object AutoTune {

    class Result(
        val mode: Int,        // 0 lines, 1 shading, 2 mixed, 3 color
        val detail: Int,      // 0..100
        val edge: Int,        // 0..100
        val spacing: Int,     // spacingP (small = dense)
        val tone: Int,        // 0..100
        val colors: Int,      // 3..8
        val simplify: Int     // 1..8 (small = fine detail is kept)
    )

    /** [igDark]: the actual background of Instagram's draw screen (the user's choice), not the brightness of the image. */
    fun analyze(src: Bitmap, igDark: Boolean): Result {
        val sc = min(1f, 128f / max(src.width, src.height))
        val w = max(16, (src.width * sc).roundToInt())
        val h = max(16, (src.height * sc).roundToInt())
        val bmp = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        if (bmp !== src) bmp.recycle()
        val n = w * h

        val dark = igDark
        val bgv = if (dark) 0f else 255f

        val lum = FloatArray(n)
        val bins = IntArray(64)
        var mrg = 0.0
        var myb = 0.0
        var chromaticPixels = 0
        val rgA = FloatArray(n)
        val ybA = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val a = (c ushr 24) / 255f
            val r = ((c shr 16) and 255) * a + bgv * (1f - a)
            val g = ((c shr 8) and 255) * a + bgv * (1f - a)
            val b = (c and 255) * a + bgv * (1f - a)
            lum[i] = 0.299f * r + 0.587f * g + 0.114f * b
            rgA[i] = r - g
            ybA[i] = 0.5f * (r + g) - b
            if (sqrt(rgA[i] * rgA[i] + ybA[i] * ybA[i]) > 22f) chromaticPixels++
            mrg += rgA[i]
            myb += ybA[i]
            bins[((r.toInt() shr 6) shl 4) or ((g.toInt() shr 6) shl 2) or (b.toInt() shr 6)]++
        }
        mrg /= n
        myb /= n
        var vrg = 0.0
        var vyb = 0.0
        for (i in 0 until n) {
            vrg += (rgA[i] - mrg) * (rgA[i] - mrg)
            vyb += (ybA[i] - myb) * (ybA[i] - myb)
        }
        val colorful = sqrt(vrg / n + vyb / n) + 0.3 * sqrt(mrg * mrg + myb * myb)
        val chromaticRatio = chromaticPixels.toFloat() / n

        // Contrast stretch (2nd to 98th percentile), same logic as ImageTracer
        val hist = IntArray(256)
        for (v in lum) hist[v.toInt().coerceIn(0, 255)]++
        var lo = 0
        var acc = 0
        while (lo < 255 && acc + hist[lo] < n * 0.02f) { acc += hist[lo]; lo++ }
        var hi = 255
        acc = 0
        while (hi > 0 && acc + hist[hi] < n * 0.02f) { acc += hist[hi]; hi-- }
        if (hi - lo < 10) { lo = 0; hi = 255 }
        val range = (hi - lo).toFloat()
        val s = FloatArray(n) { ((lum[it] - lo) / range).coerceIn(0f, 1f) }

        var toneSum = 0f
        var extreme = 0
        for (v in s) {
            toneSum += if (dark) v else 1f - v
            if (v < 0.15f || v > 0.85f) extreme++
        }
        val toneMean = toneSum / n
        val bimodal = extreme.toFloat() / n

        // Edge density (Sobel)
        var edges = 0
        var strongEdges = 0
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val gx = (s[i - w + 1] + 2 * s[i + 1] + s[i + w + 1]) - (s[i - w - 1] + 2 * s[i - 1] + s[i + w - 1])
                val gy = (s[i + w - 1] + 2 * s[i + w] + s[i + w + 1]) - (s[i - w - 1] + 2 * s[i - w] + s[i - w + 1])
                val magnitude = sqrt(gx * gx + gy * gy) / 4f
                if (magnitude > 0.12f) edges++
                if (magnitude > 0.25f) strongEdges++
            }
        }
        val e = edges.toFloat() / n
        val strongRatio = strongEdges.toFloat() / n

        // Number of colors: how does the k-means error (SSE) in Lab space drop as k grows?
        // Pick the smallest k whose error falls below 8% of the single-color error; if none does (very colorful image), use 8.
        val sampleCols = min(w, 64)
        val sampleRows = min(h, max(1, 3072 / sampleCols))
        val m = sampleCols * sampleRows
        val sam = FloatArray(m * 3)
        var q = 0
        for (gy in 0 until sampleRows) {
            val y = min(h - 1, ((gy + 0.5f) * h / sampleRows).toInt())
            for (gx in 0 until sampleCols) {
                val x = min(w - 1, ((gx + 0.5f) * w / sampleCols).toInt())
                val c = px[y * w + x]
                val a = (c ushr 24) / 255f
                val rr = (((c shr 16) and 255) * a + bgv * (1f - a)).toInt().coerceIn(0, 255)
                val gg = (((c shr 8) and 255) * a + bgv * (1f - a)).toInt().coerceIn(0, 255)
                val bb = ((c and 255) * a + bgv * (1f - a)).toInt().coerceIn(0, 255)
                ColorQuant.rgbToLab((rr shl 16) or (gg shl 8) or bb, sam, q * 3)
                q++
            }
        }
        val sse = DoubleArray(13)
        for (kk in 1..12) {
            var bestE = Double.MAX_VALUE
            for (seed in 0 until 2) {
                val e = ColorQuant.kmeansRun(sam, m, kk, java.util.Random(7L + seed * 31L + kk * 101L)).second
                if (e < bestE) bestE = e
            }
            sse[kk] = bestE
        }
        val targetResidual = when {
            colorful > 55.0 && strongRatio > 0.08f -> 0.045
            colorful > 40.0 -> 0.055
            colorful > 25.0 -> 0.065
            else -> 0.08
        }
        // v30: ceiling 8 -> 12 (for edge-dense, non-halftone colour images). Offline test: k=8->12 mean error 12.1->10.9, face 19.8->16.5,
        // team 16.2->13; stroke count about +27%. On flat / few-colour images the error threshold already stops earlier.
        val domCap = if (colorful > 25.0) 12 else 8
        var dom = domCap
        for (kk in 2..domCap) {
            if (sse[kk] <= sse[1] * targetResidual) {
                dom = kk
                break
            }
        }

        // Halftone image: dense two-directional transitions at high resolution. Line/shading modes draw the dots
        // as rows of lines and ruin them; color mode (gray tones + line layer) turns them into real tones.
        var halftone = false
        run {
            val sc2 = min(1f, 320f / max(src.width, src.height))
            val w2 = max(16, (src.width * sc2).roundToInt())
            val h2 = max(16, (src.height * sc2).roundToInt())
            val b2 = Bitmap.createScaledBitmap(src, w2, h2, true)
            val p2 = IntArray(w2 * h2)
            b2.getPixels(p2, 0, w2, 0, 0, w2, h2)
            if (b2 !== src) b2.recycle()
            val g2 = FloatArray(w2 * h2)
            for (i in p2.indices) {
                val c = p2[i]
                val a = (c ushr 24) / 255f
                g2[i] = (0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)) * a + bgv * (1f - a)
            }
            val hm = ColorQuant.halftoneMask(g2, w2, h2)
            if (hm != null) {
                var c2 = 0
                for (b in hm) if (b) c2++
                halftone = c2 >= w2 * h2 * 0.04
            }
        }
        val mode = when {
            halftone -> 3
            colorful > 40.0 -> 3
            colorful > 24.0 && chromaticRatio > 0.015f -> 3
            e < 0.05f -> 1
            bimodal > 0.8f -> 0
            else -> 2
        }
        var detail = (25 + e * 200f).toInt().coerceIn(30, 70)
        // Color mode is heavy to compute: give images with dense edges (fine detail / text) slightly more resolution
        // Simplification removes small specks (text, thin lines): reduce it for images with dense edges
        // Offline port: the face stayed ~35 pixels wide (eye/lip 3-4 px); going from map side 386 -> 500
        // clearly improves eyes, lashes and mouth and does not increase strokes (8972 -> 8061), because the row count depends on the screen box.
        if (mode == 3) detail = if (!halftone && strongRatio > 0.12f) 100 else min(detail, if (strongRatio > 0.12f) 62 else 50)
        // Simplify removes small blobs (text, thin lines): reduce it on edge-dense images
        val simplify0 = when {
            strongRatio > 0.12f -> 2
            e > 0.14f -> 2
            e > 0.09f -> 3
            e > 0.05f -> 4
            else -> 5
        }
        // v30: if more than 8 colours were chosen, the minimum stripe width is at least 3: in offline tests (map 500) k=12 + simplify 3
        // lowered the error compared with k=8 + simplify 2 while raising strokes by +17% on a character and +5% on a face (k=12 + simplify 2: +27%).
        // At high resolution (detail 100) simplify 3 saves only ~4% strokes but erases eye detail -> stays at 2
        val simplify = if (dom > 8 && !halftone && detail < 100) max(simplify0, 3) else simplify0
        return Result(
            mode = mode,
            detail = detail,
            edge = (30 + bimodal * 30f).toInt().coerceIn(30, 65),
            spacing = (35 - e * 60f).toInt().coerceIn(10, 35),
            tone = (50 - (toneMean - 0.45f) * 100f).toInt().coerceIn(25, 75),
            colors = (if (halftone) dom.coerceIn(4, 6) else dom.coerceIn(3, 12)),
            simplify = simplify
        )
    }
}
