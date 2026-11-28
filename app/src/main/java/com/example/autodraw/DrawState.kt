package com.example.autodraw

import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.abs

/** State shared between the app and the accessibility service. */
object DrawState {
    /** Lines, normalized in image space (x,y: 0..1). (Line / Shading / Mixed modes) */
    @Volatile var strokes: List<List<PointF>> = emptyList()

    /** The image's width / height ratio. */
    @Volatile var aspect: Float = 1f

    /** Is Instagram's draw background dark? (For preview colors.) */
    @Volatile var darkBg: Boolean = true

    /** Drawing speed (pixels / millisecond). */
    @Volatile var speed: Float = 1.3f

    /** Speed from the slider value (0..100). Same as before up to 60, rises more steeply above. */
    fun speedFor(p: Int): Float = 0.4f + p * 0.03f + maxOf(0, p - 60) * 0.05f

    /** Batch drawing: sends many lines in order in a single gesture (much faster). */
    @Volatile var batch: Boolean = true

    /** The most strokes the device accepts in a single gesture (updated when the service connects). */
    @Volatile var batchMax: Int = 10

    fun strokesPerGesture(): Int = if (batch) maxOf(1, batchMax) else 1

    /** Typical group size for the time estimate (at Turbo 2/3 the tempo starts low and climbs, so the average is smaller). */
    fun estimateCap(): Int = if (turbo >= 2) minOf(strokesPerGesture(), 14) else strokesPerGesture()

    /**
     * Turbo level: 0 = off, 1 = short wait times, 2 = + shorter time per corner and 1.5x speed,
     * 3 = fastest (1.8x speed, shortest times). The risk of losing detail rises at high levels.
     */
    @Volatile var turbo: Int = 0

    // ---------- Color mode ----------

    /** Is color mode selected? */
    @Volatile var colorMode: Boolean = false

    /** Layer label map + colors. The fill lines are generated at draw time according to the box size. */
    @Volatile var layers: ColorLayers? = null

    /** Pick colors automatically from Instagram's palette (scan the palette with a screenshot + tap). */
    @Volatile var autoPick: Boolean = true

    /**
     * When picking a color, long-press the nearest circle in the palette and pick the exact color from the shade strip Instagram opens.
     * If off, the old behavior: the image is rounded to the ready-made palette colors and only tapped.
     */
    @Volatile var shadePick: Boolean = true

    /** The maximum number of colors chosen by the user (upper limit when picking by the palette). */
    @Volatile var maxColors: Int = 5

    /** Simplification level (1 = full detail, 8 = fastest): horizontal specks shorter than this many pixels merge into the neighboring color. */
    @Volatile var simplify: Int = 5

    /**
     * Don't draw the layer in the background color: Instagram's canvas is already this color (the lightest layer on a light background, the darkest on a dark background,
     * only if its color is really close to the background). Since it's usually the largest part of the area, it shortens the time a lot, and the image stays the same.
     */
    @Volatile var skipBase: Boolean = true

    /** Brush thickness = line spacing (screen pixels). */
    @Volatile var brushPx: Float = 2f

    /** At the start of drawing, is the canvas background really flat and in the base color? If not, the base layer isn't skipped. */
    @Volatile var canvasSkipOk: Boolean = false   // v23: the preview is cautious: until the canvas is verified flat, the base layer (e.g. black neck) is shown

    /** Was the brush really measured with MEASURE? If not, the 2 px assumption can spoil the drawing. */
    @Volatile var brushMeasured: Boolean = false

    /** Ready fill for the main-screen preview (generated at the default box size). */
    @Volatile var previewFill: List<List<List<PointF>>>? = null
    @Volatile var previewFitW: Float = 1f
    @Volatile var previewFitH: Float = 1f
    @Volatile var previewBrush: Float = 2f

    fun hasContent(): Boolean = if (colorMode) layers != null else strokes.isNotEmpty()

    /** Fits the image (rw x rh) into its box, centered, without distorting the ratio. Returns coordinates relative to the box. */
    fun fit(rw: Float, rh: Float): RectF {
        val a = aspect
        val dw: Float
        val dh: Float
        if (rw / rh > a) {
            dh = rh
            dw = rh * a
        } else {
            dw = rw
            dh = rw / a
        }
        val ox = (rw - dw) / 2f
        val oy = (rh - dh) / 2f
        return RectF(ox, oy, ox + dw, oy + dh)
    }

    /** Adds a normalized line to the Path. A zero-length line is extended slightly so it shows up as a dot. */
    fun appendStroke(p: Path, st: List<PointF>, ox: Float, oy: Float, sw: Float, sh: Float) {
        if (st.isEmpty()) return
        val x0 = ox + st[0].x * sw
        val y0 = oy + st[0].y * sh
        p.moveTo(x0, y0)
        var moved = false
        for (k in 1 until st.size) {
            val x = ox + st[k].x * sw
            val y = oy + st[k].y * sh
            if (abs(x - x0) > 0.05f || abs(y - y0) > 0.05f) moved = true
            p.lineTo(x, y)
        }
        if (!moved) p.lineTo(x0 + 0.1f, y0)
    }
}
