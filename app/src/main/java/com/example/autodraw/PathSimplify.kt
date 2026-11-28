package com.example.autodraw

import android.graphics.PointF
import kotlin.math.hypot

/**
 * Ramer-Douglas-Peucker: drops unnecessary corners on the same line. Since the tolerance is very small (sub-pixel),
 * the drawing looks the same to the eye, but the number of events sent to the system and the time per corner go down.
 */
object PathSimplify {
    fun rdp(pts: List<PointF>, tol: Float): List<PointF> {
        val n = pts.size
        if (n < 3) return pts
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        val stack = ArrayList<IntArray>()
        stack.add(intArrayOf(0, n - 1))
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeAt(stack.size - 1)
            if (b <= a + 1) continue
            var maxD = 0f
            var idx = -1
            for (k in a + 1 until b) {
                val d = dist(pts[k], pts[a], pts[b])
                if (d > maxD) { maxD = d; idx = k }
            }
            if (idx >= 0 && maxD > tol) {
                keep[idx] = true
                stack.add(intArrayOf(a, idx))
                stack.add(intArrayOf(idx, b))
            }
        }
        val out = ArrayList<PointF>(n)
        for (k in 0 until n) if (keep[k]) out.add(pts[k])
        return out
    }

    private fun dist(p: PointF, a: PointF, b: PointF): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val l2 = dx * dx + dy * dy
        if (l2 < 1e-6f) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / l2).coerceIn(0f, 1f)
        return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
    }
}
