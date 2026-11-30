package com.example.autodraw

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * v42: Edge-aware, spatially coherent labelling (hybrid engine).
 *
 * Old path: every pixel was assigned to its nearest k-means centre without looking at its neighbours; in gradient areas (sky, shadow, skin)
 * pixels flipped between centres, producing thin horizontal stripes and ragged borders. Each one cost extra strokes.
 * Patches (3x3 majority + speck removal + cleanRuns) used to fix this.
 *
 * New path: the label set (palette-aware k-means centres) stays the same. Labelling becomes an energy minimisation:
 *   E = Σ data(p, l_p) + Σ neighbour penalty(p, q) · [l_p != l_q]
 * data = Euclidean distance to the centre in compressed Lab space (the metric of the old path).
 * penalty = LAMBDA · exp(-(ΔLab/SIGMA)²): cheap on real edges (thin lines are kept), expensive in flat gradients
 * (stripes merge). Solver: sum of 8-direction SGM (semi-global matching); no maxflow needed, O(n·k·8).
 *
 * Offline reference (Potts model inspired by Pottslab + edge-aware penalty): map 400, k=12:
 * ~8-10% fewer strokes at equal ΔE compared with v41; on the face pass ΔE is also lower, strokes the same.
 * Pure Kotlin (no Android dependency), so it can be compiled standalone and checked bit-for-bit against the offline output.
 */
object HybridLabel {
    const val MAIN_LAMBDA = 140f
    const val FACE_LAMBDA = 45f
    const val SIGMA = 12f
    private const val W_MIN = 0.08f
    private const val EDGE_BLUR = 0.8f

    // 8 directions: horizontal (2), vertical (2), diagonal (4)
    private val DY = intArrayOf(0, 0, 1, -1, 1, 1, -1, -1)
    private val DX = intArrayOf(1, -1, 0, 0, 1, -1, 1, -1)

    /**
     * @param labc compressed Lab with lightly blurred chroma (w*h*3): the space k-means works in (data term)
     * @param labSharp sharp Lab (w*h*3): edge strength is measured here
     * @param cent centres (kc*3, in labc space)
     * @return label per pixel (0 until kc)
     */
    fun label(
        labc: FloatArray, labSharp: FloatArray, w: Int, h: Int,
        cent: FloatArray, kc: Int,
        lambda: Float = MAIN_LAMBDA, sigma: Float = SIGMA
    ): ByteArray? {
        val total = w * h
        val out = ByteArray(total)
        if (kc <= 1) return out
        // v45: don't crash on low-memory phones. If data + 1 accumulator + edge image (~2 copies) don't fit, returns null
        // (the caller falls back to the old nearest-centre path). Multithreading only when memory and cores are plentiful.
        val rt = Runtime.getRuntime()
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        val need = total.toLong() * (2L * kc + 6L) * 4L
        if (need > free / 2) return null
        val edge = gauss3(labSharp, w, h, EDGE_BLUR)
        val data = FloatArray(total * kc)
        for (i in 0 until total) {
            val l0 = labc[i * 3]
            val a0 = labc[i * 3 + 1]
            val b0 = labc[i * 3 + 2]
            val o = i * kc
            for (c in 0 until kc) {
                val x = l0 - cent[c * 3]
                val y = a0 - cent[c * 3 + 1]
                val z = b0 - cent[c * 3 + 2]
                data[o + c] = sqrt(x * x + y * y + z * z)
            }
        }
        val inv2 = 1f / (sigma * sigma)
        // the 8 directions are independent: at most 4 threads, each with its own accumulator (memory ~ total*kc*4 B * thread count)
        val per = total.toLong() * kc * 4L
        val nt = (minOf(48_000_000L, (free - need) / 3) / per).toInt().coerceIn(1, minOf(4, Runtime.getRuntime().availableProcessors() / 2))
        val accs = Array(nt) { FloatArray(total * kc) }
        if (nt == 1) {
            for (d in 0 until 8) sweep(data, accs[0], edge, w, h, kc, DY[d], DX[d], lambda, inv2)
        } else {
            val th = Array(nt) { t ->
                Thread {
                    var d = t
                    while (d < 8) { sweep(data, accs[t], edge, w, h, kc, DY[d], DX[d], lambda, inv2); d += nt }
                }.also { it.start() }
            }
            for (t in th) t.join()
        }
        for (i in 0 until total) {
            var best = 0
            var bv = Float.MAX_VALUE
            for (c in 0 until kc) {
                var v = 0f
                for (t in 0 until nt) v += accs[t][i * kc + c]
                if (v < bv) { bv = v; best = c }
            }
            out[i] = best.toByte()
        }
        return out
    }

    /** Penalty for neighbour pair (i, q) = lambda * max(exp(-(Δ/sigma)²), W_MIN). */
    private fun pen(e: FloatArray, i: Int, q: Int, lam: Float, inv2: Float): Float {
        val a = e[i * 3] - e[q * 3]
        val b = e[i * 3 + 1] - e[q * 3 + 1]
        val c = e[i * 3 + 2] - e[q * 3 + 2]
        var wt = exp(-(a * a + b * b + c * c) * inv2)
        if (wt < W_MIN) wt = W_MIN
        return lam * wt
    }

    /** SGM sum along one direction: L(p,l) = D(p,l) + min(L(q,l), min_l' L(q,l') + penalty) - min_l' L(q,l'), q = p - r. */
    private fun sweep(
        data: FloatArray, acc: FloatArray, edge: FloatArray,
        w: Int, h: Int, k: Int, dy: Int, dx: Int, lam: Float, inv2: Float
    ) {
        if (dy != 0) {
            var prev = FloatArray(w * k)
            var cur = FloatArray(w * k)
            var y = if (dy == 1) 0 else h - 1
            for (step in 0 until h) {
                val py = y - dy
                for (x in 0 until w) {
                    val i = y * w + x
                    val o = x * k
                    val di = i * k
                    val px = x - dx
                    if (py < 0 || py >= h || px < 0 || px >= w) {
                        for (c in 0 until k) {
                            val v = data[di + c]
                            cur[o + c] = v
                            acc[di + c] += v
                        }
                    } else {
                        val po = px * k
                        var m = prev[po]
                        for (c in 1 until k) { val v = prev[po + c]; if (v < m) m = v }
                        val lim = m + pen(edge, i, py * w + px, lam, inv2)
                        for (c in 0 until k) {
                            val pv = prev[po + c]
                            val cand = if (pv < lim) pv else lim
                            val v = data[di + c] + cand - m
                            cur[o + c] = v
                            acc[di + c] += v
                        }
                    }
                }
                val t = prev; prev = cur; cur = t
                y += dy
            }
        } else {
            var prev = FloatArray(h * k)
            var cur = FloatArray(h * k)
            var x = if (dx == 1) 0 else w - 1
            for (step in 0 until w) {
                val px = x - dx
                for (y in 0 until h) {
                    val i = y * w + x
                    val o = y * k
                    val di = i * k
                    if (px < 0 || px >= w) {
                        for (c in 0 until k) {
                            val v = data[di + c]
                            cur[o + c] = v
                            acc[di + c] += v
                        }
                    } else {
                        var m = prev[o]
                        for (c in 1 until k) { val v = prev[o + c]; if (v < m) m = v }
                        val lim = m + pen(edge, i, y * w + px, lam, inv2)
                        for (c in 0 until k) {
                            val pv = prev[o + c]
                            val cand = if (pv < lim) pv else lim
                            val v = data[di + c] + cand - m
                            cur[o + c] = v
                            acc[di + c] += v
                        }
                    }
                }
                val t = prev; prev = cur; cur = t
                x += dx
            }
        }
    }

    /** Separable Gaussian (border: reflect), 3 channels, radius = int(4σ+0.5) (same as scipy.ndimage.gaussian_filter). */
    internal fun gauss3(src: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        val r = (4f * sigma + 0.5f).toInt()
        val ker = FloatArray(2 * r + 1)
        var s = 0f
        for (i in -r..r) { ker[i + r] = exp(-0.5f * i * i / (sigma * sigma)); s += ker[i + r] }
        for (i in ker.indices) ker[i] /= s
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3) {
            var v = 0f
            for (j in -r..r) v += ker[j + r] * src[(y * w + refl(x + j, w)) * 3 + c]
            tmp[(y * w + x) * 3 + c] = v
        }
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3) {
            var v = 0f
            for (j in -r..r) v += ker[j + r] * tmp[(refl(y + j, h) * w + x) * 3 + c]
            out[(y * w + x) * 3 + c] = v
        }
        return out
    }

    private fun refl(i: Int, n: Int): Int {
        var j = i
        if (j < 0) j = -j - 1
        if (j >= n) j = 2 * n - j - 1
        return if (j < 0) 0 else if (j >= n) n - 1 else j
    }
}
