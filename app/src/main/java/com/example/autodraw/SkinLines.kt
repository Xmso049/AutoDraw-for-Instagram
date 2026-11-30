package com.example.autodraw

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * v39: in the face region, catches very low-contrast thin lines INSIDE the skin colour (mouth, nose).
 * Normal quantisation merged them into the skin colour and erased them. Tested offline: mouth+nose ≈ 15-30 pixels, hair/clothing don't leak in.
 * The lines are added to the labels as a separate fill layer (darker than the skin colour by DARK_GAP_LUM).
 */
object SkinLines {
    private const val T = 2.0f
    private const val MIN_COMP = 5
    private const val MAX_FRAC = 0.02f
    private const val GAP = 48          // above ColorFill.DARK_GAP_LUM (45): the skin is pulled inward from around the line

    private fun gauss(a: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        val r = max(1, (sigma * 3f).toInt())
        val k = FloatArray(2 * r + 1)
        var s = 0f
        for (i in -r..r) { k[i + r] = exp(-(i * i) / (2f * sigma * sigma)); s += k[i + r] }
        for (i in k.indices) k[i] /= s
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var v = 0f
            for (i in -r..r) v += k[i + r] * a[y * w + (x + i).coerceIn(0, w - 1)]
            tmp[y * w + x] = v
        }
        for (y in 0 until h) for (x in 0 until w) {
            var v = 0f
            for (i in -r..r) v += k[i + r] * tmp[(y + i).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = v
        }
        return out
    }

    private fun lum(c: Int) = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)

    fun attach(cl: ColorLayers): ColorLayers {
        try {
            return attach0(cl)
        } catch (e: Throwable) {
            DrawLog.log("SKINLINES ERR " + android.util.Log.getStackTraceString(e))
            return cl
        }
    }

    private fun attach0(cl: ColorLayers): ColorLayers {
        val w = cl.w
        val h = cl.h
        val n = w * h
        val fc = cl.fillCount
        if (fc < 3 || w < 40 || h < 40) return cl
        // 1) skin layers: light and low chroma
        val tmp = FloatArray(3)
        val skin = BooleanArray(fc)
        var anySkin = false
        var skinLum = 0f
        var skinCnt = 0
        val cnt = IntArray(fc)
        for (i in 0 until n) cnt[cl.labels[i].toInt()]++
        for (k in 0 until fc) {
            ColorQuant.rgbToLab(cl.colors[k], tmp, 0)
            if (tmp[0] > 70f && hypot(tmp[1], tmp[2]) < 30f) {
                skin[k] = true
                anySkin = true
                skinLum += lum(cl.colors[k]) * cnt[k]
                skinCnt += cnt[k]
            }
        }
        if (!anySkin || skinCnt < n / 20) return cl
        skinLum /= skinCnt
        // 2) line response: DoG on Lab L and chroma
        val L = FloatArray(n)
        val ch = FloatArray(n)
        for (i in 0 until n) {
            ColorQuant.rgbToLab(cl.rgb[i], tmp, 0)
            L[i] = tmp[0]
            ch[i] = hypot(tmp[1], tmp[2])
        }
        val l1 = gauss(L, w, h, 0.7f); val l2 = gauss(L, w, h, 2.0f)
        val c1 = gauss(ch, w, h, 0.7f); val c2 = gauss(ch, w, h, 2.0f)
        // 3) inside the skin (eroded by 2 pixels)
        var inner = BooleanArray(n) { skin[cl.labels[it].toInt()] }
        for (it0 in 0 until 2) {
            val nx = BooleanArray(n)
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                nx[i] = inner[i] && inner[i - 1] && inner[i + 1] && inner[i - w] && inner[i + w]
            }
            inner = nx
        }
        val cand = BooleanArray(n)
        var any = false
        for (i in 0 until n) {
            if (!inner[i]) continue
            val r = max(-(l1[i] - l2[i]), 0f) + 0.8f * max(c1[i] - c2[i], 0f)
            if (r > T) { cand[i] = true; any = true }
        }
        if (!any) return cl
        val sk = OutlineLayer.thin(cand, w, h)
        // 4) drop small components (8-neighbourhood)
        val comp = IntArray(n) { -1 }
        val keep = BooleanArray(n)
        var kept = 0
        val stack = IntArray(n)
        for (s in 0 until n) {
            if (!sk[s] || comp[s] >= 0) continue
            var sp = 0
            stack[sp++] = s; comp[s] = s
            val members = ArrayList<Int>()
            while (sp > 0) {
                val p = stack[--sp]; members.add(p)
                val px = p % w; val py = p / w
                for (dy in -1..1) for (dx in -1..1) {
                    val qx = px + dx; val qy = py + dy
                    if (qx < 0 || qy < 0 || qx >= w || qy >= h) continue
                    val q = qy * w + qx
                    if (sk[q] && comp[q] < 0) { comp[q] = s; stack[sp++] = q }
                }
            }
            if (members.size >= MIN_COMP) { for (m in members) keep[m] = true; kept += members.size }
        }
        if (kept == 0 || kept > n * MAX_FRAC) {
            DrawLog.log("SKINLINES none kept=$kept")
            return cl
        }
        // 5) line colour: mean of the original pixels; at least GAP darker than the skin brightness
        var sr = 0L; var sg = 0L; var sb = 0L
        for (i in 0 until n) if (keep[i]) {
            val c = cl.rgb[i]; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255
        }
        var r = sr.toFloat() / kept; var g = sg.toFloat() / kept; var b = sb.toFloat() / kept
        val ll = 0.299f * r + 0.587f * g + 0.114f * b
        val target = min(ll, skinLum - GAP)
        if (target < ll) { val f = max(target, 8f) / max(ll, 1f); r *= f; g *= f; b *= f }
        val col = (0xFF shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
        val lineLum = lum(col)
        // 6) new layer: insert at the position ordered by brightness
        var p = 0
        for (k in 0 until fc) if (lum(cl.colors[k]) < lineLum) p++
        val newLabels = ByteArray(n)
        for (i in 0 until n) {
            val l = cl.labels[i].toInt()
            newLabels[i] = (if (keep[i]) p else if (l >= p) l + 1 else l).toByte()
        }
        val cols = IntArray(cl.colors.size + 1)
        for (k in 0 until p) cols[k] = cl.colors[k]
        cols[p] = col
        for (k in p until cl.colors.size) cols[k + 1] = cl.colors[k]
        val prev: Bitmap = cl.preview.copy(Bitmap.Config.ARGB_8888, true)
        for (i in 0 until n) if (keep[i]) prev.setPixel(i % w, i / w, col)
        DrawLog.log("SKINLINES px=$kept layer=$p color=#%06X skinLum=%.0f".format(col and 0xFFFFFF, skinLum))
        return ColorLayers(w, h, newLabels, cols, prev, cl.rgb, cl.outline, cl.sparkle)
    }
}
