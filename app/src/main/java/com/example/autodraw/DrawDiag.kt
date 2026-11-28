package com.example.autodraw

import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.hypot
import kotlin.math.max

/**
 * Stage 1 diagnostic records. ONLY measures and writes logs; doesn't change drawing behavior, speed or lines.
 *  - Overlap: a 2 px cell grid over the screen frame; when each stroke finishes, counts how many of its cells are new, how many are
 *    places the SAME layer already painted (self = unnecessary overdraw / redraw), and how many are over a
 *    previous layer (other = expected lower layer).
 *  - P histogram: color progress P of the line samples in verification (0 = not painted at all, 1 = full target color).
 */
object DrawDiag {
    private const val CELL = 2

    @Volatile var ready = false
    private var ox = 0f
    private var oy = 0f
    private var gw = 0
    private var gh = 0
    private var cov = ShortArray(0)
    private var stamp = IntArray(0)
    private var sid = 0

    class Acc {
        var strokes = 0
        var cells = 0L
        var nw = 0L
        var self = 0L
        var other = 0L
        var heavy = 0   // number of lines where >= 30% of the cells are already painted by the same layer
    }

    private var layerAcc = Acc()

    fun begin(frame: RectF) {
        try {
            ox = frame.left
            oy = frame.top
            gw = (frame.width() / CELL).toInt() + 2
            gh = (frame.height() / CELL).toInt() + 2
            if (gw < 4 || gh < 4 || gw.toLong() * gh > 4_000_000L) {
                ready = false
                return
            }
            cov = ShortArray(gw * gh)
            stamp = IntArray(gw * gh)
            sid = 0
            layerAcc = Acc()
            ready = true
        } catch (_: Throwable) {
            ready = false
        }
    }

    /** Writes a line into the grid. Returns: [new, self, other] cell counts. [layer] is a 0-based layer. */
    fun mark(layer: Int, pts: List<PointF>, brush: Float): IntArray {
        val res = IntArray(3)
        if (!ready || pts.isEmpty()) return res
        try {
            val id = (layer + 2)   // 0 = empty; outline etc. layer=-1 -> 1
            val cur = ++sid
            val rad = max(0, ((brush - 1f) / (2f * CELL)).toInt())
            fun stampAt(x: Float, y: Float) {
                val cx = ((x - ox) / CELL).toInt()
                val cy = ((y - oy) / CELL).toInt()
                for (dy in -rad..rad) for (dx in -rad..rad) {
                    val xx = cx + dx
                    val yy = cy + dy
                    if (xx < 0 || yy < 0 || xx >= gw || yy >= gh) continue
                    val i = yy * gw + xx
                    if (stamp[i] == cur) continue
                    stamp[i] = cur
                    val v = cov[i].toInt()
                    if (v == 0) res[0]++ else if (v == id) res[1]++ else res[2]++
                    cov[i] = id.toShort()
                }
            }
            if (pts.size == 1) stampAt(pts[0].x, pts[0].y)
            for (k in 1 until pts.size) {
                val x0 = pts[k - 1].x
                val y0 = pts[k - 1].y
                val x1 = pts[k].x
                val y1 = pts[k].y
                val n = max(1, (hypot(x1 - x0, y1 - y0) / CELL).toInt() + 1)
                for (t in 0..n) stampAt(x0 + (x1 - x0) * t / n, y0 + (y1 - y0) * t / n)
            }
            val tot = res[0] + res[1] + res[2]
            val a = layerAcc
            a.strokes++
            a.cells += tot
            a.nw += res[0]
            a.self += res[1]
            a.other += res[2]
            if (tot > 0 && res[1] * 100 >= tot * 30) a.heavy++
        } catch (_: Throwable) {
        }
        return res
    }

    /** Called when a layer ends: summary line and counter reset. */
    fun layerSummary(layerNo: Int): String {
        val a = layerAcc
        layerAcc = Acc()
        val t = max(1L, a.cells)
        return "OVERLAP layer=$layerNo strokes=${a.strokes} cells=${a.cells} new=${a.nw * 100 / t}% self=${a.self * 100 / t}% " +
            "other=${a.other * 100 / t}% heavySelfStrokes=${a.heavy} (cell=${CELL}px)"
    }

    fun coords(list: List<List<PointF>>, max: Int): String {
        val sb = StringBuilder()
        var n = 0
        for (st in list) {
            if (st.isEmpty()) continue
            if (n++ >= max) {
                sb.append(" ...+").append(list.size - max)
                break
            }
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(st[0].x.toInt()).append(',').append(st[0].y.toInt())
            if (st.size > 1) sb.append('>').append(st[st.size - 1].x.toInt()).append(',').append(st[st.size - 1].y.toInt())
        }
        return sb.toString()
    }

    // ---- P histogram (verification) ----
    private val hC = IntArray(4)
    private val hM = IntArray(4)
    private val pSum = DoubleArray(7)
    private val pCnt = IntArray(7)

    fun pAt(pa: IntArray, pb: IntArray, i: Int, color: Int): Float {
        val cr = ((color shr 16) and 255) - ((pb[i] shr 16) and 255)
        val cg = ((color shr 8) and 255) - ((pb[i] shr 8) and 255)
        val cb = (color and 255) - (pb[i] and 255)
        val den = cr * cr + cg * cg + cb * cb
        if (den <= 0) return 0f
        val ar = ((pa[i] shr 16) and 255) - ((pb[i] shr 16) and 255)
        val ag = ((pa[i] shr 8) and 255) - ((pb[i] shr 8) and 255)
        val ab = (pa[i] and 255) - (pb[i] and 255)
        return ((ar * cr + ag * cg + ab * cb).toFloat() / den).coerceIn(-0.5f, 1.5f)
    }

    private fun bucket(p: Float): Int = if (p < 0.35f) 0 else if (p < 0.7f) 1 else if (p < 1.1f) 2 else 3

    fun addSample(pCenter: Float, pMax: Float) {
        hC[bucket(pCenter)]++
        hM[bucket(pMax)]++
    }

    /** P at a vertical offset from the middle of a horizontal line (offset -3..3): is there a gap between rows (±rowStep/2)? */
    fun addProfile(off: Int, p: Float) {
        val k = off + 3
        if (k < 0 || k > 6) return
        pSum[k] += p.toDouble()
        pCnt[k]++
    }

    fun flush(): String {
        val sb = StringBuilder()
        sb.append("Pcenter[<.35 ${hC[0]} | <.7 ${hC[1]} | <1.1 ${hC[2]} | >=1.1 ${hC[3]}] ")
        sb.append("Pmax3x3[${hM[0]} | ${hM[1]} | ${hM[2]} | ${hM[3]}] ")
        sb.append("rowProfile(dy=-3..3)=")
        for (k in 0..6) {
            if (k > 0) sb.append(' ')
            sb.append(if (pCnt[k] > 0) "%.2f".format(pSum[k] / pCnt[k]) else "-")
        }
        sb.append(" n=").append(pCnt[3])
        for (k in 0..3) {
            hC[k] = 0
            hM[k] = 0
        }
        for (k in 0..6) {
            pSum[k] = 0.0
            pCnt[k] = 0
        }
        return sb.toString()
    }
}
