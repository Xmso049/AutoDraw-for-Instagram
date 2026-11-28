package com.example.autodraw

import android.graphics.PointF
import kotlin.math.hypot
import kotlin.math.max

/** Drawing-time calculations (the same rule is used in both the real drawing and the estimate). */
object DrawTiming {
    /** The duration of one screen frame (ms). Computed from the real refresh rate when the service connects (60 Hz ≈ 16.7, 90 Hz ≈ 11.1). */
    @Volatile var frameMs: Float = 16.7f

    /** The gap between two consecutive lines in the same gesture (the pen lifts and comes down again). */
    const val GAP_MS = 10L

    /** The shortest duration of a dot / very short (under 4 px) line. */
    const val MIN_MS = 40L

    /** The shortest duration of a normal line. */
    const val MIN_LINE_MS = 24L

    /** The minimum time for each corner in a line: the system samples the gesture frame by frame, so corners must not be cut. */
    const val SEG_MS = 8f

    /** The estimated delay of sending a gesture group + the callback. */
    const val BATCH_MS = 140L

    /** Corner simplification tolerance before drawing (screen pixels). The real drawing and the estimate use the same value. */
    const val SIMPLIFY_TOL = 0.4f

    /** The wait between groups at Turbo 2/3 (same as DrawService). */
    fun batchPauseMs(): Long = if (DrawState.turbo >= 2) 20L else 0L

    /** Simplifies first, as in the real drawing, then computes the time (for the estimate). */
    fun durationSimplified(pts: List<PointF>, sx: Float, sy: Float, speed: Float): Long {
        val scaled = pts.map { PointF(it.x * sx, it.y * sy) }
        return duration(PathSimplify.rdp(scaled, SIMPLIFY_TOL), 1f, 1f, speed)
    }

    /** With Turbo on, the gap between lines and the shortest line durations get shorter (the time per corner stays the same). */
    // The touch system samples frame by frame: a gap/line/corner time shorter than one frame merges within the same frame,
    // joining lines to each other and cutting corners (stretched lines, distortion). So the lower bound = 1 frame.
    /**
     * 1 = the floors are a full frame (safe). As drawing verification comes out clean repeatedly, the service lowers this down to 0.45
     * (~16 ms instead of ~34 ms per line), and raises it back when it sees errors: it settles at the shortest duration the phone handles without errors.
     */
    @Volatile var floorScale: Float = 1f

    private fun frameCeil(): Long = Math.ceil((frameMs * floorScale).toDouble()).toLong().coerceAtLeast(6L)

    fun gapMs(): Long = max(when (DrawState.turbo) {
        0 -> GAP_MS
        1 -> 4L
        2 -> 3L
        else -> 3L   // 0 ms gap was crashing the system
    }, frameCeil())

    private fun minDotMs(): Long = when (DrawState.turbo) {
        0 -> MIN_MS
        1 -> 24L
        2 -> 20L
        else -> 16L
    }

    private fun minLineMs(): Long = max(when (DrawState.turbo) {
        0 -> MIN_LINE_MS
        1 -> 16L
        2 -> 14L
        else -> 12L
    }, frameCeil())

    private fun segMs(): Float = max(when (DrawState.turbo) {
        0, 1 -> SEG_MS
        2 -> 7f
        else -> 6f
    }, frameMs * floorScale)

    private fun speedMul(): Float = when (DrawState.turbo) {
        0, 1 -> 1f
        2 -> 1.4f
        else -> 1.8f
    }

    /** The fixed cost of starting a new gesture (ms): gap between lines + the shortest line duration. */
    fun strokeStartMs(): Long = gapMs() + minLineMs()

    /**
     * Bridge limit (screen pixels): as long as crossing over a region to be drawn later in the same row without lifting the line
     * is cheaper than starting a new gesture, a bridge is built. Computed with the real speed, including the speed multiplier (turbo).
     * Since the start/end of a straight (2-point) line comes out right regardless of speed, the bridge is safe; zigzag chains are not.
     */
    fun bridgePx(speed: Float): Float = 0.6f * strokeStartMs() * speed * speedMul()

    /** pts: points (scaled by sx, sy). The returned duration is in ms. */
    fun duration(pts: List<PointF>, sx: Float, sy: Float, speed: Float): Long {
        var len = 0f
        for (k in 1 until pts.size) {
            len += hypot((pts[k].x - pts[k - 1].x) * sx, (pts[k].y - pts[k - 1].y) * sy)
        }
        val byLen = len / (speed * speedMul())
        val bySeg = (pts.size - 1) * segMs()
        val minMs = if (len < 4f) minDotMs() else minLineMs()
        return max(byLen, bySeg).toLong().coerceIn(minMs, 20000L)
    }

    /** Estimated time (seconds) for Line / Shading / Mixed modes. */
    fun estimateLinesSeconds(strokes: List<List<PointF>>, screenW: Float, screenH: Float): Int {
        if (strokes.isEmpty()) return 0
        val bw = screenW * 0.7f
        val bh = (bw / DrawState.aspect).coerceIn(300f, screenH * 0.7f)
        val f = DrawState.fit(bw, bh)
        var ms = 700L
        var strokeMs = 0L
        for (st in strokes) strokeMs += durationSimplified(st, f.width(), f.height(), DrawState.speed) + gapMs()
        ms += strokeMs
        ms += (strokes.size / DrawState.estimateCap() + 1) * (BATCH_MS + batchPauseMs())
        return (ms / 1000L).toInt()
    }
}
