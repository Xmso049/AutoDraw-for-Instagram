package com.example.autodraw

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * The draw area dragged and resized on screen. The preview of the line is shown inside it.
 * Top left: DRAW, top right: close, bottom right: resize, the rest: move.
 * In color mode, layers are shown in their own colors, at brush thickness.
 */
class SelectionView(
    ctx: Context,
    val lp: WindowManager.LayoutParams,
    private val update: () -> Unit,
    private val onStart: () -> Unit,
    private val onCloseClick: () -> Unit,
    private val onMeasure: () -> Unit = {}
) : View(ctx) {

    private enum class Mode { NONE, MOVE, RESIZE, DRAW, CLOSE, MEASURE }

    private val d = ctx.resources.displayMetrics.density
    private val purple = 0xFF7C4DFF.toInt()

    private val fillPaint = Paint().apply { color = 0x22FFFFFF }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        color = purple
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        color = 0xFFFFEB3B.toInt()
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val brushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val bmpPaint = Paint().apply { isFilterBitmap = false }
    private val infoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * d
        isFakeBoldText = true
    }
    private val infoBg = Paint().apply { color = 0xB0000000.toInt() }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = purple }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 16f * d
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * d
        strokeCap = Paint.Cap.ROUND
    }

    private val path = Path()
    private val drawBtn = RectF()
    private val closeBtn = RectF()
    private val measureBtn = RectF()
    private val handle = RectF()
    private val minSize = (150 * d).toInt()

    private var mode = Mode.NONE
    private var dX = 0f
    private var dY = 0f
    private var sX = 0
    private var sY = 0
    private var sW = 0
    private var sH = 0

    // Color mode preview cache (regenerated when box size / brush / layers change)
    private val layerPaths = ArrayList<Path>()
    private val facePaths = ArrayList<Path>()
    private val faceColors = ArrayList<Int>()
    private var mainFillCount = Int.MAX_VALUE
    private var cacheLayers: ColorLayers? = null
    private var cacheW = 0
    private var cacheH = 0
    private var cacheBrush = 0f
    private var cacheSig = 0
    private var cacheSpeed = Float.NaN
    private var cacheTurbo = -1
    private var cacheBatch = false
    private var cacheBatchMax = -1
    private var cacheSkipBase = false
    private var cacheCanvasSkipOk = false
    private var infoText = ""
    private var fillReady = false
    private var fillToken = 0

    /** So the fill calculation doesn't block the main thread, it's done on a single background thread. */
    private val worker = ThreadPoolExecutor(1, 1, 3, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).apply {
        allowCoreThreadTimeOut(true)
    }

    /** When the overlay is permanently closed, invalidates the pending calculation. */
    fun release() {
        fillToken++
        worker.shutdown()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        drawBtn.set(0f, 0f, 90f * d, 44f * d)
        closeBtn.set(w - 44f * d, 0f, w.toFloat(), 44f * d)
        measureBtn.set(0f, h - 44f * d, 92f * d, h.toFloat())
        handle.set(w - 48f * d, h - 48f * d, w.toFloat(), h.toFloat())
        rebuild()
    }

    fun refresh() {
        cacheLayers = null   // so the fill is regenerated in color mode
        rebuild()
        invalidate()
    }

    private fun rebuild() {
        path.reset()
        if (width == 0 || height == 0) return
        val f = DrawState.fit(width.toFloat(), height.toFloat())
        for (s in DrawState.strokes) {
            if (s.isEmpty()) continue
            path.moveTo(f.left + s[0].x * f.width(), f.top + s[0].y * f.height())
            for (k in 1 until s.size) {
                path.lineTo(f.left + s[k].x * f.width(), f.top + s[k].y * f.height())
            }
        }
    }

    /** True if the fill is ready. If not, starts generating in the background; meanwhile the color map is shown. */
    private fun ensureFill(cl: ColorLayers): Boolean {
        val b = DrawState.brushPx
        // The preview is generated with the SAME settings as the real drawing (upper limit, row merging, simplification)
        val cap = ColorFill.strokeCap(b)
        val link = ColorFill.linkRows()
        val fc = DrawState.faceLayers
        val fr = DrawState.faceRect
        val faceOk = fc != null && fr != null && DrawState.faceOn
        // v42: the preview uses the SAME computation as the real drawing (buildSteps): face pass + same simplify
        val simp = DrawState.mainSimplify(faceOk)
        val dps = DrawState.detail
        val sig = ((cap * 31 * 31 + (if (link) 31 else 0) + simp) * 31 + (if (faceOk) System.identityHashCode(fc) else 0)) * 31 + dps.fold(0) { a, d -> a * 17 + System.identityHashCode(d) }
        val currentSpeed = DrawState.speed
        val currentTurbo = DrawState.turbo
        val currentBatch = DrawState.batch
        val currentBatchMax = DrawState.batchMax
        val currentSkipBase = DrawState.skipBase
        val currentCanvasSkip = DrawState.canvasSkipOk
        val same = cl === cacheLayers &&
            cacheW == width && cacheH == height && cacheBrush == b && cacheSig == sig &&
            cacheSpeed == currentSpeed && cacheTurbo == currentTurbo &&
            cacheBatch == currentBatch && cacheBatchMax == currentBatchMax &&
            cacheSkipBase == currentSkipBase && cacheCanvasSkipOk == currentCanvasSkip
        if (same) return fillReady
        cacheSig = sig
        cacheLayers = cl
        cacheW = width
        cacheH = height
        cacheBrush = b
        cacheSpeed = currentSpeed
        cacheTurbo = currentTurbo
        cacheBatch = currentBatch
        cacheBatchMax = currentBatchMax
        cacheSkipBase = currentSkipBase
        cacheCanvasSkipOk = currentCanvasSkip
        fillReady = false
        val token = ++fillToken
        val f = DrawState.fit(width.toFloat(), height.toFloat())
        val fw = f.width()
        val fh = f.height()
        val fl = f.left
        val ft = f.top
        try {
            worker.execute {
                if (token != fillToken) return@execute
                try {
                    var fill = ColorFill.generate(cl, fw, fh, b, cap, link, simp)
                    var faceFill: List<List<List<PointF>>>? = null
                    if (faceOk && fc != null && fr != null) {
                        faceFill = ColorFill.generate(fc, fr.width() * fw, fr.height() * fh, b, cap, link, 1, ColorFill.faceMask(fc))
                        fill = fill.map { ColorFill.clipOutside(it, ColorFill.faceInner(fr)) }
                    }
                    val dFills = dps.map { ColorFill.detailFill(it, fw, fh, b) }
                    if (dps.isNotEmpty()) fill = ColorFill.clipMain(fill, dps.map { it.rect })
                    val paths = ArrayList<Path>(fill.size)
                    for (layer in fill) {
                        val p = Path()
                        for (st in layer) DrawState.appendStroke(p, st, fl, ft, fw, fh)
                        paths.add(p)
                    }
                    val fpaths = ArrayList<Path>()
                    val fcols = ArrayList<Int>()
                    var sec = ColorFill.estimateSeconds(fill, fw, fh, currentSpeed)
                    var nStrokes = ColorFill.countStrokes(fill)
                    if (faceFill != null && fc != null && fr != null) {
                        for ((i, layer) in faceFill.withIndex()) {
                            if (i >= fc.count) break
                            val p = Path()
                            for (st in layer) DrawState.appendStroke(p, st, fl + fr.left * fw, ft + fr.top * fh, fr.width() * fw, fr.height() * fh)
                            fpaths.add(p)
                            fcols.add(fc.colors[i])
                        }
                        sec += ColorFill.estimateSeconds(faceFill, fr.width() * fw, fr.height() * fh, currentSpeed)
                        nStrokes += ColorFill.countStrokes(faceFill)
                    }
 // detail passes (v49)
                    for (di in dps.indices) {
                        val pr = dps[di].rect
                        for ((i, layer) in dFills[di].withIndex()) {
                            if (i >= dps[di].cl.count) break
                            val p = Path()
                            for (st in layer) DrawState.appendStroke(p, st, fl + pr.left * fw, ft + pr.top * fh, pr.width() * fw, pr.height() * fh)
                            fpaths.add(p)
                            fcols.add(dps[di].cl.colors[i])
                        }
                        sec += ColorFill.estimateSeconds(dFills[di], pr.width() * fw, pr.height() * fh, currentSpeed)
                        nStrokes += ColorFill.countStrokes(dFills[di])
                    }
                    val txt = "$nStrokes " + L.t("çizgi", "strokes", "traits") +
                        " · " + ColorFill.formatTime(sec)
                    val fillCnt = cl.fillCount
                    post {
                        if (token != fillToken) return@post
                        layerPaths.clear()
                        layerPaths.addAll(paths)
                        facePaths.clear()
                        facePaths.addAll(fpaths)
                        faceColors.clear()
                        faceColors.addAll(fcols)
                        mainFillCount = fillCnt
                        infoText = txt
                        fillReady = true
                        invalidate()
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Exception) {
        }
        return false
    }

    private fun baseline(cy: Float) = cy - (textPaint.descent() + textPaint.ascent()) / 2f

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, fillPaint)

        val cl = DrawState.layers
        if (DrawState.colorMode && cl != null) {
            val f = DrawState.fit(w, h)
            if (mode == Mode.RESIZE || !ensureFill(cl)) {
                // Quick preview while resizing or while the fill is being prepared: color map
                canvas.drawBitmap(cl.preview, null, f, bmpPaint)
            } else {
                brushPaint.strokeWidth = max(1f, DrawState.brushPx)
                // Order is the same as the real drawing: main fill, face layers, main outline / highlight
                for (i in layerPaths.indices) {
                    if (i >= cl.count) break
                    if (i == mainFillCount) for (j in facePaths.indices) {
                        brushPaint.color = faceColors[j]
                        canvas.drawPath(facePaths[j], brushPaint)
                    }
                    brushPaint.color = cl.colors[i]
                    canvas.drawPath(layerPaths[i], brushPaint)
                }
                if (mainFillCount >= layerPaths.size) for (j in facePaths.indices) {
                    brushPaint.color = faceColors[j]
                    canvas.drawPath(facePaths[j], brushPaint)
                }
                if (infoText.isNotEmpty()) {
                    val tw = infoPaint.measureText(infoText)
                    canvas.drawRect(96f * d, h - 26f * d, 96f * d + tw + 12f * d, h - 4f * d, infoBg)
                    canvas.drawText(infoText, 102f * d, h - 11f * d, infoPaint)
                }
            }
        } else {
            canvas.drawPath(path, linePaint)
        }

        canvas.drawRect(borderPaint.strokeWidth / 2, borderPaint.strokeWidth / 2,
            w - borderPaint.strokeWidth / 2, h - borderPaint.strokeWidth / 2, borderPaint)

        canvas.drawRect(drawBtn, btnPaint)
        canvas.drawText(L.t("ÇİZ", "DRAW", "DESSINER"), drawBtn.centerX(), baseline(drawBtn.centerY()), textPaint)

        canvas.drawRect(closeBtn, btnPaint)
        canvas.drawText("✕", closeBtn.centerX(), baseline(closeBtn.centerY()), textPaint)

        canvas.drawRect(measureBtn, btnPaint)
        canvas.drawText(L.t("ÖLÇ", "MEASURE", "MESURER"), measureBtn.centerX(), baseline(measureBtn.centerY()), textPaint)

        // resize handle (diagonal lines)
        val r = handle
        canvas.drawLine(r.right - 8f * d, r.bottom - 24f * d, r.right - 24f * d, r.bottom - 8f * d, handlePaint)
        canvas.drawLine(r.right - 8f * d, r.bottom - 14f * d, r.right - 14f * d, r.bottom - 8f * d, handlePaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dX = e.rawX
                dY = e.rawY
                sX = lp.x
                sY = lp.y
                sW = lp.width
                sH = lp.height
                mode = when {
                    drawBtn.contains(e.x, e.y) -> Mode.DRAW
                    closeBtn.contains(e.x, e.y) -> Mode.CLOSE
                    measureBtn.contains(e.x, e.y) -> Mode.MEASURE
                    handle.contains(e.x, e.y) -> Mode.RESIZE
                    else -> Mode.MOVE
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (e.rawX - dX).toInt()
                val dy = (e.rawY - dY).toInt()
                when (mode) {
                    Mode.MOVE -> {
                        lp.x = sX + dx
                        lp.y = sY + dy
                        update()
                    }
                    Mode.RESIZE -> {
                        lp.width = max(minSize, sW + dx)
                        lp.height = max(minSize, sH + dy)
                        update()
                    }
                    else -> {}
                }
            }
            MotionEvent.ACTION_UP -> {
                val was = mode
                mode = Mode.NONE
                when (was) {
                    Mode.DRAW -> if (drawBtn.contains(e.x, e.y)) onStart()
                    Mode.CLOSE -> if (closeBtn.contains(e.x, e.y)) onCloseClick()
                    Mode.MEASURE -> if (measureBtn.contains(e.x, e.y)) onMeasure()
                    Mode.RESIZE -> invalidate()   // back to the real fill preview
                    else -> {}
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val was = mode
                mode = Mode.NONE
                if (was == Mode.RESIZE) invalidate()
            }
        }
        return true
    }
}
