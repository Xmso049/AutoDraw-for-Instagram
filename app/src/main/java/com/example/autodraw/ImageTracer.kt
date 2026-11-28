package com.example.autodraw

import android.graphics.Bitmap
import android.graphics.PointF
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Turns the image into lines. Two techniques:
 *  - Edge: contrast correction -> Sobel -> thin edge -> tracing -> simplification
 *  - Shading: 3-pass (0°, 90°, 45°) hatch lines by the tone map
 */
object ImageTracer {

    /** mode: 0 = edges only, 1 = shading only, 2 = mixed */
    class Params(
        val maxSide: Int,
        val mode: Int,
        val edgeKeep: Int,
        val spacingFrac: Float,
        val toneShift: Float,
        val darkBg: Boolean
    )

    class Result(val strokes: List<List<PointF>>, val aspect: Float)

    private const val STEP = 0.5f
    private const val MAX_GAP = 1.5f
    private val DX = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
    private val DY = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)

    /** Is the image dark overall? (To choose the background automatically.) */
    fun isDark(src: Bitmap): Boolean {
        val s = Bitmap.createScaledBitmap(src, 32, 32, true)
        val px = IntArray(32 * 32)
        s.getPixels(px, 0, 32, 0, 0, 32, 32)
        if (s !== src) s.recycle()
        var sum = 0f
        for (c in px) {
            sum += 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
        }
        return sum / px.size < 110f
    }

    fun trace(src: Bitmap, p: Params): Result {
        val sc = min(1f, p.maxSide.toFloat() / max(src.width, src.height))
        val w = max(16, (src.width * sc).roundToInt())
        val h = max(16, (src.height * sc).roundToInt())
        val bmp = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        if (bmp !== src) bmp.recycle()
        val n = w * h

        // Grayscale; transparent pixels count as the background color
        val bgv = if (p.darkBg) 0f else 255f
        val g = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val a = (c ushr 24) / 255f
            val lum = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
            g[i] = lum * a + bgv * (1f - a)
        }

        // Contrast stretch (2nd to 98th percentile)
        val hist = IntArray(256)
        for (v in g) hist[v.toInt().coerceIn(0, 255)]++
        var lo = 0
        var acc = 0
        while (lo < 255 && acc + hist[lo] < n * 0.02f) { acc += hist[lo]; lo++ }
        var hi = 255
        acc = 0
        while (hi > 0 && acc + hist[hi] < n * 0.02f) { acc += hist[hi]; hi-- }
        if (hi - lo < 10) { lo = 0; hi = 255 }
        val range = (hi - lo).toFloat()
        val s = FloatArray(n) { ((g[it] - lo) / range).coerceIn(0f, 1f) }
        val sb = blur(s, w, h)

        val all = ArrayList<List<PointF>>()

        if (p.mode == 1 || p.mode == 2) {
            val tone = FloatArray(n) { if (p.darkBg) sb[it] else 1f - sb[it] }
            val spacing = max(1.5f, p.spacingFrac * w)
            all.addAll(shade(tone, w, h, spacing, p.toneShift))
        }
        if (p.mode == 0 || p.mode == 2) {
            // Brighten with gamma for detail in dark regions
            val eg = FloatArray(n) { 255f * sb[it].pow(0.6f) }
            all.addAll(edgeStrokes(eg, w, h, p.edgeKeep))
        }

        val norm = all.map { st -> st.map { PointF(it.x / w, it.y / h) } }
        return Result(norm, w.toFloat() / h.toFloat())
    }

    private fun blur(a: FloatArray, w: Int, h: Int): FloatArray {
        val b = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0f
            var cnt = 0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx
                val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) {
                    sum += a[yy * w + xx]
                    cnt++
                }
            }
            b[y * w + x] = sum / cnt
        }
        return b
    }

    /** Hatch lines by the tone map. The higher the tone, the more passes are drawn. */
    private fun shade(t: FloatArray, w: Int, h: Int, spacing: Float, shift: Float): List<List<PointF>> {
        val out = ArrayList<List<PointF>>()
        val thr = floatArrayOf(0.2f, 0.45f, 0.7f)
        val ang = doubleArrayOf(0.0, PI / 2, PI / 4)
        val cx = w / 2f
        val cy = h / 2f
        val r = hypot(w.toFloat(), h.toFloat()) / 2f

        for (pass in 0..2) {
            val th = thr[pass] + shift
            val dx = cos(ang[pass]).toFloat()
            val dy = sin(ang[pass]).toFloat()
            val px = -dy
            val py = dx
            var v = -r + pass * spacing / 3f
            var line = 0
            while (v <= r) {
                val sx = cx + v * px - r * dx
                val sy = cy + v * py - r * dy
                val runs = ArrayList<List<PointF>>()
                var runStart = -1f
                var lastOn = -1f
                var gap = 0f
                var u = 0f
                val end = 2f * r
                while (u <= end) {
                    val x = sx + u * dx
                    val y = sy + u * dy
                    val on = x >= 0f && y >= 0f && x < w && y < h && t[y.toInt() * w + x.toInt()] > th
                    if (on) {
                        if (runStart < 0f) runStart = u
                        lastOn = u
                        gap = 0f
                    } else if (runStart >= 0f) {
                        gap += STEP
                        if (gap > MAX_GAP) {
                            if (lastOn - runStart >= 1.5f) {
                                runs.add(listOf(
                                    PointF(sx + runStart * dx, sy + runStart * dy),
                                    PointF(sx + lastOn * dx, sy + lastOn * dy)
                                ))
                            }
                            runStart = -1f
                        }
                    }
                    u += STEP
                }
                if (runStart >= 0f && lastOn - runStart >= 1.5f) {
                    runs.add(listOf(
                        PointF(sx + runStart * dx, sy + runStart * dy),
                        PointF(sx + lastOn * dx, sy + lastOn * dy)
                    ))
                }
                // Back-and-forth order: so the hand travels little
                if (line % 2 == 1) {
                    for (i in runs.indices.reversed()) out.add(runs[i].reversed())
                } else {
                    out.addAll(runs)
                }
                line++
                v += spacing
            }
        }
        return out
    }

    private fun edgeStrokes(eg: FloatArray, w: Int, h: Int, keepPercent: Int): List<List<PointF>> {
        val margin = 3
        val mag = FloatArray(w * h)
        val dir = ByteArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = -eg[i - w - 1] + eg[i - w + 1] - 2f * eg[i - 1] + 2f * eg[i + 1] - eg[i + w - 1] + eg[i + w + 1]
            val gy = -eg[i - w - 1] - 2f * eg[i - w] - eg[i - w + 1] + eg[i + w - 1] + 2f * eg[i + w] + eg[i + w + 1]
            mag[i] = hypot(gx, gy)
            var ang = Math.toDegrees(atan2(gy.toDouble(), gx.toDouble()))
            if (ang < 0) ang += 180.0
            dir[i] = when {
                ang < 22.5 || ang >= 157.5 -> 0
                ang < 67.5 -> 1
                ang < 112.5 -> 2
                else -> 3
            }
        }

        val cand = BooleanArray(w * h)
        val vals = FloatArray(w * h)
        var vn = 0
        for (y in margin until h - margin) for (x in margin until w - margin) {
            val i = y * w + x
            val m = mag[i]
            if (m < 15f) continue
            val n1: Int
            val n2: Int
            when (dir[i].toInt()) {
                0 -> { n1 = i - 1; n2 = i + 1 }
                1 -> { n1 = i - w - 1; n2 = i + w + 1 }
                2 -> { n1 = i - w; n2 = i + w }
                else -> { n1 = i - w + 1; n2 = i + w - 1 }
            }
            if (m >= mag[n1] && m > mag[n2]) {
                cand[i] = true
                vals[vn++] = m
            }
        }

        val edge = BooleanArray(w * h)
        if (vn > 0) {
            java.util.Arrays.sort(vals, 0, vn)
            val keep = keepPercent.coerceIn(1, 100) / 100f
            val thr = vals[((vn - 1) * (1f - keep)).toInt().coerceIn(0, vn - 1)]
            for (i in edge.indices) edge[i] = cand[i] && mag[i] >= thr
        }

        val visited = BooleanArray(w * h)

        fun degree(i: Int): Int {
            val x = i % w
            val y = i / w
            var c = 0
            for (k in 0 until 8) {
                val xx = x + DX[k]
                val yy = y + DY[k]
                if (xx in 0 until w && yy in 0 until h && edge[yy * w + xx]) c++
            }
            return c
        }

        val raw = ArrayList<List<PointF>>()
        for (pass in 0..1) {
            for (i in 0 until w * h) {
                if (!edge[i] || visited[i]) continue
                if (pass == 0 && degree(i) != 1) continue
                var cx = i % w
                var cy = i / w
                visited[i] = true
                val pts = ArrayList<PointF>()
                pts.add(PointF(cx + 0.5f, cy + 0.5f))
                while (true) {
                    var nx = -1
                    var ny = -1
                    for (k in 0 until 8) {
                        val x = cx + DX[k]
                        val y = cy + DY[k]
                        if (x in 0 until w && y in 0 until h && edge[y * w + x] && !visited[y * w + x]) {
                            nx = x
                            ny = y
                            break
                        }
                    }
                    if (nx < 0) break
                    visited[ny * w + nx] = true
                    pts.add(PointF(nx + 0.5f, ny + 0.5f))
                    cx = nx
                    cy = ny
                }
                if (pts.size >= 4) {
                    val sp = simplify(pts, 0.7f)
                    if (sp.size >= 2 && pathLength(sp) >= 4f && !isFrameLine(sp, w, h)) raw.add(sp)
                }
            }
        }
        return order(raw)
    }

    /** Nearly straight, very long lines stuck to the image edge (frame artifacts) are dropped. */
    private fun isFrameLine(p: List<PointF>, w: Int, h: Int): Boolean {
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (q in p) {
            minX = min(minX, q.x); maxX = max(maxX, q.x)
            minY = min(minY, q.y); maxY = max(maxY, q.y)
        }
        val bw = maxX - minX
        val bh = maxY - minY
        if (bw <= 2f && bh >= 0.7f * h && (minX < 0.12f * w || minX > 0.88f * w)) return true
        if (bh <= 2f && bw >= 0.7f * w && (minY < 0.12f * h || minY > 0.88f * h)) return true
        return false
    }

    private fun pathLength(p: List<PointF>): Float {
        var l = 0f
        for (i in 1 until p.size) l += hypot(p[i].x - p[i - 1].x, p[i].y - p[i - 1].y)
        return l
    }

    private fun simplify(p: List<PointF>, eps: Float): List<PointF> {
        if (p.size < 3) return p
        val keep = BooleanArray(p.size)
        keep[0] = true
        keep[p.size - 1] = true
        val stack = ArrayList<IntArray>()
        stack.add(intArrayOf(0, p.size - 1))
        while (stack.isNotEmpty()) {
            val seg = stack.removeAt(stack.size - 1)
            val a = seg[0]
            val b = seg[1]
            var maxD = 0f
            var idx = -1
            for (i in a + 1 until b) {
                val d = distToSegment(p[i], p[a], p[b])
                if (d > maxD) { maxD = d; idx = i }
            }
            if (idx != -1 && maxD > eps) {
                keep[idx] = true
                stack.add(intArrayOf(a, idx))
                stack.add(intArrayOf(idx, b))
            }
        }
        val out = ArrayList<PointF>()
        for (i in p.indices) if (keep[i]) out.add(p[i])
        return out
    }

    private fun distToSegment(p: PointF, a: PointF, b: PointF): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val l2 = dx * dx + dy * dy
        if (l2 == 0f) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / l2).coerceIn(0f, 1f)
        return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
    }

    /** Nearest-neighbor ordering (reverses the line if needed). */
    private fun order(strokes: List<List<PointF>>): List<List<PointF>> {
        val remaining = strokes.toMutableList()
        val out = ArrayList<List<PointF>>(strokes.size)
        var cx = 0f
        var cy = 0f
        while (remaining.isNotEmpty()) {
            var best = -1
            var bestD = Float.MAX_VALUE
            var rev = false
            for (i in remaining.indices) {
                val s = remaining[i]
                val f = s.first()
                val l = s.last()
                val d1 = (f.x - cx) * (f.x - cx) + (f.y - cy) * (f.y - cy)
                val d2 = (l.x - cx) * (l.x - cx) + (l.y - cy) * (l.y - cy)
                if (d1 < bestD) { bestD = d1; best = i; rev = false }
                if (d2 < bestD) { bestD = d2; best = i; rev = true }
            }
            val s = remaining[best]
            remaining[best] = remaining[remaining.size - 1]
            remaining.removeAt(remaining.size - 1)
            val o = if (rev) s.reversed() else s
            out.add(o)
            cx = o.last().x
            cy = o.last().y
        }
        return out
    }
}
