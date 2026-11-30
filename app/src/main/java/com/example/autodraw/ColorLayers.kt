package com.example.autodraw

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import java.util.Arrays
import java.util.Random
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Color layers: a "layer index" for each pixel (sorted dark to light) and the layer colors.
 * labels: length w*h, values 0..count-1.
 */
class ColorLayers(
    val w: Int,
    val h: Int,
    val labels: ByteArray,
    val colors: IntArray,
    val preview: Bitmap,
    /** The real RGB of the downscaled image (kept so colors can be re-picked against Instagram's palette). */
    val rgb: IntArray,
    /**
     * Line (outline) layer: mask of the center-line pixels. If present, the LAST element of [colors] is this layer's
     * color (same as the darkest layer) and it is drawn on top, with continuous lines.
     */
    val outline: BooleanArray? = null,
    /**
     * Highlight layer: mask of small spots clearly lighter than their surroundings (eye highlights, starlight). If present,
     * the LAST element of [colors] is this layer's color and it is drawn last. Small light regions used to vanish completely in
     * normal fill because of the edge margin (rDark) pulled in from the darker neighbor; this layer does not apply that margin.
     */
    val sparkle: BooleanArray? = null
) {
    val count: Int get() = colors.size

    /** Number of colors shown to the user (excluding the line and highlight layers). */
    val fillCount: Int get() = count - (if (outline != null) 1 else 0) - (if (sparkle != null) 1 else 0)
}

/** Splits the image into N colors with k-means in Lab space. */
object ColorQuant {

    /** Chroma compression in k-means: c' = A*(sqrt(c+c0)-sqrt(c0)). */
    private const val DETAIL_T = 0f   // v28: off (offline gain ~1.5% error for +200 strokes: not worth it). 16f = on
    private const val CHROMA_A = 12f
    private const val CHROMA_C0 = 6f

    /** Flatness weight: the weight drops as sd/T grows; the lowest value is FLAT_FLOOR. */
    private const val FLAT_T = 6f
    private const val FLAT_FLOOR = 0.3f

    private val NX = intArrayOf(1, -1, 0, 0)
    private val NY = intArrayOf(0, 0, 1, -1)

    private val LIN = FloatArray(256) { i ->
        val c = i / 255f
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    private fun labF(t: Float): Float =
        if (t > 0.008856f) Math.cbrt(t.toDouble()).toFloat() else 7.787f * t + 16f / 116f

    private fun d2(a: FloatArray, ai: Int, b: FloatArray, bi: Int): Float {
        val x = a[ai] - b[bi]
        val y = a[ai + 1] - b[bi + 1]
        val z = a[ai + 2] - b[bi + 2]
        return x * x + y * y + z * z
    }

    fun build(src: Bitmap, n: Int, maxSide: Int, darkBg: Boolean, hybridLambda: Float = HybridLabel.MAIN_LAMBDA): ColorLayers {
        val sc = min(1f, maxSide.toFloat() / max(src.width, src.height))
        val w = max(16, (src.width * sc).roundToInt())
        val h = max(16, (src.height * sc).roundToInt())
        val bmp = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        if (bmp !== src) bmp.recycle()
        val total = w * h
        var tl = System.nanoTime()
        fun lap(name: String) {
            val t = System.nanoTime()
            DrawLog.log("BUILD $name ${(t - tl) / 1_000_000L}ms")
            tl = t
        }
        DrawLog.log("BUILD START map=${w}x$h n=$n maxSide=$maxSide darkBg=$darkBg src=${src.width}x${src.height}")

        // RGB (transparent pixels are blended with the background color) and Lab
        val bgv = if (darkBg) 0f else 255f
        val rgb = IntArray(total)
        val lab = FloatArray(total * 3)
        for (i in 0 until total) {
            val c = px[i]
            val a = (c ushr 24) / 255f
            val ri = (((c shr 16) and 255) * a + bgv * (1f - a)).roundToInt().coerceIn(0, 255)
            val gi = (((c shr 8) and 255) * a + bgv * (1f - a)).roundToInt().coerceIn(0, 255)
            val bi = ((c and 255) * a + bgv * (1f - a)).roundToInt().coerceIn(0, 255)
            rgb[i] = (ri shl 16) or (gi shl 8) or bi
            val lr = LIN[ri]
            val lg = LIN[gi]
            val lb = LIN[bi]
            val x = (0.4124f * lr + 0.3576f * lg + 0.1805f * lb) / 0.95047f
            val y = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
            val z = (0.0193f * lr + 0.1192f * lg + 0.9505f * lb) / 1.08883f
            val fx = labF(x)
            val fy = labF(y)
            val fz = labF(z)
            lab[i * 3] = 116f * fy - 16f
            lab[i * 3 + 1] = 500f * (fx - fy)
            lab[i * 3 + 2] = 200f * (fy - fz)
        }

        // Halftone (manga halftone dots, screentone): regions with dense transitions in both directions are
        // smoothed with a local average; real gray tones cluster instead of dots, and the line layer doesn't mistake dots for lines.
        run {
            val g = FloatArray(total) { 0.299f * ((rgb[it] shr 16) and 255) + 0.587f * ((rgb[it] shr 8) and 255) + 0.114f * (rgb[it] and 255) }
            val hm = halftoneMask(g, w, h)
            if (hm != null) {
                var cntH = 0
                for (b0 in hm) if (b0) cntH++
                if (cntH >= total / 50) {
                    smoothMasked(rgb, hm, w, h, 3)
                    for (i in 0 until total) if (hm[i]) rgbToLab(rgb[i], lab, i * 3)
                    DrawLog.log("BUILD halftone px=" + cntH + " of " + total)
                }
            }
        }

        // Local flatness weight: noisy / finely detailed (glitch) pixels count less in k-means, large flat areas
        // (body, clothing, etc.) count with full weight. This way the extra color slots don't just go to noise.
        lap("rgb+lab")
        val labSharp = lab.copyOf()   // v27: sharp, uncompressed Lab (for fine-detail recovery)
        val wgt = FloatArray(total)
        computeFlatness(lab, w, h, wgt)
        lap("flatness")

        // Only the chroma (a,b) channels are blurred slightly so JPEG/glitch noise
        // doesn't create crumb regions. Lightness (L) stays sharp, so black outlines aren't erased.
        blurChroma(lab, w, h)
        // Chroma is compressed with a square root so that pale tones very close to white (light sky blue, etc.) can
        // be told apart from white, and very vivid colors don't swallow all the clusters.
        compressChroma(lab, total)
        lap("chroma blur+compress")

        // Weighted samples for k-means (a pixel is picked with probability proportional to its flatness weight)
        var wsum = 0.0
        for (i in 0 until total) wsum += wgt[i]
        val pBase = min(1.0, 16000.0 / max(wsum, 1.0))
        val pick = Random(99L)
        val idx = IntArray(total)
        var m = 0
        for (i in 0 until total) {
            if (pick.nextDouble() < wgt[i] * pBase) idx[m++] = i
        }
        if (m < 64) {   // very small / empty image: evenly spaced samples
            val stride = max(1, total / 16000)
            m = 0
            var pi0 = 0
            while (pi0 < total) {
                idx[m++] = pi0
                pi0 += stride
            }
        }
        val sam = FloatArray(m * 3)
        for (q in 0 until m) {
            sam[q * 3] = lab[idx[q] * 3]
            sam[q * 3 + 1] = lab[idx[q] * 3 + 1]
            sam[q * 3 + 2] = lab[idx[q] * 3 + 2]
        }

        val k = n.coerceIn(2, 12)
        // Initial centers: the densest, mutually distinct peaks of the color histogram (not random).
        // This way large flat areas (white, sky blue, shirt blue...) are guaranteed their own cluster.
        val cent = lloyd(sam, m, k, peakInit(sam, m, k), 24).first
        lap("kmeans samples=$m k=$k")

        // Merge centers that are very close to each other (so the same color isn't asked for twice)
        val keep = ArrayList<Int>()
        for (c in 0 until k) {
            var dup = false
            for (c2 in keep) {
                if (d2(cent, c * 3, cent, c2 * 3) < 49f) {
                    dup = true
                    break
                }
            }
            if (!dup) keep.add(c)
        }
        val kc = keep.size
        val cc = FloatArray(kc * 3) { cent[keep[it / 3] * 3 + it % 3] }

        val labels: ByteArray
        if (DrawState.hybridEngine && kc >= 2) {
            val hl: ByteArray? = try { HybridLabel.label(lab, labSharp, w, h, cc, kc, hybridLambda) } catch (_: OutOfMemoryError) { null }
            if (hl == null) DrawLog.log("HYBRID out of memory -> old labelling")
            labels = hl ?: nearestLabels(lab, cc, kc, w, h)
        } else {
        // Assign each pixel to the nearest centre
        labels = ByteArray(total)
        for (i in 0 until total) {
            var bc = 0
            var bd = Float.MAX_VALUE
            for (c in 0 until kc) {
                val dd = d2(lab, i * 3, cc, c * 3)
                if (dd < bd) {
                    bd = dd
                    bc = c
                }
            }
            labels[i] = bc.toByte()
        }
        var darkL = 0
        for (c in 1 until kc) if (cc[c * 3] < cc[darkL * 3]) darkL = c
        var lightL = 0
        for (c in 1 until kc) if (cc[c * 3] > cc[lightL * 3]) lightL = c
        modeKeepDark(labels, w, h, kc, darkL, if (kc >= 3 && lightL != darkL) lightL else -1)
        removeSpecks(labels, w, h, max(4, total / 40000))
        }
        lap("assign+smooth+specks kc=$kc")

        // Layer colors = average of the actual pixels in that layer
        val cnt = IntArray(kc)
        val sr = LongArray(kc)
        val sg = LongArray(kc)
        val sb = LongArray(kc)
        for (i in 0 until total) {
            val l = labels[i].toInt()
            val c = rgb[i]
            cnt[l]++
            sr[l] += ((c shr 16) and 255).toLong()
            sg[l] += ((c shr 8) and 255).toLong()
            sb[l] += (c and 255).toLong()
        }
        val alive = (0 until kc).filter { cnt[it] > 0 }
        // Dark to light: light colors are drawn last (on top)
        val order = alive.sortedBy { l -> (0.299 * sr[l] + 0.587 * sg[l] + 0.114 * sb[l]) / cnt[l] }
        val remap = IntArray(kc) { -1 }
        val colors = IntArray(order.size)
        for ((ni, l) in order.withIndex()) {
            remap[l] = ni
            val c = cnt[l].toLong()
            val r = (sr[l] / c).toInt()
            val g = (sg[l] / c).toInt()
            val b = (sb[l] / c).toInt()
            colors[ni] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        for (i in 0 until total) labels[i] = remap[labels[i].toInt()].toByte()
        // v27: Fine-detail recovery. Blur + majority filter + speck removal erase small, high-contrast details such as eyes, lashes and lips.
        // If the final layer colour is farther than DETAIL_T from the pixel's real colour, the pixel is moved back to the nearest layer.
        // The threshold is raised so that at most 2.5% of pixels are recovered, which keeps noisy images from gaining strokes.
        if (DETAIL_T > 0f) {   // v42: when off (default) up to 2 s of empty computation is skipped
            val kcn = colors.size
            val colLab = FloatArray(kcn * 3)
            for (c in 0 until kcn) rgbToLab(colors[c], colLab, c * 3)
            val gainArr = FloatArray(total)
            val nearIdx = ByteArray(total)
            var err25 = 0
            for (i in 0 until total) {
                val cur = labels[i].toInt()
                var bd = Float.MAX_VALUE
                var bi = 0
                var dCur = 0f
                for (c in 0 until kcn) {
                    val dd = d2(labSharp, i * 3, colLab, c * 3)
                    if (dd < bd) { bd = dd; bi = c }
                    if (c == cur) dCur = dd
                }
                nearIdx[i] = bi.toByte()
                val sc = kotlin.math.sqrt(dCur)
                gainArr[i] = sc - kotlin.math.sqrt(bd)
                if (sc > 25f) err25++
            }
            var thr = DETAIL_T
            while (thr < 60f) {
                var cntR = 0
                for (i in 0 until total) if (gainArr[i] > thr && nearIdx[i].toInt() != labels[i].toInt()) cntR++
                if (cntR <= total * 0.025f) break
                thr += 4f
            }
            var resc = 0
            if (DETAIL_T > 0f) {
                for (i in 0 until total) {
                    if (gainArr[i] > thr && nearIdx[i].toInt() != labels[i].toInt()) { labels[i] = nearIdx[i]; resc++ }
                }
            }
            DrawLog.log("BUILD detail rescue T=${"%.0f".format(thr)} px=$resc (${"%.2f".format(100f * resc / total)}%) err>25=${"%.1f".format(100f * err25 / total)}%")
        }

        val pv = IntArray(total) { colors[labels[it].toInt()] }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pv, 0, w, 0, 0, w, h)
        lap("layer colors+preview")
        val resBuild = SparkleLayer.attach(OutlineLayer.attach(ColorLayers(w, h, labels, colors, out, rgb)))
        lap("outline attach total (outline=${resBuild.outline != null})")
        DrawLog.log("BUILD DONE colors=${colors.joinToString(",") { String.format("#%06X", it and 0xFFFFFF) }}")
        return resBuild
    }

    /**
     * Halftone (screentone) regions: pixels with many sharp brightness transitions in both the horizontal and
     * vertical direction in a 9x9 window. One-directional dense lines (hair strands) and a few crossing lines don't pass this threshold.
     * Null if there are none.
     */
    fun halftoneMask(g: FloatArray, w: Int, h: Int): BooleanArray? {
        val n = w * h
        if (w < 12 || h < 12) return null
        val ih = IntArray((w + 1) * (h + 1))
        val iv = IntArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var rh = 0
            var rv = 0
            for (x in 0 until w) {
                val i = y * w + x
                if (x + 1 < w && kotlin.math.abs(g[i] - g[i + 1]) > 40f) rh++
                if (y + 1 < h && kotlin.math.abs(g[i] - g[i + w]) > 40f) rv++
                ih[(y + 1) * (w + 1) + x + 1] = ih[y * (w + 1) + x + 1] + rh
                iv[(y + 1) * (w + 1) + x + 1] = iv[y * (w + 1) + x + 1] + rv
            }
        }
        val r = 4
        val out = BooleanArray(n)
        var any = false
        for (y in 0 until h) {
            val y0 = max(0, y - r)
            val y1 = min(h, y + r + 1)
            for (x in 0 until w) {
                val x0 = max(0, x - r)
                val x1 = min(w, x + r + 1)
                val sh = ih[y1 * (w + 1) + x1] - ih[y0 * (w + 1) + x1] - ih[y1 * (w + 1) + x0] + ih[y0 * (w + 1) + x0]
                val sv = iv[y1 * (w + 1) + x1] - iv[y0 * (w + 1) + x1] - iv[y1 * (w + 1) + x0] + iv[y0 * (w + 1) + x0]
                if (min(sh, sv) >= 24) {
                    out[y * w + x] = true
                    any = true
                }
            }
        }
        if (!any) return null
        // v28: Only LARGE regions (screen tone / glitch bands) count as halftone. Small (<~400 px) high-contrast
        // blobs are real detail (eyes, lashes, jewellery) and must not be erased by the 7x7 average. In offline tests on this image
        // 76 small components (largest 225 px) were erasing face/jewellery, while manga screen tone (46%) forms large components.
        val minComp = max(200, n / 240)
        val lblSeen = BooleanArray(n)
        val qq = IntArray(n)
        var kept = false
        for (s0 in 0 until n) {
            if (!out[s0] || lblSeen[s0]) continue
            var head = 0
            var tail = 0
            qq[tail++] = s0
            lblSeen[s0] = true
            while (head < tail) {
                val i = qq[head++]
                val x = i % w
                val y = i / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val j = yy * w + xx
                    if (out[j] && !lblSeen[j]) { lblSeen[j] = true; qq[tail++] = j }
                }
            }
            if (tail < minComp) {
                for (t in 0 until tail) out[qq[t]] = false
            } else kept = true
        }
        return if (kept) out else null
    }

    /** Replaces the color of the pixels in the mask with the (2r+1) box average (the average is taken from all neighbors). */
    private fun smoothMasked(rgb: IntArray, mask: BooleanArray, w: Int, h: Int, r: Int) {
        val ch = Array(3) { IntArray((w + 1) * (h + 1)) }
        for (y in 0 until h) {
            val rs = IntArray(3)
            for (x in 0 until w) {
                val c = rgb[y * w + x]
                rs[0] += (c shr 16) and 255
                rs[1] += (c shr 8) and 255
                rs[2] += c and 255
                for (k in 0..2) ch[k][(y + 1) * (w + 1) + x + 1] = ch[k][y * (w + 1) + x + 1] + rs[k]
            }
        }
        val res = rgb.copyOf()
        for (y in 0 until h) {
            val y0 = max(0, y - r)
            val y1 = min(h, y + r + 1)
            for (x in 0 until w) {
                if (!mask[y * w + x]) continue
                val x0 = max(0, x - r)
                val x1 = min(w, x + r + 1)
                val area = (y1 - y0) * (x1 - x0)
                val v = IntArray(3)
                for (k in 0..2) {
                    val t = ch[k]
                    v[k] = (t[y1 * (w + 1) + x1] - t[y0 * (w + 1) + x1] - t[y1 * (w + 1) + x0] + t[y0 * (w + 1) + x0]) / area
                }
                res[y * w + x] = (v[0] shl 16) or (v[1] shl 8) or v[2]
            }
        }
        System.arraycopy(res, 0, rgb, 0, rgb.size)
    }

    /** Applies a 3x3 box blur to the a and b channels in lab (L,a,b triples); L is left untouched. */
    private fun blurChroma(lab: FloatArray, w: Int, h: Int) {
        val tmp = FloatArray(w * h * 2)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sa = 0f
                var sb = 0f
                var n = 0
                for (dy in -1..1) {
                    val yy = y + dy
                    if (yy < 0 || yy >= h) continue
                    for (dx in -1..1) {
                        val xx = x + dx
                        if (xx < 0 || xx >= w) continue
                        val j = (yy * w + xx) * 3
                        sa += lab[j + 1]
                        sb += lab[j + 2]
                        n++
                    }
                }
                tmp[(y * w + x) * 2] = sa / n
                tmp[(y * w + x) * 2 + 1] = sb / n
            }
        }
        for (i in 0 until w * h) {
            lab[i * 3 + 1] = tmp[i * 2]
            lab[i * 3 + 2] = tmp[i * 2 + 1]
        }
    }

    /**
     * Produces a weight for each pixel from the sum of (L,a,b) standard deviations in a 5x5 window:
     * flat area -> 1, very noisy -> [FLAT_FLOOR].
     */
    private fun computeFlatness(lab: FloatArray, w: Int, h: Int, out: FloatArray) {
        val t = FLAT_T
        val fl = FLAT_FLOOR
        for (y in 0 until h) {
            for (x in 0 until w) {
                var n = 0
                var s0 = 0f; var q0 = 0f
                var s1 = 0f; var q1 = 0f
                var s2 = 0f; var q2 = 0f
                for (dy in -2..2) {
                    val yy = y + dy
                    if (yy < 0 || yy >= h) continue
                    for (dx in -2..2) {
                        val xx = x + dx
                        if (xx < 0 || xx >= w) continue
                        val j = (yy * w + xx) * 3
                        val l = lab[j]; val a = lab[j + 1]; val b = lab[j + 2]
                        s0 += l; q0 += l * l
                        s1 += a; q1 += a * a
                        s2 += b; q2 += b * b
                        n++
                    }
                }
                val v0 = max(0f, q0 / n - (s0 / n) * (s0 / n))
                val v1 = max(0f, q1 / n - (s1 / n) * (s1 / n))
                val v2 = max(0f, q2 / n - (s2 / n) * (s2 / n))
                val sd = kotlin.math.sqrt(v0) + kotlin.math.sqrt(v1) + kotlin.math.sqrt(v2)
                val r = sd / t
                out[y * w + x] = fl + (1f - fl) / (1f + r * r)
            }
        }
    }

    /** Rescales the (a,b) chroma so that c' = A*sqrt(c) (direction is preserved). */
    private fun compressChroma(lab: FloatArray, total: Int) {
        for (i in 0 until total) {
            val a = lab[i * 3 + 1]
            val b = lab[i * 3 + 2]
            val ch = kotlin.math.sqrt(a * a + b * b)
            // c' = A*(sqrt(c+c0)-sqrt(c0)): the slope is limited around c=0, so micro tone
            // differences in white (noise) aren't amplified; pale but real tones still separate.
            val f = if (ch < 1e-3f) 0f else CHROMA_A * (kotlin.math.sqrt(ch + CHROMA_C0) - kotlin.math.sqrt(CHROMA_C0)) / ch
            lab[i * 3 + 1] = a * f
            lab[i * 3 + 2] = b * f
        }
    }

    /** If memory is short: the old path (nearest centre + 3x3 majority + speck removal). */
    private fun nearestLabels(lab: FloatArray, cc: FloatArray, kc: Int, w: Int, h: Int): ByteArray {
        val total = w * h
        val labels = ByteArray(total)
        for (i in 0 until total) {
            var bc = 0
            var bd = Float.MAX_VALUE
            for (c in 0 until kc) {
                val dd = d2(lab, i * 3, cc, c * 3)
                if (dd < bd) { bd = dd; bc = c }
            }
            labels[i] = bc.toByte()
        }
        var darkL = 0
        for (c in 1 until kc) if (cc[c * 3] < cc[darkL * 3]) darkL = c
        var lightL = 0
        for (c in 1 until kc) if (cc[c * 3] > cc[lightL * 3]) lightL = c
        modeKeepDark(labels, w, h, kc, darkL, if (kc >= 3 && lightL != darkL) lightL else -1)
        removeSpecks(labels, w, h, max(4, total / 40000))
        return labels
    }

    /** 3x3 majority filter; pixels in the [dark] layer don't change and don't vote. */
    private fun modeKeepDark(lab: ByteArray, w: Int, h: Int, kc: Int, dark: Int, light: Int = -1) {
        val src = lab.copyOf()
        val cnt = IntArray(max(kc, 1))
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val cur = src[i].toInt()
                if (cur == dark) continue
                Arrays.fill(cnt, 0)
                for (dy in -1..1) {
                    val yy = y + dy
                    if (yy < 0 || yy >= h) continue
                    for (dx in -1..1) {
                        val xx = x + dx
                        if (xx < 0 || xx >= w) continue
                        val l = src[yy * w + xx].toInt()
                        if (l != dark) cnt[l]++
                    }
                }
                // Highlight / light spots (lightest layer, with at least one light neighbor): the majority vote must not erase them
                if (cur == light && cnt[cur] >= 2) continue
                var best = cur
                var bc = cnt[cur]
                for (c in 0 until kc) {
                    if (cnt[c] > bc) {
                        bc = cnt[c]
                        best = c
                    }
                }
                lab[i] = best.toByte()
            }
        }
    }

    /** 0xRRGGBB -> Lab (out[o..o+2]) */
    fun rgbToLab(c: Int, out: FloatArray, o: Int) {
        val lr = LIN[(c shr 16) and 255]
        val lg = LIN[(c shr 8) and 255]
        val lb = LIN[c and 255]
        val x = (0.4124f * lr + 0.3576f * lg + 0.1805f * lb) / 0.95047f
        val y = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
        val z = (0.0193f * lr + 0.1192f * lg + 0.9505f * lb) / 1.08883f
        val fx = labF(x)
        val fy = labF(y)
        val fz = labF(z)
        out[o] = 116f * fy - 16f
        out[o + 1] = 500f * (fx - fy)
        out[o + 2] = 200f * (fy - fz)
    }

    /** Squared Lab distance between two colors (0xRRGGBB). */
    fun colorDist2(a: Int, b: Int): Float {
        val la = FloatArray(3)
        val lb = FloatArray(3)
        rgbToLab(a, la, 0)
        rgbToLab(b, lb, 0)
        return d2(la, 0, lb, 0)
    }

    /**
     * Re-picks colors against Instagram's actual palette.
     * Finds up to [maxN] palette colors (greedy selection) that fit the image with the least error,
     * and assigns each pixel to the nearest of the chosen ones. The resulting layer colors are exactly palette colors.
     */
    fun snapToPalette(cl: ColorLayers, palette: IntArray, maxN: Int): ColorLayers {
        val w = cl.w
        val h = cl.h
        val total = w * h
        val pn = palette.size
        val plab = FloatArray(pn * 3)
        for (i in 0 until pn) rgbToLab(palette[i], plab, i * 3)

        // Sample pixels (Lab)
        val stride = max(1, total / 12000)
        val m = (total + stride - 1) / stride
        val sam = FloatArray(m * 3)
        var q = 0
        var pi = 0
        while (pi < total && q < m) {
            rgbToLab(cl.rgb[pi], sam, q * 3)
            q++
            pi += stride
        }
        // Distance from each sample to each palette color (sqrt: so a single extreme color doesn't dominate)
        val dist = FloatArray(m * pn)
        for (j in 0 until m) {
            for (p in 0 until pn) {
                dist[j * pn + p] = kotlin.math.sqrt(d2(sam, j * 3, plab, p * 3))
            }
        }

        // Greedy forward selection
        val chosen = ArrayList<Int>()
        val best = FloatArray(m) { Float.MAX_VALUE }
        val limit = maxN.coerceIn(1, 12).coerceAtMost(pn)
        var curErr = Double.MAX_VALUE
        while (chosen.size < limit) {
            var bp = -1
            var bErr = Double.MAX_VALUE
            for (p in 0 until pn) {
                if (chosen.contains(p)) continue
                var e = 0.0
                for (j in 0 until m) e += min(best[j], dist[j * pn + p]).toDouble()
                if (e < bErr) {
                    bErr = e
                    bp = p
                }
            }
            if (bp < 0) break
            // Stop if the new color doesn't reduce the error meaningfully (but keep at least 2 colors)
            if (chosen.size >= 2 && curErr - bErr < curErr * 0.01) break
            chosen.add(bp)
            curErr = bErr
            for (j in 0 until m) best[j] = min(best[j], dist[j * pn + bp])
        }
        val kc = chosen.size

        // Assign every pixel to the nearest of the chosen palette colors
        val cc = FloatArray(kc * 3)
        for (c in 0 until kc) {
            cc[c * 3] = plab[chosen[c] * 3]
            cc[c * 3 + 1] = plab[chosen[c] * 3 + 1]
            cc[c * 3 + 2] = plab[chosen[c] * 3 + 2]
        }
        val labels = ByteArray(total)
        val one = FloatArray(3)
        for (i in 0 until total) {
            rgbToLab(cl.rgb[i], one, 0)
            var bc = 0
            var bd = Float.MAX_VALUE
            for (c in 0 until kc) {
                val dd = d2(one, 0, cc, c * 3)
                if (dd < bd) {
                    bd = dd
                    bc = c
                }
            }
            labels[i] = bc.toByte()
        }
        removeSpecks(labels, w, h, max(4, total / 40000))

        val cnt = IntArray(kc)
        for (i in 0 until total) cnt[labels[i].toInt()]++
        val alive = (0 until kc).filter { cnt[it] > 0 }
        fun lum(c: Int) = 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)
        val order = alive.sortedBy { lum(palette[chosen[it]]) }   // dark to light
        val remap = IntArray(kc) { -1 }
        val colors = IntArray(order.size)
        for ((ni, l) in order.withIndex()) {
            remap[l] = ni
            colors[ni] = (0xFF shl 24) or (palette[chosen[l]] and 0xFFFFFF)
        }
        for (i in 0 until total) labels[i] = remap[labels[i].toInt()].toByte()

        val pv = IntArray(total) { colors[labels[it].toInt()] }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pv, 0, w, 0, 0, w, h)
        return SparkleLayer.attach(OutlineLayer.attach(ColorLayers(w, h, labels, colors, out, cl.rgb)))
    }

    internal fun kmeansRun(s: FloatArray, m: Int, k: Int, rnd: Random): Pair<FloatArray, Double> {
        val cent = FloatArray(k * 3)
        val dist = DoubleArray(m) { Double.MAX_VALUE }
        // k-means++ initialization
        for (c in 0 until k) {
            var pick: Int
            if (c == 0) {
                pick = rnd.nextInt(m)
            } else {
                var sum = 0.0
                for (j in 0 until m) sum += dist[j]
                var t = rnd.nextDouble() * sum
                pick = m - 1
                for (j in 0 until m) {
                    t -= dist[j]
                    if (t <= 0.0) {
                        pick = j
                        break
                    }
                }
            }
            cent[c * 3] = s[pick * 3]
            cent[c * 3 + 1] = s[pick * 3 + 1]
            cent[c * 3 + 2] = s[pick * 3 + 2]
            for (j in 0 until m) {
                val dd = d2(s, j * 3, cent, c * 3).toDouble()
                if (dd < dist[j]) dist[j] = dd
            }
        }

        return lloyd(s, m, k, cent, 12)
    }

    /** Runs [iters] rounds of k-means (Lloyd) from the given initial centers. Centers are updated in place. */
    internal fun lloyd(s: FloatArray, m: Int, k: Int, cent: FloatArray, iters: Int): Pair<FloatArray, Double> {
        val sums = DoubleArray(k * 3)
        val cnt = IntArray(k)
        var inertia = 0.0
        for (iter in 0 until iters) {
            Arrays.fill(sums, 0.0)
            Arrays.fill(cnt, 0)
            inertia = 0.0
            var worst = -1.0
            var worstIdx = 0
            for (j in 0 until m) {
                var bc = 0
                var bd = Float.MAX_VALUE
                for (c in 0 until k) {
                    val dd = d2(s, j * 3, cent, c * 3)
                    if (dd < bd) {
                        bd = dd
                        bc = c
                    }
                }
                sums[bc * 3] += s[j * 3].toDouble()
                sums[bc * 3 + 1] += s[j * 3 + 1].toDouble()
                sums[bc * 3 + 2] += s[j * 3 + 2].toDouble()
                cnt[bc]++
                inertia += bd.toDouble()
                if (bd > worst) {
                    worst = bd.toDouble()
                    worstIdx = j
                }
            }
            for (c in 0 until k) {
                if (cnt[c] > 0) {
                    cent[c * 3] = (sums[c * 3] / cnt[c]).toFloat()
                    cent[c * 3 + 1] = (sums[c * 3 + 1] / cnt[c]).toFloat()
                    cent[c * 3 + 2] = (sums[c * 3 + 2] / cnt[c]).toFloat()
                } else {
                    cent[c * 3] = s[worstIdx * 3]
                    cent[c * 3 + 1] = s[worstIdx * 3 + 1]
                    cent[c * 3 + 2] = s[worstIdx * 3 + 2]
                }
            }
        }
        return Pair(cent, inertia)
    }
    /**
     * In the 3D histogram of the sample colors (8-unit cells), returns the most crowded peaks, at least 14 units apart,
     * [k] of them, as centers. If there aren't enough, fills in with the farthest points.
     */
    internal fun peakInit(s: FloatArray, m: Int, k: Int): FloatArray {
        val cell = 8f
        val cells = HashMap<Long, DoubleArray>()
        for (j in 0 until m) {
            val kl = Math.floor((s[j * 3] / cell).toDouble()).toLong() + 64
            val ka = Math.floor((s[j * 3 + 1] / cell).toDouble()).toLong() + 512
            val kb = Math.floor((s[j * 3 + 2] / cell).toDouble()).toLong() + 512
            val key = (kl shl 40) or (ka shl 20) or kb
            val e = cells.getOrPut(key) { DoubleArray(4) }
            e[0] += 1.0
            e[1] += s[j * 3].toDouble()
            e[2] += s[j * 3 + 1].toDouble()
            e[3] += s[j * 3 + 2].toDouble()
        }
        val order = cells.values.sortedByDescending { it[0] }
        val cent = FloatArray(k * 3)
        var got = 0
        val sep2 = 14f * 14f
        for (e in order) {
            if (got >= k) break
            val x = (e[1] / e[0]).toFloat()
            val y = (e[2] / e[0]).toFloat()
            val z = (e[3] / e[0]).toFloat()
            var ok = true
            for (c in 0 until got) {
                val dx = x - cent[c * 3]
                val dy = y - cent[c * 3 + 1]
                val dz = z - cent[c * 3 + 2]
                if (dx * dx + dy * dy + dz * dz < sep2) {
                    ok = false
                    break
                }
            }
            if (ok) {
                cent[got * 3] = x
                cent[got * 3 + 1] = y
                cent[got * 3 + 2] = z
                got++
            }
        }
        // If there aren't enough peaks: complete with the sample farthest from the existing centers
        while (got < k) {
            var bj = 0
            var bd = -1f
            for (j in 0 until m) {
                var dmin = Float.MAX_VALUE
                for (c in 0 until got) {
                    val dd = d2(s, j * 3, cent, c * 3)
                    if (dd < dmin) dmin = dd
                }
                if (got == 0) dmin = 0f
                if (dmin > bd) {
                    bd = dmin
                    bj = j
                }
            }
            cent[got * 3] = s[bj * 3]
            cent[got * 3 + 1] = s[bj * 3 + 1]
            cent[got * 3 + 2] = s[bj * 3 + 2]
            got++
        }
        return cent
    }


    /** Merges very small (speck) regions into the layer they neighbor most. */
    private fun removeSpecks(lab: ByteArray, w: Int, h: Int, minArea: Int) {
        val total = w * h
        val seen = BooleanArray(total)
        val queue = IntArray(total)
        val cnt = IntArray(16)
        for (start in 0 until total) {
            if (seen[start]) continue
            val l = lab[start]
            Arrays.fill(cnt, 0)
            var head = 0
            var tail = 0
            queue[tail++] = start
            seen[start] = true
            while (head < tail) {
                val i = queue[head++]
                val x = i % w
                val y = i / w
                for (kk in 0 until 4) {
                    val xx = x + NX[kk]
                    val yy = y + NY[kk]
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val j = yy * w + xx
                    if (lab[j] == l) {
                        if (!seen[j]) {
                            seen[j] = true
                            queue[tail++] = j
                        }
                    } else {
                        cnt[lab[j].toInt()]++
                    }
                }
            }
            if (tail < minArea) {
                var best = -1
                var bc = 0
                for (c in 0 until 16) {
                    if (cnt[c] > bc) {
                        bc = cnt[c]
                        best = c
                    }
                }
                if (best >= 0) {
                    for (t in 0 until tail) lab[queue[t]] = best.toByte()
                }
            }
        }
    }
}

/**
 * Highlight layer. A "white top-hat" (image minus its opening) finds spots at least 40 units lighter than their surroundings, narrow (under ≈7 pixels),
 * colorless (whitish); they are drawn last, in the lightest color. Details a few pixels across, like
 * eye highlights, used to be erased in normal fill because of the edge margin. Spots that differ little from their
 * surroundings, like white freckles on a yellow background, stay below the threshold, so the stroke count doesn't grow.
 */
object SparkleLayer {
    private const val RAD = 3
    private const val HAT_MIN = 40f
    private const val Y_MIN = 175f
    private const val CHROMA_MAX = 70
    private const val MAX_COMP = 160
    private const val MAX_COUNT = 200

    fun attach(cl: ColorLayers): ColorLayers {
        if (cl.sparkle != null || cl.fillCount < 3) return cl
        val w = cl.w
        val h = cl.h
        val n = w * h
        val y = FloatArray(n)
        for (i in 0 until n) {
            val c = cl.rgb[i]
            y[i] = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
        }
        val opened = OutlineLayer.rank(OutlineLayer.rank(y, w, h, RAD, false), w, h, RAD, true)
        val hat = FloatArray(n)
        val cand = BooleanArray(n)
        for (i in 0 until n) {
            val c = cl.rgb[i]
            val r8 = (c shr 16) and 255
            val g8 = (c shr 8) and 255
            val b8 = c and 255
            val chroma = max(r8, max(g8, b8)) - min(r8, min(g8, b8))
            hat[i] = y[i] - opened[i]
            if (hat[i] >= HAT_MIN && y[i] >= Y_MIN && chroma <= CHROMA_MAX) cand[i] = true
        }
        val seen = BooleanArray(n)
        val q = IntArray(n)
        val accepted = ArrayList<Pair<Float, IntArray>>()
        val inComp = BooleanArray(n)
        val ringStamp = IntArray(n)
        for (s0 in 0 until n) {
            if (seen[s0] || !cand[s0]) continue
            var head = 0
            var tail = 0
            q[tail++] = s0
            seen[s0] = true
            var maxHat = 0f
            while (head < tail) {
                val i = q[head++]
                if (hat[i] > maxHat) maxHat = hat[i]
                val x = i % w
                val yy = i / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val y2 = yy + dy
                    if (xx < 0 || y2 < 0 || xx >= w || y2 >= h) continue
                    val j = y2 * w + xx
                    if (cand[j] && !seen[j]) {
                        seen[j] = true
                        q[tail++] = j
                    }
                }
            }
            if (tail > MAX_COMP) continue
            if (tail < 2 && maxHat < 90f) continue
            // A real highlight is darker than its surroundings in every direction; it is not a light skin/sclera strip between two lines.
            // The component is labeled, and we check how much of a 2-pixel ring is clearly dark.
            var meanY = 0f
            for (t in 0 until tail) {
                inComp[q[t]] = true
                meanY += y[q[t]]
            }
            meanY /= tail.toFloat()
            var ringN = 0
            var ringDark = 0
            val stamp = s0 + 1
            for (t in 0 until tail) {
                val i = q[t]
                val x = i % w
                val yy = i / w
                for (dy in -2..2) for (dx in -2..2) {
                    val xx = x + dx
                    val y2 = yy + dy
                    if (xx < 0 || y2 < 0 || xx >= w || y2 >= h) continue
                    val j = y2 * w + xx
                    if (inComp[j] || ringStamp[j] == stamp) continue
                    ringStamp[j] = stamp
                    ringN++
                    if (y[j] < meanY - 45f) ringDark++
                }
            }
            for (t in 0 until tail) inComp[q[t]] = false
            if (ringN == 0 || ringDark < ringN * 0.85f) continue
            accepted.add(Pair(maxHat * tail.toFloat(), q.copyOfRange(0, tail)))
        }
        if (accepted.isEmpty()) return cl
        accepted.sortByDescending { it.first }
        val mask = BooleanArray(n)
        var sr = 0L
        var sg = 0L
        var sb = 0L
        var cnt = 0
        val keep = min(accepted.size, MAX_COUNT)
        for (a in 0 until keep) {
            for (i in accepted[a].second) {
                mask[i] = true
                val c = cl.rgb[i]
                sr += ((c shr 16) and 255).toLong()
                sg += ((c shr 8) and 255).toLong()
                sb += (c and 255).toLong()
                cnt++
            }
        }
        val col = (0xFF shl 24) or ((sr / cnt).toInt() shl 16) or ((sg / cnt).toInt() shl 8) or (sb / cnt).toInt()
        val cols = IntArray(cl.colors.size + 1)
        for (i in cl.colors.indices) cols[i] = cl.colors[i]
        cols[cl.colors.size] = col
        DrawLog.log("BUILD sparkle comps=$keep px=$cnt color=#%06X".format(col and 0xFFFFFF))
        return ColorLayers(w, h, cl.labels, cols, cl.preview, cl.rgb, cl.outline, mask)
    }

    /** For each component, the short horizontal lines inside it (map pixels). [rad]: brush radius (map pixels). */
    fun strokes(mask: BooleanArray, w: Int, h: Int, rowStep: Float, rad: Float): List<List<PointF>> {
        val n = w * h
        val seen = BooleanArray(n)
        val q = IntArray(n)
        val out = ArrayList<List<PointF>>()
        val step = max(1f, rowStep)
        for (s0 in 0 until n) {
            if (seen[s0] || !mask[s0]) continue
            var head = 0
            var tail = 0
            q[tail++] = s0
            seen[s0] = true
            var minY = Int.MAX_VALUE
            var maxY = -1
            while (head < tail) {
                val i = q[head++]
                val x = i % w
                val yy = i / w
                if (yy < minY) minY = yy
                if (yy > maxY) maxY = yy
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val y2 = yy + dy
                    if (xx < 0 || y2 < 0 || xx >= w || y2 >= h) continue
                    val j = y2 * w + xx
                    if (mask[j] && !seen[j]) {
                        seen[j] = true
                        q[tail++] = j
                    }
                }
            }
            val rows = ArrayList<Int>()
            if (maxY - minY < 2) {
                rows.add((minY + maxY) / 2)
            } else {
                var f = minY.toFloat()
                while (f <= maxY) {
                    rows.add(f.toInt())
                    f += step
                }
                if (rows[rows.size - 1] != maxY && maxY - rows[rows.size - 1] >= 1) rows.add(maxY)
            }
            for (r in rows) {
                var xmin = Int.MAX_VALUE
                var xmax = -1
                for (t in 0 until tail) {
                    val i = q[t]
                    if (i / w == r) {
                        val x = i % w
                        if (x < xmin) xmin = x
                        if (x > xmax) xmax = x
                    }
                }
                if (xmax < 0) continue
                var xa = xmin + rad
                var xb = xmax + 1f - rad
                if (xb - xa < 0.06f) {
                    val c = (xmin + xmax + 1f) / 2f
                    xa = c - 0.03f
                    xb = c + 0.03f
                }
                out.add(listOf(PointF(xa, r + 0.5f), PointF(xb, r + 0.5f)))
            }
        }
        return out
    }
}

/**
 * Line (outline) layer. Thin lines (hair strands, contours) vanish in downscaling and color separation, and the brush of
 * the lighter layers also covers the dark lines. So the lines are found separately (black top-hat
 * filter: thin structures darker than their neighbors), their center lines are extracted and drawn LAST, as continuous lines.
 */
object OutlineLayer {
    private const val BH_MIN = 14f        // at least this much darker than the neighbor average (black top-hat threshold)
    private const val GRAY_MAX = 200f     // pixels lighter than this aren't counted as lines
    private const val CHROMA_MAX = 28f    // colored pixels (question marks etc.) aren't counted as lines
    private const val MIN_COMP = 10       // center-line pieces shorter than this are treated as noise and dropped
    private const val BH_WEAK = 8f        // hysteresis: weak line threshold (accepted if connected to a strong line)
    private const val GRAY_WEAK = 220f
    private const val CHROMA_BH = 22f     // count a coloured pixel as a line: at least this much darker than its neighbours (v33: 60 -> 22; on saturated backgrounds (magenta) thin dark lines blended into the mid-tone and were never caught: 0 lines on the woman drawing, 22 gives face+hair+shoulder)
    private const val CHROMA_GRAY = 110f  // ... and darker than this
    private const val BRIDGE_R = 8        // bridge to another piece within this many pixels of the line ends

    /** Adds the line layer to ColorLayers if one is found (color = darkest layer color), otherwise returns it as is. */
    fun attach(cl: ColorLayers): ColorLayers {
        if (cl.outline != null || cl.colors.isEmpty()) return cl
        // v34: If the image is mostly dark (light thin lines on a dark background), the line layer works in REVERSE:
        // light thin structures are found against the background (top-hat with a 5x5 opening) and drawn in the lines' own mean colour.
        // The earlier version only looked for dark lines; light hair strands / lashes blended into mid-tones in the main layers and vanished.
        var dark80 = 0
        for (c in cl.rgb) {
            val gg = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
            if (gg < 55f) dark80++   // v36: 80 -> 55 (magenta background #DA0164 has brightness 77: a car/woman image was wrongly treated as dark and its lines vanished)
        }
        val light = dark80 > cl.rgb.size * 0.6f
        val sk = if (light) lightSkeleton(cl.rgb, cl.w, cl.h) else skeleton(cl.rgb, cl.labels, cl.w, cl.h)
        var any = false
        for (b in sk) if (b) { any = true; break }
        if (!any) return cl
        val cols = IntArray(cl.colors.size + 1)
        for (i in cl.colors.indices) cols[i] = cl.colors[i]
        cols[cl.colors.size] = if (light) {
            // v36: colour = mean of the brighter half of the line pixels (the mean of all came out dull/brown: #795E5D)
            val lums = ArrayList<Float>()
            for (i in sk.indices) if (sk[i]) {
                val c = cl.rgb[i]
                lums.add(0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255))
            }
            lums.sort()
            val med = if (lums.isEmpty()) 0f else lums[lums.size / 2]
            var sr = 0L; var sg = 0L; var sb = 0L; var cnt = 0L
            for (i in sk.indices) if (sk[i]) {
                val c = cl.rgb[i]
                if (0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255) < med) continue
                sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; cnt++
            }
            if (cnt == 0L) cnt = 1L
            (0xFF shl 24) or ((sr / cnt).toInt() shl 16) or ((sg / cnt).toInt() shl 8) or (sb / cnt).toInt()
        } else cl.colors[0]
        DrawLog.log("  OUTLINE mode=${if (light) "LIGHT(koyu zemin)" else "DARK"} skel=${sk.count { it }} color=#%06X".format(cols[cl.colors.size] and 0xFFFFFF))
        return ColorLayers(cl.w, cl.h, cl.labels, cols, cl.preview, cl.rgb, sk)
    }

    /** Square max/min filter with window radius rad (out-of-bounds pixels are ignored). */
    internal fun rank(a: FloatArray, w: Int, h: Int, rad: Int, isMax: Boolean): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var v = a[y * w + x]
            for (d in -rad..rad) {
                val xx = x + d
                if (xx < 0 || xx >= w) continue
                val u = a[y * w + xx]
                if (if (isMax) u > v else u < v) v = u
            }
            tmp[y * w + x] = v
        }
        for (y in 0 until h) for (x in 0 until w) {
            var v = tmp[y * w + x]
            for (d in -rad..rad) {
                val yy = y + d
                if (yy < 0 || yy >= h) continue
                val u = tmp[yy * w + x]
                if (if (isMax) u > v else u < v) v = u
            }
            out[y * w + x] = v
        }
        return out
    }

    /** Light thin lines on a dark background: top-hat (grey - opening) threshold + hysteresis + thinning + short-piece removal. */
    private fun lightSkeleton(rgb: IntArray, w: Int, h: Int): BooleanArray {
        val n = w * h
        val g = FloatArray(n)
        for (i in 0 until n) {
            val c = rgb[i]
            g[i] = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
        }
        val opened = rank(rank(g, w, h, 2, false), w, h, 2, true)
        // Thresholds 20/12 -> 10/6: faint (burgundy/pink, brightness ~25-35 above the background) eye lines vanished at 20;
        // at 10/6 pupil, lashes and eyelid come out (offline test, dark girl crop). Works on dark images only.
        val strong = BooleanArray(n) { g[it] - opened[it] > 10f }
        val weak = BooleanArray(n) { g[it] - opened[it] > 6f }
        val mask = BooleanArray(n)
        val qh = IntArray(n)
        var head = 0
        var tail = 0
        for (i in 0 until n) if (strong[i]) { mask[i] = true; qh[tail++] = i }
        while (head < tail) {
            val i = qh[head++]
            val x = i % w
            val y = i / w
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val xx = x + dx
                val yy = y + dy
                if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                val j = yy * w + xx
                if (weak[j] && !mask[j]) { mask[j] = true; qh[tail++] = j }
            }
        }
        val sk = thin(mask, w, h)
        val seen = BooleanArray(n)
        val q = IntArray(n)
        for (s0 in 0 until n) {
            if (!sk[s0] || seen[s0]) continue
            var hd = 0
            var tl = 0
            q[tl++] = s0
            seen[s0] = true
            while (hd < tl) {
                val i = q[hd++]
                val x = i % w
                val y = i / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val j = yy * w + xx
                    if (sk[j] && !seen[j]) { seen[j] = true; q[tl++] = j }
                }
            }
            if (tl < MIN_COMP) for (t in 0 until tl) sk[q[t]] = false
        }
        return sk
    }

    private fun skeleton(rgb: IntArray, labels: ByteArray, w: Int, h: Int): BooleanArray {
        val n = w * h
        var tl = System.nanoTime()
        fun lap(name: String) {
            val t = System.nanoTime()
            DrawLog.log("  SKEL $name ${(t - tl) / 1_000_000L}ms")
            tl = t
        }
        val g = FloatArray(n)
        for (i in 0 until n) {
            val c = rgb[i]
            g[i] = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
        }
        // Black top-hat: closing(5x5) - gray. Large on thin dark structures, ~0 on wide dark areas and flat regions.
        val closed = rank(rank(g, w, h, 2, true), w, h, 2, false)
        // Thin parts of the darkest layer: those lost by opening(3x3)
        val dark = FloatArray(n) { if (labels[it].toInt() == 0) 1f else 0f }
        val opened = rank(rank(dark, w, h, 1, false), w, h, 1, true)
        lap("gray+close+open")
        // The colored pixel itself is left out (question marks etc.), but its neighbors are not: black
        // outlines next to a colored background used to be erased entirely (the main cause of broken / missing lines).
        val strong = BooleanArray(n)
        val weak = BooleanArray(n)
        val lab = FloatArray(3)
        for (i in 0 until n) {
            ColorQuant.rgbToLab(rgb[i], lab, 0)
            val bh = closed[i] - g[i]
            if (kotlin.math.hypot(lab[1], lab[2]) > CHROMA_MAX) {
                // Thin structures that are colored but very dark and sharply separated from their surroundings (the diamond contour in a pupil,
                // colored lash/contour lines) also count as lines; wide colored areas (small bh) are still left out.
                if (bh > CHROMA_BH && g[i] < CHROMA_GRAY) {
                    strong[i] = true
                    weak[i] = true
                }
                continue
            }
            val dk = dark[i] > 0f && opened[i] < 0.5f
            strong[i] = (bh > BH_MIN && g[i] < GRAY_MAX) || dk
            weak[i] = (bh > BH_WEAK && g[i] < GRAY_WEAK) || dk
        }
        // Hysteresis: a weak (faint) line pixel is accepted if it is connected to a strong line (gaps close)
        val mask = BooleanArray(n)
        run {
            val qh = IntArray(n)
            var head = 0
            var tail = 0
            for (i in 0 until n) if (strong[i]) { mask[i] = true; qh[tail++] = i }
            while (head < tail) {
                val i = qh[head++]
                val x = i % w
                val y = i / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val j = yy * w + xx
                    if (weak[j] && !mask[j]) { mask[j] = true; qh[tail++] = j }
                }
            }
        }
        lap("chroma+hysteresis mask=${mask.count { it }}")
        val sk = thin(mask, w, h)
        lap("thin skel=${sk.count { it }}")

        // Drop small (noise) pieces
        val seen = BooleanArray(n)
        val q = IntArray(n)
        for (s0 in 0 until n) {
            if (!sk[s0] || seen[s0]) continue
            var head = 0
            var tail = 0
            q[tail++] = s0
            seen[s0] = true
            while (head < tail) {
                val i = q[head++]
                val x = i % w
                val y = i / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val j = yy * w + xx
                    if (sk[j] && !seen[j]) {
                        seen[j] = true
                        q[tail++] = j
                    }
                }
            }
            if (tail < MIN_COMP) for (t in 0 until tail) sk[q[t]] = false
        }
        lap("noise filter skel=${sk.count { it }}")
        bridgeGaps(sk, g, w, h)
        lap("bridge skel=${sk.count { it }}")
        return sk
    }

    /**
     * From line ends, draws a short bridge to a nearby OTHER piece (within BRIDGE_R pixels), if the gap is
     * as dark as a line. This joins lines that look broken.
     */
    private fun bridgeGaps(sk: BooleanArray, g: FloatArray, w: Int, h: Int) {
        val n = w * h
        val comp = IntArray(n) { -1 }
        val q = IntArray(n)
        var cid = 0
        for (s0 in 0 until n) {
            if (!sk[s0] || comp[s0] >= 0) continue
            var head = 0
            var tail = 0
            q[tail++] = s0
            comp[s0] = cid
            while (head < tail) {
                val i = q[head++]
                val x = i % w
                val y = i / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val j = yy * w + xx
                    if (sk[j] && comp[j] < 0) { comp[j] = cid; q[tail++] = j }
                }
            }
            cid++
        }
        val links = ArrayList<IntArray>()
        for (e in 0 until n) {
            if (!sk[e]) continue
            val ex = e % w
            val ey = e / w
            var nb = 0
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val xx = ex + dx
                val yy = ey + dy
                if (xx in 0 until w && yy in 0 until h && sk[yy * w + xx]) nb++
            }
            if (nb != 1) continue
            var best = -1
            var bd = Int.MAX_VALUE
            for (yy in max(0, ey - BRIDGE_R)..min(h - 1, ey + BRIDGE_R)) {
                for (xx in max(0, ex - BRIDGE_R)..min(w - 1, ex + BRIDGE_R)) {
                    val j = yy * w + xx
                    if (!sk[j] || comp[j] == comp[e]) continue
                    val d = (xx - ex) * (xx - ex) + (yy - ey) * (yy - ey)
                    if (d > BRIDGE_R * BRIDGE_R || d >= bd) continue
                    // is the gap dark enough?
                    val steps = max(abs(xx - ex), abs(yy - ey))
                    var sum = 0f
                    for (t in 0..steps) {
                        val px = ex + (xx - ex) * t / max(1, steps)
                        val py = ey + (yy - ey) * t / max(1, steps)
                        sum += g[py * w + px]
                    }
                    if (sum / (steps + 1) < max(g[e], g[j]) + 45f) { bd = d; best = j }
                }
            }
            if (best >= 0) links.add(intArrayOf(e, best))
        }
        DrawLog.log("  SKEL bridge links=${links.size} comps=$cid")
        for (l in links) {
            val x0 = l[0] % w
            val y0 = l[0] / w
            val x1 = l[1] % w
            val y1 = l[1] / w
            val steps = max(abs(x1 - x0), abs(y1 - y0))
            for (t in 0..steps) {
                val px = x0 + (x1 - x0) * t / max(1, steps)
                val py = y0 + (y1 - y0) * t / max(1, steps)
                sk[py * w + px] = true
            }
        }
    }

    /** Zhang-Suen thinning: 1-pixel-wide center line. */
    internal fun thin(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val m = src.copyOf()
        if (w < 3 || h < 3) return m
        val del = IntArray(w * h)
        var changed = true
        while (changed) {
            changed = false
            for (step in 0..1) {
                var dn = 0
                for (y in 1 until h - 1) {
                    val row = y * w
                    for (x in 1 until w - 1) {
                        val i = row + x
                        if (!m[i]) continue
                        val p2 = m[i - w]
                        val p3 = m[i - w + 1]
                        val p4 = m[i + 1]
                        val p5 = m[i + w + 1]
                        val p6 = m[i + w]
                        val p7 = m[i + w - 1]
                        val p8 = m[i - 1]
                        val p9 = m[i - w - 1]
                        var b = 0
                        if (p2) b++
                        if (p3) b++
                        if (p4) b++
                        if (p5) b++
                        if (p6) b++
                        if (p7) b++
                        if (p8) b++
                        if (p9) b++
                        if (b < 2 || b > 6) continue
                        var a = 0
                        if (!p2 && p3) a++
                        if (!p3 && p4) a++
                        if (!p4 && p5) a++
                        if (!p5 && p6) a++
                        if (!p6 && p7) a++
                        if (!p7 && p8) a++
                        if (!p8 && p9) a++
                        if (!p9 && p2) a++
                        if (a != 1) continue
                        if (step == 0) {
                            if (p2 && p4 && p6) continue
                            if (p4 && p6 && p8) continue
                        } else {
                            if (p2 && p4 && p8) continue
                            if (p2 && p6 && p8) continue
                        }
                        del[dn++] = i
                    }
                }
                for (q in 0 until dn) m[del[q]] = false
                if (dn > 0) changed = true
            }
        }
        return m
    }

    /** Converts center-line pixels into multi-point lines (map pixel coordinates), in nearest-neighbor order. */
    fun strokes(sk: BooleanArray, w: Int, h: Int): List<List<PointF>> {
        val dx = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
        val dy = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)
        fun degree(i: Int): Int {
            val x = i % w
            val y = i / w
            var c = 0
            for (k in 0 until 8) {
                val xx = x + dx[k]
                val yy = y + dy[k]
                if (xx in 0 until w && yy in 0 until h && sk[yy * w + xx]) c++
            }
            return c
        }
        val visited = BooleanArray(w * h)
        val raw = ArrayList<List<PointF>>()
        for (pass in 0..1) {
            for (i in 0 until w * h) {
                if (!sk[i] || visited[i]) continue
                val deg = degree(i)
                if (pass == 0 && deg != 1) continue
                var cx = i % w
                var cy = i / w
                visited[i] = true
                val pts = ArrayList<PointF>()
                pts.add(PointF(cx + 0.5f, cy + 0.5f))
                while (true) {
                    var nx = -1
                    var ny = -1
                    for (k in 0 until 8) {
                        val x = cx + dx[k]
                        val y = cy + dy[k]
                        if (x in 0 until w && y in 0 until h && sk[y * w + x] && !visited[y * w + x]) {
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
                if (pts.size == 1) {
                    if (deg > 0) continue          // a lone pixel left next to a line (fork remnant)
                    pts.add(PointF(pts[0].x, pts[0].y))
                    raw.add(pts)
                } else {
                    raw.add(PathSimplify.rdp(pts, 0.6f))
                }
            }
        }
        // Nearest-neighbor order (so the pen travels little while lifted); if there are too many, generation order is kept
        if (raw.size < 3 || raw.size > 3000) return raw
        val rem = raw.toMutableList()
        val out = ArrayList<List<PointF>>(raw.size)
        var px = 0f
        var py = 0f
        while (rem.isNotEmpty()) {
            var best = 0
            var bd = Float.MAX_VALUE
            var rev = false
            for (i in rem.indices) {
                val f = rem[i].first()
                val l = rem[i].last()
                val d1 = (f.x - px) * (f.x - px) + (f.y - py) * (f.y - py)
                val d2 = (l.x - px) * (l.x - px) + (l.y - py) * (l.y - py)
                if (d1 < bd) { bd = d1; best = i; rev = false }
                if (d2 < bd) { bd = d2; best = i; rev = true }
            }
            val s = rem[best]
            rem[best] = rem[rem.size - 1]
            rem.removeAt(rem.size - 1)
            val o = if (rev) s.reversed() else s
            out.add(o)
            px = o.last().x
            py = o.last().y
        }
        return out
    }
}

/**
 * Produces single-direction (horizontal) THICK fill lines per layer. Line spacing = brush thickness.
 * Since layers are drawn from dark to light, a layer doesn't come within half a brush of a darker neighboring region
 * or the image edge (so it doesn't spill over and spoil them). The part that spills onto a lighter neighbor
 * is covered later by that light layer. So that fine details (outline, thin line) aren't lost to the brush,
 * there is a "fine detail" backup. Nearby lines are joined into a single zigzag stroke (fewer strokes).
 * Output: layer -> line -> points (normalized in image space, 0..1).
 */
object ColorFill {

    const val MAX_STROKES = 1500

    /** Row spacing / brush thickness. Below 1: rows overlap, so no gap line is left between them. */
    private const val ROW_FACTOR = 0.72f
    private const val DARK_GAP_LUM = 45   // the edge margin applies only to neighbour layers darker by at least this much (brightness)

    /** Batch drawing accepts more strokes; with a thin brush (many rows) even more. */
    fun strokeCap(brush: Float): Int =
        if (DrawState.batch) (if (brush < 3f) 14000 else if (brush < 4f) 5000 else 3000) else MAX_STROKES

    /**
     * Rows are ALWAYS drawn as separate, straight (2-point) lines. In chains joined with zigzags, the short vertical connector pieces at the
     * ends of rows get skipped by the touch system's per-frame sampling (~16 ms at 60 Hz):
     * row ends come up short, the fill doesn't reach the edge, and horizontal smears appear.
     * The start and end of a straight line come out right regardless of speed.
     */
    fun linkRows(): Boolean = false

    /** v39: face mask = superellipse |u|^3+|v|^3<=1 (cuts the corners; soft transition into the main drawing). */
    fun faceMask(cl: ColorLayers): BooleanArray {
        val w = cl.w
        val h = cl.h
        val m = BooleanArray(w * h)
        for (y in 0 until h) {
            val v = kotlin.math.abs((y + 0.5f) / h * 2f - 1f)
            val v3 = v * v * v
            for (x in 0 until w) {
                val u = kotlin.math.abs((x + 0.5f) / w * 2f - 1f)
                m[y * w + x] = u * u * u + v3 <= 1f
            }
        }
        return m
    }

    /** v49: detail pass fill (same mask as the face; simplify = DETAIL_SIMPLIFY). */
    fun detailFill(p: DetailPass, fw: Float, fh: Float, brush: Float): List<List<List<PointF>>> =
        generate(p.cl, p.rect.width() * fw, p.rect.height() * fh, brush, strokeCap(brush), linkRows(), DrawState.DETAIL_SIMPLIFY, faceMask(p.cl))

    /** v49: removes the inner rectangles of the given regions from the main fill. */
    fun clipMain(fill: List<List<List<PointF>>>, rects: List<RectF>): List<List<List<PointF>>> =
        if (rects.isEmpty()) fill else fill.map { layer -> var l = layer; for (r in rects) l = clipOutside(l, faceInner(r)); l }

    /** v39: inner rectangle the main strokes are clipped to = the square that fits exactly inside the mask (0.79 ratio); the remaining ring is drawn twice, with the face on top. */
    fun faceInner(r: RectF): RectF {
        val cx = (r.left + r.right) / 2f
        val cy = (r.top + r.bottom) / 2f
        val hw = r.width() * 0.79f / 2f
        val hh = r.height() * 0.79f / 2f
        return RectF(cx - hw, cy - hh, cx + hw, cy + hh)
    }

    /** The part [t0,t1] of segment [a]->[b] that lies INSIDE the rectangle (Liang-Barsky); null if none. */
    private fun segInside(ax: Float, ay: Float, bx: Float, by: Float, r: RectF): FloatArray? {
        var t0 = 0f
        var t1 = 1f
        val dx = bx - ax
        val dy = by - ay
        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(ax - r.left, r.right - ax, ay - r.top, r.bottom - ay)
        for (i in 0 until 4) {
            if (p[i] == 0f) {
                if (q[i] < 0f) return null
            } else {
                val t = q[i] / p[i]
                if (p[i] < 0f) {
                    if (t > t1) return null
                    if (t > t0) t0 = t
                } else {
                    if (t < t0) return null
                    if (t < t1) t1 = t
                }
            }
        }
        return if (t1 - t0 <= 1e-6f) null else floatArrayOf(t0, t1)
    }

    /**
     * v38: clips strokes to the OUTSIDE of the rectangle (normalised box space); the parts inside are dropped (the face second pass
     * redraws that area completely anyway). This avoids both double drawing and unnecessary strokes.
     */
    fun clipOutside(strokes: List<List<PointF>>, r: RectF): List<List<PointF>> {
        val out = ArrayList<List<PointF>>()
        for (st in strokes) {
            if (st.isEmpty()) continue
            if (st.size == 1) {
                val a = st[0]
                if (!(a.x >= r.left && a.x <= r.right && a.y >= r.top && a.y <= r.bottom)) out.add(st)
                continue
            }
            var cur = ArrayList<PointF>()
            for (i in 0 until st.size - 1) {
                val a = st[i]
                val b = st[i + 1]
                val iv = segInside(a.x, a.y, b.x, b.y, r)
                if (iv == null) {
                    if (cur.isEmpty()) cur.add(a)
                    cur.add(b)
                } else {
                    if (iv[0] > 1e-6f) {
                        if (cur.isEmpty()) cur.add(a)
                        cur.add(PointF(a.x + (b.x - a.x) * iv[0], a.y + (b.y - a.y) * iv[0]))
                    }
                    if (cur.size >= 2) out.add(cur)
                    cur = ArrayList()
                    if (iv[1] < 1f - 1e-6f) {
                        cur.add(PointF(a.x + (b.x - a.x) * iv[1], a.y + (b.y - a.y) * iv[1]))
                        cur.add(b)
                    }
                }
            }
            if (cur.size >= 2) out.add(cur)
        }
        return out
    }

    /** Index of the layer that has the same color as the canvas (needs no drawing), or -1 if none. Doesn't touch the line layer. */
    fun baseLayer(cl: ColorLayers, ignoreCanvas: Boolean = false): Int {
        if (!DrawState.skipBase || (!ignoreCanvas && !DrawState.canvasSkipOk)) return -1
        val fc = cl.fillCount
        if (fc < 2) return -1
        val dark = DrawState.darkBg
        val k = if (dark) 0 else fc - 1
        val c = cl.colors[k]
        val r = (c shr 16) and 255
        val g = (c shr 8) and 255
        val b = c and 255
        if (max(r, max(g, b)) - min(r, min(g, b)) > 24) return -1
        val lum = 0.299f * r + 0.587f * g + 0.114f * b
        return if (dark) (if (lum <= 28f) k else -1) else (if (lum >= 235f) k else -1)
    }

    /** Distance of each pixel to the "src" pixels (src=0). Outside the image is not counted. */
    private fun dtTo(src: BooleanArray, w: Int, h: Int): FloatArray {
        val d = FloatArray(w * h) { if (src[it]) 0f else 1e6f }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                var v = d[i]
                if (x > 0) v = min(v, d[i - 1] + 1f)
                if (y > 0) {
                    v = min(v, d[i - w] + 1f)
                    if (x > 0) v = min(v, d[i - w - 1] + 1.4142f)
                    if (x < w - 1) v = min(v, d[i - w + 1] + 1.4142f)
                }
                d[i] = v
            }
        }
        for (y in h - 1 downTo 0) {
            for (x in w - 1 downTo 0) {
                val i = y * w + x
                var v = d[i]
                if (x < w - 1) v = min(v, d[i + 1] + 1f)
                if (y < h - 1) {
                    v = min(v, d[i + w] + 1f)
                    if (x < w - 1) v = min(v, d[i + w + 1] + 1.4142f)
                    if (x > 0) v = min(v, d[i + w - 1] + 1.4142f)
                }
                d[i] = v
            }
        }
        return d
    }

    private fun lenOf(st: List<PointF>, sx: Float, sy: Float): Float {
        var l = 0f
        for (k in 1 until st.size) {
            l += hypot((st[k].x - st[k - 1].x) * sx, (st[k].y - st[k - 1].y) * sy)
        }
        return l
    }

    /**
     * boxW/boxH: size of the draw box in screen pixels, brush: brush thickness (screen pixels).
     */
    fun generate(
        cl: ColorLayers,
        boxW: Float,
        boxH: Float,
        brush: Float,
        maxStrokes: Int = MAX_STROKES,
        link: Boolean = true,
        minRun: Int = 1,
        /** v39 face pass: only pixels inside this mask are drawn; the base layer is not skipped. */
        mask: BooleanArray? = null
    ): List<List<List<PointF>>> {
        val w = cl.w
        val h = cl.h
        val n = w * h
        val scale = max(0.01f, min(boxW / w, boxH / h))   // ekran pikseli / harita pikseli
        val br = max(2f, brush)
        val s = max(0.3f, ROW_FACTOR * br / scale)         // row spacing (map pixels, can go below 1 so no gaps are left between rows with a thin brush); denser than the brush: rows overlap
        val r = max(0.75f, 0.42f * br / scale)             // margin inward from the image edge
        // Margin from a darker neighbor (already drawn, especially thin outlines): brush radius + half a pixel.
        // With less, the brush of a light layer covers the dark line and the outlines end up broken / lost.
        val rDark = 0.5f * br / scale + 0.5f
        val gapMax = max(1, (0.6f * br / scale).toInt())   // pass over gaps up to this size
        val half = s / 2f
        val linkDist = if (link) 1.7f * s else -1f                            // distance for joining lines with a zigzag
        val maxChainMap = 3500f / scale                    // tek hareketin en uzun boyu
        // Bridge: if between two pieces in the same row there are only pixels of layers that will be drawn LATER (lighter),
        // a line is drawn across; the next layer covers those pixels anyway. Instead of starting a new stroke
        // (~45 ms fixed time), crossing the gap quickly is cheaper, so the bridge is built as long as that holds.
        // The bridge is built as long as it is cheaper than starting a new stroke (gap + shortest line ≈ 30-40 ms)
        // (DrawTiming.bridgePx). Upper limit: if the next layer misses a strip, long bridges leave a mark; even though verification
        // during drawing repairs these, the limit reduces the risk.
        val bridgeMax = if (DrawState.batch) min(max(gapMax, (DrawTiming.bridgePx(DrawState.speed) / scale).toInt()), gapMax + 60) else gapMax
        val nLab = cl.fillCount
        val lumArr = IntArray(max(nLab, 1))
        var lightK = -1
        var lumBest = -1
        for (c in 0 until nLab) {
            val col = cl.colors[c]
            val lv = (299 * ((col shr 16) and 255) + 587 * ((col shr 8) and 255) + 114 * (col and 255)) / 1000
            lumArr[c] = lv
            if (lv > lumBest) { lumBest = lv; lightK = c }
        }
        val srcLab = if (minRun >= 3) absorbBlobs(cl.labels, w, h, nLab, cl.colors) else cl.labels
        val lab = cleanRuns(srcLab, w, h, minRun, lumArr, lightK)
        val skipK = if (mask != null) -1 else baseLayer(cl)

        // Layers are independent: each is computed on its own thread
        fun layer(k: Int): List<List<PointF>> {
            if (k == skipK) {
                DrawLog.log("  FILL layer=$k SKIPPED (zemin rengi)")
                return emptyList()
            }
            val tk = System.nanoTime()
            val sp = cl.sparkle?.let { m -> if (mask == null) m else BooleanArray(n) { m[it] && mask[it] } }
            if (sp != null && k == cl.count - 1) {
                val o = SparkleLayer.strokes(sp, w, h, s, 0.5f * br / scale).map { normalize(it, w, h) }
                DrawLog.log("  FILL layer=$k SPARKLE strokes=${o.size} ${DrawLog.ms(tk)}ms")
                return o
            }
            val ol = cl.outline?.let { m -> if (mask == null) m else BooleanArray(n) { m[it] && mask[it] } }
            if (ol != null && k == cl.fillCount) {
                val o = OutlineLayer.strokes(ol, w, h).map { normalize(it, w, h) }
                DrawLog.log("  FILL layer=$k OUTLINE strokes=${o.size} ${DrawLog.ms(tk)}ms")
                return o
            }
            val inside = BooleanArray(n) { lab[it].toInt() == k && (mask == null || mask[it]) }
            // The edge margin is applied only against DARKER neighbors (already drawn) and the image edge.
            // The part spilling onto a lighter neighbor is covered later by that light layer, so no gaps are left between regions.
            // v32: the margin applies only against clearly DARKER layers (brightness difference >= 45). Between neighbour layers of similar
            // brightness (sky clouds, skin/hair tones) the margin left gaps (feather-thin black lines).
            // Offline test: character ΔE 11.35 -> 9.89 (p99 62 -> 48), girl face 6.40 -> 5.90; strokes +2..9%.
            val dIn = dtTo(BooleanArray(n) { val q = lab[it].toInt(); q < k && lumArr[q] <= lumArr[k] - DARK_GAP_LUM }, w, h)
            val core = BooleanArray(n)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x
                    if (!inside[i]) continue
                    val border = min(min(x + 1, y + 1), min(w - x, h - y)).toFloat()
                    if (dIn[i] >= rDark && border >= r) core[i] = true
                }
            }
            // Small (<=120 pixels) regions at least 45 units lighter than their dominant neighbor (eye highlight, tooth tip, light spot):
            // the edge margin pulled in from the dark neighbor used to erase them completely. No margin is applied to these; the brush
            // spills onto the dark edge by at most one brush radius.
            run {
                val seenC = BooleanArray(n)
                val qC = IntArray(n)
                val nbC = IntArray(lumArr.size)
                for (s0 in 0 until n) {
                    if (seenC[s0] || !inside[s0]) continue
                    var head = 0
                    var tail = 0
                    qC[tail++] = s0
                    seenC[s0] = true
                    java.util.Arrays.fill(nbC, 0)
                    while (head < tail) {
                        val i = qC[head++]
                        val x = i % w
                        val yy = i / w
                        for (dy in -1..1) for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val xx = x + dx
                            val y2 = yy + dy
                            if (xx < 0 || y2 < 0 || xx >= w || y2 >= h) continue
                            val j = y2 * w + xx
                            if (inside[j]) {
                                if (!seenC[j]) { seenC[j] = true; qC[tail++] = j }
                            } else {
                                val lj = lab[j].toInt()
                                if (lj >= 0 && lj < nbC.size) nbC[lj]++
                            }
                        }
                    }
                    if (tail > 120 || k >= lumArr.size) continue
                    var m = -1
                    var bc = 0
                    for (c in nbC.indices) if (nbC[c] > bc) { bc = nbC[c]; m = c }
                    if (m < 0 || lumArr[k] - lumArr[m] < 45) continue
                    for (t in 0 until tail) {
                        val i = qC[t]
                        val x = i % w
                        val yy = i / w
                        val border = min(min(x + 1, yy + 1), min(w - x, h - yy)).toFloat()
                        if (border >= r) core[i] = true
                    }
                }
            }

            val chains = ArrayList<List<PointF>>()
            var cur: ArrayList<PointF>? = null
            var curLen = 0f
            var j = 0
            while (true) {
                val yc = s * (j + 0.5f)
                if (yc >= h) break
                val yi = yc.toInt().coerceIn(0, h - 1)
                val ylo = max(0, (yc - half).toInt())
                val yhi = max(ylo, min(h - 1, (yc + half).toInt() - 1))
                val xs = ArrayList<IntArray>()
                var start = -1
                var last = -1
                val rowBase = yi * w
                for (x in 0 until w) {
                    if (core[rowBase + x]) {
                        if (start < 0) {
                            start = x
                        } else if (x - last - 1 > gapMax) {
                            xs.add(intArrayOf(start, last))
                            start = x
                        }
                        last = x
                    }
                }
                if (start >= 0) xs.add(intArrayOf(start, last))

                if (bridgeMax > gapMax) {
                    var q = 0
                    while (q < xs.size - 1) {
                        val a = xs[q]
                        val b = xs[q + 1]
                        val g0 = a[1] + 1
                        val g1 = b[0] - 1
                        var ok = g1 - g0 + 1 <= bridgeMax
                        if (ok) {
                            var x = g0
                            while (x <= g1 && ok) {
                                var yy = ylo
                                while (yy <= yhi) {
                                    if (lab[yy * w + x].toInt() < k) {
                                        ok = false
                                        break
                                    }
                                    yy++
                                }
                                x++
                            }
                        }
                        if (ok) {
                            a[1] = b[1]
                            xs.removeAt(q + 1)
                        } else {
                            q++
                        }
                    }
                }

                // Back-and-forth (zigzag) order
                val rtl = j % 2 == 1
                val cnt = xs.size
                for (t in 0 until cnt) {
                    val rn = if (rtl) xs[cnt - 1 - t] else xs[t]
                    val sx = (if (rtl) rn[1] else rn[0]) + 0.5f
                    val ex = (if (rtl) rn[0] else rn[1]) + 0.5f
                    val c = cur
                    var linked = false
                    if (c != null) {
                        val lp = c[c.size - 1]
                        val gap = hypot(lp.x - sx, lp.y - yc)
                        if (gap <= linkDist && curLen < maxChainMap) {
                            curLen += gap + abs(ex - sx)
                            c.add(PointF(sx, yc))
                            c.add(PointF(ex, yc))
                            linked = true
                        }
                    }
                    if (!linked) {
                        if (c != null) chains.add(normalize(c, w, h))
                        val nc = ArrayList<PointF>()
                        nc.add(PointF(sx, yc))
                        nc.add(PointF(ex, yc))
                        cur = nc
                        curLen = abs(ex - sx)
                    }
                }
                j++
            }
            val tailChain = cur
            if (tailChain != null) chains.add(normalize(tailChain, w, h))
            DrawLog.log("  FILL layer=$k rows=$j chains=${chains.size} ${DrawLog.ms(tk)}ms")
            return chains
        }

        DrawLog.log("FILL START box=${boxW.toInt()}x${boxH.toInt()} map=${w}x$h brush=$brush rowStep=${s} link=$link minRun=$minRun cap=$maxStrokes bridgeMax=$bridgeMax skipLayer=$skipK")
        val tAll = System.nanoTime()
        val res = arrayOfNulls<List<List<PointF>>>(cl.count)
        val cores = max(1, min(cl.count, Runtime.getRuntime().availableProcessors()))
        if (cores > 1) {
            val ex = java.util.concurrent.Executors.newFixedThreadPool(cores)
            try {
                val fs = (0 until cl.count).map { k -> ex.submit(java.util.concurrent.Callable { layer(k) }) }
                for (k in 0 until cl.count) res[k] = fs[k].get()
            } finally {
                ex.shutdown()
            }
        } else {
            for (k in 0 until cl.count) res[k] = layer(k)
        }
        val out = ArrayList<List<List<PointF>>>(cl.count)
        for (r0 in res) out.add(r0 ?: emptyList())
        var totalStrokes = 0
        for (l in out) totalStrokes += l.size
        DrawLog.log("FILL DONE strokes=$totalStrokes cores=$cores ${DrawLog.ms(tAll)}ms")
        if (DrawLog.verboseDiag) holeReport(out, lab, cl.fillCount, w, h, 0.5f * br / scale)   // v47: diagnostics only; does not affect the drawing, ~0.25 s
        if (cl.sparkle != null && out.size >= 2) {
            val head = capStrokes(out.subList(0, out.size - 1), w, h, maxStrokes)
            return head + listOf(out[out.size - 1])
        }
        return capStrokes(out, w, h, maxStrokes)
    }

    /**
     * Simplification: merges a horizontal piece shorter than m pixels in a row into the color of its longer neighboring piece.
     * Only pieces that are also short vertically (a real speck / glitch piece) are removed; pieces extending vertically
     * (contour, thin line) are kept. So many small strokes disappear but no holes are left.
     */
    private const val THIN_MARGIN = 30   // v45: a thin stripe that differs from both neighbours by this much (brightness) is real detail (cord, wrist band); it is not removed


    /**
     * v50: Merges the least noticeable small blobs into a neighbour (at 2D component level). If the colour difference (Lab ΔE) is small a larger blob
     * is removed; if it is clearly different only very small ones are. Offline test (map 400): at the same visual error (including pixels with ΔE>40)
     * about 2% fewer strokes than plain simplify level 5. Something plain simplify cannot do on its own: long but almost
     * invisible colour-transition blobs.
     */
    private fun absorbBlobs(src: ByteArray, w: Int, h: Int, nLab: Int, colors: IntArray): ByteArray {
        if (nLab < 2) return src
        val dE = Array(nLab) { a -> FloatArray(nLab) { b -> if (a == b) 0f else sqrt(ColorQuant.colorDist2(colors[a] and 0xFFFFFF, colors[b] and 0xFFFFFF)) } }
        val out = src.copyOf()
        val total = w * h
        val comp = IntArray(total)
        val queue = IntArray(total)
        val tally = IntArray(nLab)
        for (iter in 0 until 2) {
            java.util.Arrays.fill(comp, 0)
            var cid = 0
            for (start in 0 until total) {
                if (comp[start] != 0) continue
                cid++
                val l = out[start].toInt()
                var qh = 0
                var qt = 0
                queue[qt++] = start
                comp[start] = cid
                java.util.Arrays.fill(tally, 0)
                var big = false
                while (qh < qt) {
                    val p = queue[qh++]
                    val y = p / w
                    val x = p - y * w
                    // 4 neighbours
                    for (d in 0 until 4) {
                        val nx = x + (if (d == 0) 1 else if (d == 1) -1 else 0)
                        val ny = y + (if (d == 2) 1 else if (d == 3) -1 else 0)
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                        val q = ny * w + nx
                        val ql = out[q].toInt()
                        if (ql == l) {
                            if (comp[q] == 0) { comp[q] = cid; queue[qt++] = q }
                        } else tally[ql]++
                    }
                }
                if (qt > 400) continue
                var bn = -1
                var bc = 0
                for (c in 0 until nLab) if (tally[c] > bc) { bc = tally[c]; bn = c }
                if (bn < 0) continue
                val d = dE[l][bn]
                val amax = if (d < 10f) 150 else if (d < 20f) 50 else 8
                if (qt <= amax) for (i in 0 until qt) out[queue[i]] = bn.toByte()
            }
        }
        return out
    }

    private fun cleanRuns(src: ByteArray, w: Int, h: Int, m: Int, lum: IntArray? = null, light: Int = -1): ByteArray {
        if (m <= 1) return src
        val mv = kotlin.math.ceil(1.6f * m).toInt()
        val n = w * h
        // Length of the vertical piece each pixel belongs to (by original labels)
        val vl = IntArray(n)
        for (x in 0 until w) {
            var y0 = 0
            for (y in 1..h) {
                if (y == h || src[y * w + x] != src[(y - 1) * w + x]) {
                    val len = y - y0
                    for (yy in y0 until y) vl[yy * w + x] = len
                    y0 = y
                }
            }
        }
        // Sufficiently large connected pieces of the darkest layer (outline lines) are kept: a thin/diagonal line
        // looks short vertically and would otherwise vanish. Small specks are still cleaned.
        val keepDark = BooleanArray(n)
        run {
            val seen = BooleanArray(n)
            val q = IntArray(n)
            val minComp = 3 * m
            for (s0 in 0 until n) {
                if (seen[s0] || src[s0].toInt() != 0) continue
                var head = 0
                var tail = 0
                q[tail++] = s0
                seen[s0] = true
                while (head < tail) {
                    val i = q[head++]
                    val x = i % w
                    val y = i / w
                    for (dy in -1..1) for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val xx = x + dx
                        val yy = y + dy
                        if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                        val j = yy * w + xx
                        if (!seen[j] && src[j].toInt() == 0) {
                            seen[j] = true
                            q[tail++] = j
                        }
                    }
                }
                if (tail >= minComp) for (t in 0 until tail) keepDark[q[t]] = true
            }
        }
        // Small regions clearly lighter than their surroundings (eye highlight, tooth, light spot) must not be erased by simplification.
        // Those that differ little from their surroundings (white freckles on a yellow background) aren't kept: so the stroke count doesn't grow.
        if (lum != null && light >= 0 && light < lum.size) {
            val seenL = BooleanArray(n)
            val qL = IntArray(n)
            val nb = IntArray(lum.size)
            for (s0 in 0 until n) {
                if (seenL[s0] || src[s0].toInt() != light) continue
                var head = 0
                var tail = 0
                qL[tail++] = s0
                seenL[s0] = true
                java.util.Arrays.fill(nb, 0)
                while (head < tail) {
                    val i = qL[head++]
                    val x = i % w
                    val y = i / w
                    for (dy in -1..1) for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val xx = x + dx
                        val yy = y + dy
                        if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                        val j = yy * w + xx
                        val lj = src[j].toInt()
                        if (lj == light) {
                            if (!seenL[j]) { seenL[j] = true; qL[tail++] = j }
                        } else if (lj >= 0 && lj < nb.size) nb[lj]++
                    }
                }
                if (tail in 2..250) {
                    var bestN = -1
                    var bc = 0
                    for (c in nb.indices) if (nb[c] > bc) { bc = nb[c]; bestN = c }
                    if (bestN >= 0 && lum[light] - lum[bestN] >= 45) {
                        for (t in 0 until tail) keepDark[qL[t]] = true
                    }
                }
            }
        }
        val out = src.copyOf()
        val st = IntArray(w + 1)
        val en = IntArray(w + 1)
        for (y in 0 until h) {
            val base = y * w
            for (pass in 0 until 2) {
                var nr = 0
                var s0 = 0
                for (x in 1..w) {
                    if (x == w || out[base + x] != out[base + x - 1]) {
                        st[nr] = s0
                        en[nr] = x
                        nr++
                        s0 = x
                    }
                }
                if (nr <= 1) break
                var changed = false
                for (i in 0 until nr) {
                    val len = en[i] - st[i]
                    if (len >= m) continue
                    var mx = 0
                    for (x in st[i] until en[i]) if (vl[base + x] > mx) mx = vl[base + x]
                    if (mx >= mv) continue
                    var protectedRun = false
                    for (x in st[i] until en[i]) if (keepDark[base + x]) { protectedRun = true; break }
                    if (protectedRun) continue
                    if (lum != null && i > 0 && i < nr - 1) {
                        val a = out[base + st[i]].toInt()
                        val b = out[base + st[i] - 1].toInt()
                        val d = out[base + en[i]].toInt()
                        if (a < lum.size && b < lum.size && d < lum.size) {
                            val lc = lum[a]
                            val lo = min(lum[b], lum[d])
                            val hi = max(lum[b], lum[d])
                            if (lc < lo - THIN_MARGIN || lc > hi + THIN_MARGIN) continue
                        }
                    }
                    val left = if (i > 0) en[i - 1] - st[i - 1] else -1
                    val right = if (i < nr - 1) en[i + 1] - st[i + 1] else -1
                    val srcLab = if (left >= right) out[base + st[i] - 1] else out[base + en[i]]
                    for (x in st[i] until en[i]) out[base + x] = srcLab
                    changed = true
                }
                if (!changed) break
            }
        }
        return out
    }

    /**
     * Diagnostic (does not change behavior): are there pixels not covered by the brush trace of any line? For each layer, logs the
     * number of pixels, among that layer's labeled pixels (whose final color is that layer), that no layer's line covers, and the longest
     * horizontal gaps. It tells apart whether thin horizontal gaps in the drawn result come from generation (edge margin, skipped row)
     * or from loss during drawing. Coordinates are map pixels.
     */
    private fun holeReport(out: List<List<List<PointF>>>, lab: ByteArray, fillCount: Int, w: Int, h: Int, rr: Float) {
        try {
            val t0 = System.nanoTime()
            val cov = BooleanArray(w * h)
            val ir = (rr + 0.999f).toInt()
            val r2 = rr * rr + 0.25f
            fun stamp(x: Float, y: Float) {
                val cx = x.toInt()
                val cy = y.toInt()
                for (dy in -ir..ir) for (dx in -ir..ir) {
                    val px = cx + dx
                    val py = cy + dy
                    if (px < 0 || py < 0 || px >= w || py >= h) continue
                    val ex = px + 0.5f - x
                    val ey = py + 0.5f - y
                    if (ex * ex + ey * ey <= r2) cov[py * w + px] = true
                }
            }
            for (lst in out) for (st in lst) {
                if (st.size == 1) stamp(st[0].x * w, st[0].y * h)
                for (k in 1 until st.size) {
                    val x0 = st[k - 1].x * w
                    val y0 = st[k - 1].y * h
                    val x1 = st[k].x * w
                    val y1 = st[k].y * h
                    val n = max(1, (hypot(x1 - x0, y1 - y0) * 2f).toInt())
                    for (t in 0..n) stamp(x0 + (x1 - x0) * t / n, y0 + (y1 - y0) * t / n)
                }
            }
            val px = IntArray(max(fillCount, 1))
            val un = IntArray(max(fillCount, 1))
            val runs = ArrayList<IntArray>()   // [length, x, y, layer]
            for (y in 0 until h) {
                var rs = -1
                var rk = -1
                for (x in 0..w) {
                    val k = if (x < w) lab[y * w + x].toInt() else -2
                    val hole = x < w && k >= 0 && k < fillCount && !cov[y * w + x]
                    if (x < w && k >= 0 && k < fillCount) {
                        px[k]++
                        if (hole) un[k]++
                    }
                    if (hole && rs >= 0 && k == rk) continue
                    if (rs >= 0 && x - rs >= 8) runs.add(intArrayOf(x - rs, rs, y, rk))
                    if (hole) { rs = x; rk = k } else { rs = -1; rk = -1 }
                }
            }
            val sb = StringBuilder()
            var totPx = 0
            var totUn = 0
            for (k in 0 until fillCount) {
                totPx += px[k]
                totUn += un[k]
                sb.append(" L").append(k).append('=').append(un[k]).append('/').append(px[k])
            }
            runs.sortByDescending { it[0] }
            val top = StringBuilder()
            for (i in 0 until min(8, runs.size)) {
                top.append(" (").append(runs[i][1]).append(',').append(runs[i][2]).append(" len=").append(runs[i][0]).append(" L").append(runs[i][3]).append(')')
            }
            DrawLog.log("FILL HOLES uncovered=$totUn/$totPx (${if (totPx > 0) totUn * 1000 / totPx / 10f else 0f}%) per-layer:$sb horizRuns>=8px=${runs.size} longest:$top ${DrawLog.ms(t0)}ms")
        } catch (e: Throwable) {
            DrawLog.log("FILL HOLES ERR $e")
        }
    }

    private fun normalize(c: List<PointF>, w: Int, h: Int): List<PointF> {
        val res = ArrayList<PointF>(c.size)
        for (p in c) res.add(PointF(p.x / w, p.y / h))
        return res
    }

    /** If there are too many strokes, drops the shortest ones (so the drawing doesn't take too long). */
    private fun capStrokes(
        src: List<List<List<PointF>>>,
        w: Int,
        h: Int,
        maxStrokes: Int
    ): List<List<List<PointF>>> {
        var total = 0
        for (l in src) total += l.size
        if (total <= maxStrokes) return src
        val lens = FloatArray(total)
        var q = 0
        for (l in src) for (st in l) lens[q++] = lenOf(st, w.toFloat(), h.toFloat())
        val sorted = lens.copyOf()
        sorted.sort()
        val thr = sorted[total - maxStrokes]
        DrawLog.log("FILL CAP trimmed strokes $total -> ~$maxStrokes (shortest strokes dropped: detail may be lost) thr=$thr")
        // Don't drop all lines whose length is EXACTLY equal to the threshold: they are kept (in order) until the budget is full
        var above = 0
        for (v in lens) if (v > thr) above++
        var tieBudget = max(0, maxStrokes - above)
        return src.map { l ->
            l.filter {
                val v = lenOf(it, w.toFloat(), h.toFloat())
                if (v > thr) true
                else if (v == thr && tieBudget > 0) { tieBudget--; true }
                else false
            }
        }
    }

    /** Estimated drawing time (seconds): stroke times + delay between groups + layer wait / palette scan. */
    fun estimateSeconds(fill: List<List<List<PointF>>>, fitW: Float, fitH: Float, speed: Float): Int {
        var ms = 0L
        var strokes = 0
        for (l in fill) {
            var layerMs = 0L
            for (st in l) {
                layerMs += DrawTiming.durationSimplified(st, fitW, fitH, speed) + DrawTiming.gapMs()
                strokes++
            }
            ms += layerMs
        }
        ms += (strokes / DrawState.estimateCap() + 1) * (DrawTiming.BATCH_MS + DrawTiming.batchPauseMs())
        val active = fill.count { it.isNotEmpty() }
        ms += active * 700L
        if (DrawState.autoPick) ms += 10000L + active * 2500L
        DrawLog.log("ESTIMATE total=${ms / 1000L}s strokes=$strokes activeLayers=$active speed=$speed cap=${DrawState.estimateCap()} turbo=${DrawState.turbo}")
        return (ms / 1000L).toInt()
    }

    fun countStrokes(fill: List<List<List<PointF>>>): Int {
        var n = 0
        for (l in fill) n += l.size
        return n
    }

    fun formatTime(sec: Int): String =
        if (sec < 90) "~$sec " + L.t("sn", "s", "s") else "~${(sec + 30) / 60} " + L.t("dk", "min", "min")
}
