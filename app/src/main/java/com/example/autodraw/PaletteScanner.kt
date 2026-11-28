package com.example.autodraw

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A single-colored circle found on screen (a palette color): center coordinates, diameter and color (0xRRGGBB). */
class Swatch(val x: Float, val y: Float, val d: Float, val color: Int) {
    /** Palette page (0 = first page). */
    var page: Int = 0
}

/**
 * Finds Instagram's color palette at the bottom in a screenshot.
 *
 * Logic: scans the lower part of the screen row by row; collects flat-colored, roughly circle-sized
 * blobs (horizontal and vertical lengths close to each other). The row that has the most blobs of
 * similar size on the same line is the palette. Thin lines / text / icons are eliminated by the size and "fill" test.
 */
object PaletteScanner {

    private const val TOL = 26   // the per-channel difference allowed for counting as the same color

    private fun same(a: Int, b: Int): Boolean =
        abs(((a shr 16) and 255) - ((b shr 16) and 255)) <= TOL &&
            abs(((a shr 8) and 255) - ((b shr 8) and 255)) <= TOL &&
            abs((a and 255) - (b and 255)) <= TOL

    private fun findBlobs(px: IntArray, w: Int, h: Int, density: Float, yFrom: Int, yTo: Int): ArrayList<Swatch> {
        // Size limits depend on the screen width (independent of device density)
        val minD = w * 0.022f
        val maxD = w * 0.10f
        val step = max(2, (w * 0.005f).toInt())
        val blobs = ArrayList<Swatch>()
        var y = max(0, yFrom)
        while (y < min(h, yTo)) {
            var x = 0
            val row = y * w
            while (x < w) {
                val ref = px[row + x]
                var e = x + 1
                while (e < w && same(px[row + e], ref)) e++
                val rw = e - x
                if (rw >= minD && rw <= maxD) {
                    val cx = (x + e - 1) / 2
                    var up = y
                    while (up > 0 && same(px[(up - 1) * w + cx], ref)) up--
                    var dn = y
                    while (dn < h - 1 && same(px[(dn + 1) * w + cx], ref)) dn++
                    val rh = dn - up + 1
                    val cy = (up + dn) / 2
                    val d = rh.toFloat()
                    if (d >= minD && d <= maxD && rw >= 0.45f * d && rw <= 1.3f * d) {
                        var dup = false
                        for (b in blobs) {
                            if (abs(b.x - cx) < d * 0.5f && abs(b.y - cy) < d * 0.5f) {
                                dup = true
                                break
                            }
                        }
                        if (!dup) {
                            blobs.add(Swatch(cx.toFloat(), cy.toFloat(), d, sampleColor(px, w, h, cx, cy, d)))
                        }
                    }
                }
                x = e
            }
            y += step
        }
        return blobs
    }

    private fun dedupe(list: List<Swatch>): List<Swatch> {
        val sorted = list.sortedBy { it.x }
        val res = ArrayList<Swatch>()
        for (s in sorted) {
            val last = res.lastOrNull()
            if (last != null && abs(last.x - s.x) < min(last.d, s.d) * 0.7f) continue
            res.add(s)
        }
        return res
    }

    /**
     * Finds the palette without any hints. Looks for a chain of consecutive circles on the same line, of similar size and
     * at REGULAR spacing (at least 4), so neighboring round buttons like the X / eyedropper on the left and the
     * send button on the right don't get mixed into the palette. Empty list if not found. Sorted left to right.
     */
    fun detect(bmp: Bitmap, density: Float): List<Swatch> {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val blobs = findBlobs(px, w, h, density, (h * 0.45f).toInt(), h)
        if (blobs.size < 4) return emptyList()
        var best: List<Swatch> = emptyList()
        for (a in blobs) {
            val g = blobs.filter {
                abs(it.y - a.y) < a.d * 0.25f && it.d > a.d * 0.65f && it.d < a.d * 1.35f
            }.sortedBy { it.x }
            for (si in 0 until g.size - 1) {
                var pitch = g[si + 1].x - g[si].x
                if (pitch < g[si].d * 1.0f || pitch > g[si].d * 3.0f) continue
                val chain = ArrayList<Swatch>()
                chain.add(g[si])
                chain.add(g[si + 1])
                while (true) {
                    val tx = chain[chain.size - 1].x + pitch
                    var c: Swatch? = null
                    var cd = Float.MAX_VALUE
                    for (b in g) {
                        val dd = abs(b.x - tx)
                        if (dd < pitch * 0.15f && dd < cd) {
                            cd = dd
                            c = b
                        }
                    }
                    if (c == null) break
                    pitch = (c.x - chain[0].x) / chain.size
                    chain.add(c)
                }
                // Alignment filter: drop circles that deviate from the row (like a piece of a side button)
                val ys = chain.map { it.y }.sorted()
                val ds = chain.map { it.d }.sorted()
                val my = ys[ys.size / 2]
                val md = ds[ds.size / 2]
                val aligned = chain.filter { abs(it.y - my) <= md * 0.15f }
                if (aligned.size > best.size) best = aligned
            }
        }
        return if (best.size >= 4) best else emptyList()
    }

    /** Horizontal spacing of the circles (median). */
    fun pitchOf(list: List<Swatch>): Float {
        if (list.size < 2) return 0f
        val gaps = ArrayList<Float>()
        for (i in 1 until list.size) gaps.add(list[i].x - list[i - 1].x)
        gaps.sort()
        return gaps[gaps.size / 2]
    }

    /**
     * If the palette row (refY, diameter refD, circle centers slots, spacing pitch) is known: finds circles only in
     * those slots; there can be a single circle on a page (the last page). Sorted left to right.
     */
    fun detectNear(
        bmp: Bitmap, density: Float, refY: Float, refD: Float, slots: List<Float>, pitch: Float
    ): List<Swatch> {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val blobs = findBlobs(px, w, h, density, (refY - refD * 0.45f).toInt(), (refY + refD * 0.45f).toInt() + 1)
        val out = ArrayList<Swatch>()
        for (sx in slots) {
            var best: Swatch? = null
            var bd = Float.MAX_VALUE
            for (b in blobs) {
                val dx = abs(b.x - sx)
                if (dx < pitch * 0.4f && abs(b.y - refY) < refD * 0.3f && b.d > refD * 0.6f && b.d < refD * 1.4f && dx < bd) {
                    bd = dx
                    best = b
                }
            }
            if (best != null) out.add(best)
        }
        return out
    }

    /** Are the two pages the same (has the end of scrolling been reached)? */
    fun samePage(a: List<Swatch>, b: List<Swatch>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (ColorQuant.colorDist2(a[i].color, b[i].color) > 25f) return false
        }
        return true
    }

    /** The average of a small window at the center of the circle (so the edge / ring doesn't get mixed in). */
    private fun sampleColor(px: IntArray, w: Int, h: Int, cx: Int, cy: Int, d: Float): Int {
        val r = max(1, (d * 0.12f).toInt())
        val size = (r * 2 + 1) * (r * 2 + 1)
        val rs = IntArray(size)
        val gs = IntArray(size)
        val bs = IntArray(size)
        var n = 0
        for (yy in cy - r..cy + r) {
            for (xx in cx - r..cx + r) {
                if (xx !in 0 until w || yy !in 0 until h) continue
                val c = px[yy * w + xx]
                rs[n] = (c shr 16) and 255
                gs[n] = (c shr 8) and 255
                bs[n] = c and 255
                n++
            }
        }
        if (n == 0) return 0
        java.util.Arrays.sort(rs, 0, n)
        java.util.Arrays.sort(gs, 0, n)
        java.util.Arrays.sort(bs, 0, n)
        val mid = n / 2
        return (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
    }

    /**
     * Starting circle for the shade strip. The strip that opens on long press shows light/dark
     * versions of the SAME hue of that circle; so the main criterion is the HUE angle. E.g. dark purple should start from the purple
     * circle, not the blue one. Neutral (gray/black/white) targets are chosen only from neutral circles, by brightness.
     */
    fun nearestBase(list: List<Swatch>, target: Int): Swatch? {
        if (list.isEmpty()) return null
        val lt = FloatArray(3)
        val ls = FloatArray(3)
        ColorQuant.rgbToLab(target and 0xFFFFFF, lt, 0)
        val ct = Math.hypot(lt[1].toDouble(), lt[2].toDouble()).toFloat()
        val ht = Math.toDegrees(Math.atan2(lt[2].toDouble(), lt[1].toDouble())).toFloat()
        var best: Swatch? = null
        var bd = Float.MAX_VALUE
        for (s in list) {
            ColorQuant.rgbToLab(s.color and 0xFFFFFF, ls, 0)
            val cs = Math.hypot(ls[1].toDouble(), ls[2].toDouble()).toFloat()
            val dl = Math.abs(ls[0] - lt[0])
            val cost: Float
            if (ct < 12f) {
                if (cs >= 18f) continue            // neutral target: it can't be a colored circle
                cost = dl
            } else {
                if (cs < 12f) continue             // colored target: a gray circle carries no hue
                val hs = Math.toDegrees(Math.atan2(ls[2].toDouble(), ls[1].toDouble())).toFloat()
                var dh = Math.abs(ht - hs)
                if (dh > 180f) dh = 360f - dh
                cost = dh + 0.5f * dl + 0.35f * Math.abs(cs - ct)   // saturation difference: separates gray-purple / vivid purple
            }
            if (cost < bd) {
                bd = cost
                best = s
            }
        }
        return best ?: nearest(list, target)
    }

    /** The palette color nearest to [target] in Lab (null if none). */
    fun nearest(list: List<Swatch>, target: Int): Swatch? {
        var best: Swatch? = null
        var bd = Float.MAX_VALUE
        for (s in list) {
            val dd = ColorQuant.colorDist2(s.color, target and 0xFFFFFF)
            if (dd < bd) {
                bd = dd
                best = s
            }
        }
        return best
    }
}
