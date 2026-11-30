package com.example.autodraw

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Anime face detection. OpenCV's lbpcascade_animeface cascade (by nagadomi; used as published, the repository states no licence) is run in plain Kotlin;
 * the cascade is converted to a simple number format in assets/animeface.txt (OpenCV is not needed).
 * An offline reference gave the same boxes as OpenCV (anime character, girl face, car/woman drawing).
 * Returns null if nothing is found; the caller falls back to the old behaviour.
 */
object FaceDetect {
    private const val WIN = 24
    private var state = 0                 // 0 = not loaded, 1 = ready, -1 = failed
    private var nStages = 0
    private var stageStart = IntArray(0)  // nStages + 1
    private var stageThr = FloatArray(0)
    private var wFeat = IntArray(0)
    private var wSub = IntArray(0)        // 8 numbers per weak classifier
    private var wL0 = FloatArray(0)
    private var wL1 = FloatArray(0)
    private var fx = IntArray(0)
    private var fy = IntArray(0)
    private var fw = IntArray(0)
    private var fh = IntArray(0)

    @Synchronized
    private fun load(ctx: Context): Boolean {
        if (state != 0) return state == 1
        try {
            val text = ctx.assets.open("animeface.txt").bufferedReader().use { it.readText() }
            val tk = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            var p = 0
            val ns = tk[p++].toInt()
            val starts = IntArray(ns + 1)
            val thr = FloatArray(ns)
            val feat = ArrayList<Int>()
            val sub = ArrayList<Int>()
            val l0 = ArrayList<Float>()
            val l1 = ArrayList<Float>()
            var wc = 0
            for (s in 0 until ns) {
                val n = tk[p++].toInt()
                thr[s] = tk[p++].toFloat()
                starts[s] = wc
                for (i in 0 until n) {
                    feat.add(tk[p++].toInt())
                    for (j in 0 until 8) sub.add(tk[p++].toLong().toInt())
                    l0.add(tk[p++].toFloat())
                    l1.add(tk[p++].toFloat())
                    wc++
                }
            }
            starts[ns] = wc
            val nf = tk[p++].toInt()
            val ax = IntArray(nf)
            val ay = IntArray(nf)
            val aw = IntArray(nf)
            val ah = IntArray(nf)
            for (i in 0 until nf) {
                ax[i] = tk[p++].toInt()
                ay[i] = tk[p++].toInt()
                aw[i] = tk[p++].toInt()
                ah[i] = tk[p++].toInt()
            }
            nStages = ns
            stageStart = starts
            stageThr = thr
            wFeat = feat.toIntArray()
            wSub = sub.toIntArray()
            wL0 = l0.toFloatArray()
            wL1 = l1.toFloatArray()
            fx = ax; fy = ay; fw = aw; fh = ah
            state = 1
        } catch (e: Throwable) {
            DrawLog.log("FACE load failed: ${e.message}")
            state = -1
        }
        return state == 1
    }

    /** ii: (width+1) x (height+1) integral image, stride = width+1. */
    private fun passes(ii: IntArray, stride: Int, x: Int, y: Int): Boolean {
        for (s in 0 until nStages) {
            var sum = 0f
            for (wi in stageStart[s] until stageStart[s + 1]) {
                val f = wFeat[wi]
                val bx = x + fx[f]
                val by = y + fy[f]
                val cw = fw[f]
                val ch = fh[f]
                val r0 = by * stride
                val r1 = (by + ch) * stride
                val r2 = (by + 2 * ch) * stride
                val r3 = (by + 3 * ch) * stride
                val c1 = bx + cw
                val c2 = bx + 2 * cw
                val c3 = bx + 3 * cw
                val p00 = ii[r0 + bx]; val p01 = ii[r0 + c1]; val p02 = ii[r0 + c2]; val p03 = ii[r0 + c3]
                val p10 = ii[r1 + bx]; val p11 = ii[r1 + c1]; val p12 = ii[r1 + c2]; val p13 = ii[r1 + c3]
                val p20 = ii[r2 + bx]; val p21 = ii[r2 + c1]; val p22 = ii[r2 + c2]; val p23 = ii[r2 + c3]
                val p30 = ii[r3 + bx]; val p31 = ii[r3 + c1]; val p32 = ii[r3 + c2]; val p33 = ii[r3 + c3]
                val cv = p11 - p12 - p21 + p22
                var code = 0
                if (p00 - p01 - p10 + p11 >= cv) code = code or 128
                if (p01 - p02 - p11 + p12 >= cv) code = code or 64
                if (p02 - p03 - p12 + p13 >= cv) code = code or 32
                if (p12 - p13 - p22 + p23 >= cv) code = code or 16
                if (p22 - p23 - p32 + p33 >= cv) code = code or 8
                if (p21 - p22 - p31 + p32 >= cv) code = code or 4
                if (p20 - p21 - p30 + p31 >= cv) code = code or 2
                if (p10 - p11 - p20 + p21 >= cv) code = code or 1
                val bit = (wSub[wi * 8 + (code shr 5)] ushr (code and 31)) and 1
                sum += if (bit == 1) wL0[wi] else wL1[wi]
            }
            if (sum < stageThr[s]) return false
        }
        return true
    }

    private fun equalize(g: IntArray) {
        val hist = IntArray(256)
        for (v in g) hist[v]++
        var cum = 0
        val cdf = IntArray(256)
        for (i in 0 until 256) { cum += hist[i]; cdf[i] = cum }
        var first = 0
        while (first < 256 && hist[first] == 0) first++
        if (first >= 256) return
        val cmin = cdf[first]
        val total = g.size
        if (total - cmin <= 0) return
        val lut = IntArray(256)
        for (i in 0 until 256) lut[i] = (((cdf[i] - cmin).toFloat() / (total - cmin)) * 255f).roundToInt().coerceIn(0, 255)
        for (i in g.indices) g[i] = lut[g[i]]
    }

    private fun resizeBilinear(src: IntArray, w: Int, h: Int, dw: Int, dh: Int): IntArray {
        val out = IntArray(dw * dh)
        val sx = w.toFloat() / dw
        val sy = h.toFloat() / dh
        for (y in 0 until dh) {
            val fyy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (h - 1).toFloat())
            val y0 = fyy.toInt()
            val y1 = min(h - 1, y0 + 1)
            val wy = fyy - y0
            for (x in 0 until dw) {
                val fxx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (w - 1).toFloat())
                val x0 = fxx.toInt()
                val x1 = min(w - 1, x0 + 1)
                val wx = fxx - x0
                val a = src[y0 * w + x0] * (1f - wx) + src[y0 * w + x1] * wx
                val b = src[y1 * w + x0] * (1f - wx) + src[y1 * w + x1] * wx
                out[y * dw + x] = (a * (1f - wy) + b * wy).roundToInt()
            }
        }
        return out
    }

    /** Returns the box of the most reliable face (0..1 in image space); null if none. */
    fun detect(ctx: Context, src: Bitmap): RectF? {
        if (!load(ctx)) return null
        try {
            val t0 = System.nanoTime()
            val s = min(1f, 640f / max(src.width, src.height))
            val w = max(1, (src.width * s).roundToInt())
            val h = max(1, (src.height * s).roundToInt())
            val small = if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, 0, 0, w, h)
            if (small !== src) small.recycle()
            val gray = IntArray(w * h)
            for (i in px.indices) {
                val c = px[i]
                gray[i] = ((299 * ((c shr 16) and 255) + 587 * ((c shr 8) and 255) + 114 * (c and 255)) / 1000).coerceIn(0, 255)
            }
            equalize(gray)
            val raw = ArrayList<IntArray>()
            var factor = 1.0
            while (true) {
                val sw = (w / factor).roundToInt()
                val sh = (h / factor).roundToInt()
                if (sw - WIN <= 0 || sh - WIN <= 0) break
                val im = if (factor == 1.0) gray else resizeBilinear(gray, w, h, sw, sh)
                val stride = sw + 1
                val ii = IntArray(stride * (sh + 1))
                for (y in 0 until sh) {
                    var row = 0
                    for (x in 0 until sw) {
                        row += im[y * sw + x]
                        ii[(y + 1) * stride + x + 1] = ii[y * stride + x + 1] + row
                    }
                }
                val step = if (factor > 2.0) 1 else 2
                var y = 0
                while (y <= sh - WIN) {
                    var x = 0
                    while (x <= sw - WIN) {
                        if (passes(ii, stride, x, y)) {
                            val rs = (WIN * factor).roundToInt()
                            raw.add(intArrayOf((x * factor).roundToInt(), (y * factor).roundToInt(), rs, rs))
                        }
                        x += step
                    }
                    y += step
                }
                factor *= 1.1
            }
            // Cluster similar boxes (OpenCV groupRectangles, eps 0.2); clusters with at least 3 boxes are valid
            val n = raw.size
            val par = IntArray(n) { it }
            fun find(a: Int): Int {
                var v = a
                while (par[v] != v) { par[v] = par[par[v]]; v = par[v] }
                return v
            }
            for (i in 0 until n) for (j in i + 1 until n) {
                val a = raw[i]
                val b = raw[j]
                val d = 0.2f * (min(a[2], b[2]) + min(a[3], b[3])) * 0.5f
                if (abs(a[0] - b[0]) <= d && abs(a[1] - b[1]) <= d &&
                    abs(a[0] + a[2] - b[0] - b[2]) <= d && abs(a[1] + a[3] - b[1] - b[3]) <= d
                ) par[find(i)] = find(j)
            }
            val groups = HashMap<Int, ArrayList<IntArray>>()
            for (i in 0 until n) groups.getOrPut(find(i)) { ArrayList() }.add(raw[i])
            var best: RectF? = null
            var bestScore = -1f
            for (g in groups.values) {
                if (g.size <= 5) continue
                var sx = 0f; var sy = 0f; var sw2 = 0f; var sh2 = 0f
                for (r in g) { sx += r[0]; sy += r[1]; sw2 += r[2]; sh2 += r[3] }
                val c = g.size.toFloat()
                val rx = sx / c; val ry = sy / c; val rw = sw2 / c; val rh = sh2 / c
                val score = c * rw
                if (score > bestScore) {
                    bestScore = score
                    best = RectF(
                        (rx / w).coerceIn(0f, 1f), (ry / h).coerceIn(0f, 1f),
                        ((rx + rw) / w).coerceIn(0f, 1f), ((ry + rh) / h).coerceIn(0f, 1f)
                    )
                }
            }
            DrawLog.log("FACE detect ${(System.nanoTime() - t0) / 1_000_000}ms raw=$n rect=${best?.let { "%.3f,%.3f,%.3f,%.3f".format(it.left, it.top, it.right, it.bottom) } ?: "yok"}")
            return best
        } catch (e: Throwable) {
            DrawLog.log("FACE detect ERR ${e.message}")
            return null
        }
    }
}
