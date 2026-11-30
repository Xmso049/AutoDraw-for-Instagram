package com.example.autodraw

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The service that both shows the floating box (overlay) for the drawing area and sends the touches.
 * Since it uses TYPE_ACCESSIBILITY_OVERLAY, the "display over other apps" permission isn't needed.
 */
class DrawService : AccessibilityService() {
    private val CALL_ALARM_HINTS = listOf("incallui", "dialer", "telecom", "deskclock", "clockpackage", "alarm", "com.android.phone")


    companion object {
        @Volatile
        var instance: DrawService? = null
    }

    /** A layer in color mode: color + strokes in screen coordinates. */
    private class ColorStep(val color: Int, val strokes: List<List<PointF>>, val special: Boolean = false, val fromFace: Boolean = false)

    /** A thin, non-touchable frame that shows the drawing area. */
    private class FrameView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
            color = 0xCC7C4DFF.toInt()
        }

        override fun onDraw(canvas: Canvas) {
            val i = p.strokeWidth / 2f
            canvas.drawRect(i, i, width - i, height - i, p)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val wm by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private var overlay: SelectionView? = null
    private var panel: View? = null
    private var frame: View? = null
    private var stopBtn: View? = null
    private var steps: List<ColorStep> = emptyList()
    private var frameRect = RectF()
    private var paletteSwatches: List<Swatch> = emptyList()
    private var lastShot = 0L
    private var pages: List<List<Swatch>> = emptyList()
    private var rowY = 0f
    private var rowD = 0f
    private var slots: List<Float> = emptyList()
    private var pitch = 0f

    @Volatile private var drawing = false
    /** Adaptive speed multiplier (1 = the set speed). Drops if layer verification finds missing lines, rises if clean. */
    @Volatile private var paceScale = 1f
    @Volatile private var curLayerIdx = -1
    @Volatile private var repickedIdx = -1   // the color pick for this layer has already been renewed once
    @Volatile private var chunkCancels = 0   // number of strokes cancelled since the last verification
    /** Number of pieces verified clean in a row: at 2, the speed is probed upward (to settle at the highest stable speed). */
    private var cleanStreak = 0
    /** The palette color actually picked in the last selection (the one found on the strip / the base circle). Verification looks at this, not the target color. -1 = unknown. */
    @Volatile private var pickedColor = -1
    private var lastDrawnRgb = -1
    /** Strict (center pixel) verification criterion. Turned off in v16, turned back on in v18: the v16 log and screenshot showed that most of the rows caught by the strict criterion were really rows that were not drawn (thin horizontal gaps). */
    private val STRICT_VERIFY = true

    /**
     * Online A/B (v19): in the first two layers, strokes are sent in turn with 4 variants, and how many rows the strict verification
     * finds missing in each variant is logged on the "AB" line. Goal: to see whether the reason a single row isn't drawn at all is
     * the gesture size (V1), the gap between lines (V2), or neither (all similar).
     * It only extends the time a little (~20-30 s); it doesn't spoil the drawing. Set AB_TEST = false when done.
     */
    private val AB_TEST = false
    private val TAIL_EXT = 3f
    private val SPLIT_PX = 60f
    private val pieceOwner = java.util.IdentityHashMap<List<PointF>, List<PointF>>()
    private val RETRACE_PX = 0f   // v25: off. The v24 experiment raised the missing rate from 3.4% to 32%

    /** v20 diagnostic: send info for each line (which gesture, which position, time offset within the gesture...). Doesn't change behavior. */
    private class SMeta(val gid: Int, val idx: Int, val n: Int, val off: Long, val dur: Long, val len: Int,
                        val pts: Int, val idle: Long, val cap: Int, val pause: Long, val layer: Int)
    private val smeta = java.util.IdentityHashMap<List<PointF>, SMeta>()
    private val gLag = HashMap<Int, Long>()
    private var abCounter = 0
    private val abTag = java.util.IdentityHashMap<List<PointF>, Int>()
    /** Dropping the speed floor below this value caused errors (a lower bound learned from past attempts). */
    private var floorMin = 0.45f
    private var banner: View? = null
    private var bannerRm: Runnable? = null
    /** The last verification image of the previous layer: reused as the "before" image of the next layer (a palette change doesn't affect the canvas). */
    private var carryShot: Bitmap? = null
    /** The tempo (group size / wait) is kept for the whole session; it is only reset on a new session. */
    @Volatile private var paceWarmed = false
    @Volatile private var preparing = false
    @Volatile private var cancelled = false
    /** v43: pause. The current gesture finishes; the next one waits until resumed. */
    @Volatile private var paused = false
    private var pauseBtn: TextView? = null
    private var audioModeListener: Any? = null

    override fun onServiceConnected() {
        L.init(this)
        DrawLog.init(this)
        DrawState.batchMax = try {
            min(20, GestureDescription.getMaxStrokeCount())
        } catch (_: Throwable) {
            10
        }
        try {
            @Suppress("DEPRECATION")
            val hz = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.refreshRate
            if (hz >= 30f) DrawTiming.frameMs = 1000f / hz
        } catch (_: Throwable) {
        }
        instance = this
        registerCallWatch()
        DrawLog.log("SERVICE CONNECTED batchMax=${DrawState.batchMax} frameMs=${DrawTiming.frameMs}")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        unregisterCallWatch()
        cancelled = true
        drawing = false
        removeStopButton()
        removeBanner()
        handler.removeCallbacksAndMessages(null)
        removePanel()
        removeFrame()
        closeOverlay()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // v43: if a call / alarm screen comes to the front during drawing, pause automatically (so touches don't go to the wrong app)
        if (event == null || !drawing || paused) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.lowercase() ?: return
        if (pkg == packageName) return
        val hit = CALL_ALARM_HINTS.any { pkg.contains(it) }
        if (hit) {
            DrawLog.log("AUTO PAUSE window pkg=$pkg")
            setPaused(true, true)
        }
    }

    private fun registerCallWatch() {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val l = android.media.AudioManager.OnModeChangedListener { mode ->
                if (drawing && !paused && (mode == android.media.AudioManager.MODE_RINGTONE || mode == android.media.AudioManager.MODE_IN_CALL)) {
                    DrawLog.log("AUTO PAUSE audio mode=$mode")
                    setPaused(true, true)
                }
            }
            am.addOnModeChangedListener(mainExecutor, l)
            audioModeListener = l
        } catch (_: Throwable) {
        }
    }

    private fun unregisterCallWatch() {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            val l = audioModeListener as? android.media.AudioManager.OnModeChangedListener ?: return
            (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).removeOnModeChangedListener(l)
        } catch (_: Throwable) {
        }
        audioModeListener = null
    }

    /** Pause / resume. [auto]: automatic on call/alarm; resuming is always by user touch. */
    private fun setPaused(p: Boolean, auto: Boolean = false) {
        if (paused == p) return
        paused = p
        DrawLog.log(if (p) "PAUSED auto=$auto" else "RESUMED")
        handler.post {
            pauseBtn?.text = if (p) L.t("Devam", "Resume", "Reprendre") else L.t("Duraklat", "Pause", "Pause")
            pauseBtn?.background = rounded(if (p) 0xE62E7D32.toInt() else 0xE6444455.toInt(), 18)
            if (p) showBanner(
                if (auto) L.t("Arama/alarm algılandı, duraklatıldı. Hazır olunca 'Devam'a dokun", "Call/alarm detected, paused. Tap Resume when ready", "Appel/alarme détecté, en pause. Touchez Reprendre")
                else L.t("Duraklatıldı", "Paused", "En pause"),
                if (auto) 4000 else 1500
            )
        }
    }

    override fun onInterrupt() {
        cancelled = true
    }

    /** During drawing, the volume-down key = stop (while the color panel is open = finish). */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (drawing && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                cancelled = true
                if (panel != null) handler.post { finishColor(true) }
            }
            return true
        }
        return false
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    /** Clips the line at the screen bounds: drops points outside, splits the line where it goes in and out (doesn't clamp to the edge). */
    private fun clipStroke(pts: List<PointF>, maxX: Float, maxY: Float): List<List<PointF>> {
        fun inside(p: PointF) = p.x >= 0f && p.x <= maxX && p.y >= 0f && p.y <= maxY
        if (pts.all { inside(it) }) return listOf(pts)
        val out = ArrayList<List<PointF>>()
        var cur = ArrayList<PointF>()
        for (p in pts) {
            if (inside(p)) {
                cur.add(p)
            } else if (cur.isNotEmpty()) {
                out.add(cur)
                cur = ArrayList()
            }
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    private fun screenSize(): Point {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            return Point(b.width(), b.height())
        }
        val p = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(p)
        return p
    }

    fun showOverlay() {
        if (overlay != null) return
        val scr = screenSize()
        val w = (scr.x * 0.7f).toInt()
        val h = (w / DrawState.aspect).toInt().coerceIn(300, (scr.y * 0.7f).toInt())
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (scr.x - w) / 2
        lp.y = (scr.y - h) / 2

        val v = SelectionView(
            this, lp,
            update = {
                overlay?.let {
                    try { wm.updateViewLayout(it, lp) } catch (_: Exception) {}
                }
            },
            onStart = { handler.post { startDrawing() } },
            onCloseClick = { handler.post { closeOverlay() } },
            onMeasure = { handler.post { calibrateBrush() } }
        )
        overlay = v
        wm.addView(v, lp)
        showStopButton()
    }

    fun refreshOverlay() {
        overlay?.refresh()
    }

    fun closeOverlay() {
        removeStopButton()
        overlay?.release()
        overlay?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        overlay = null
    }

    private fun detach() {
        overlay?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
    }

    private fun attach() {
        if (instance !== this) return
        val v = overlay ?: return
        try { wm.addView(v, v.lp) } catch (_: Exception) {}
        showStopButton()
    }

    private fun startDrawing() {
        if (drawing || preparing) return
        if (DrawState.colorMode) startColor() else startLines()
    }

    // ---------- Lines / Shading / Mixed ----------

    private fun startLines() {
        val v = overlay ?: return
        val strokes = DrawState.strokes
        if (strokes.isEmpty()) return
        DrawLog.log("START lines strokes=${strokes.size} | " + DrawLog.settings())
        paceScale = 1f
        repickedIdx = -1
        DrawTiming.floorScale = 1f
        floorMin = 0.45f
        paceWarmed = false
        cleanStreak = 0
        if (!DrawState.brushMeasured) {
            DrawLog.log("WARN brush not measured (assumed ${DrawState.brushPx}px)")
            say(
                "Fırça ölçülmedi: MEASURE ile ölçersen çizim çok daha doğru çıkar",
                "Brush not measured: use MEASURE for a much more accurate drawing",
                "Pinceau non mesuré : utilisez MEASURE pour un dessin plus précis"
            )
        }

        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val fit = DrawState.fit(v.width.toFloat(), v.height.toFloat())
        val scr = screenSize()
        val maxX = scr.x - 1f
        val maxY = scr.y - 1f

        // Points that spill off the screen are NOT clamped to the edge (it distorts the shape); the line is cut at the screen bounds.
        val screenStrokes = strokes.flatMap { s ->
            clipStroke(
                s.map { PointF(loc[0] + fit.left + it.x * fit.width(), loc[1] + fit.top + it.y * fit.height()) },
                maxX, maxY
            )
        }

        // Remove the box so touches go to the app underneath
        detach()
        drawing = true
        cancelled = false
        Toast.makeText(
            this,
            L.t("Çizim başlıyor… Durdurmak için ses kısma tuşu", "Drawing… press volume down to stop", "Dessin en cours… appuyez sur volume bas pour arrêter"),
            Toast.LENGTH_LONG
        ).show()
        handler.postDelayed({
            drawStrokes(screenStrokes) { done -> finish(done, screenStrokes.size) }
        }, 700)
    }

    private fun finish(done: Int, total: Int) {
        removeStopButton()
        val wasCancelled = cancelled
        drawing = false
        cancelled = false
        val msg = if (wasCancelled) L.t("Durduruldu ($done/$total)", "Stopped ($done/$total)", "Arrêté ($done/$total)")
        else L.t("Bitti ($done/$total)", "Done ($done/$total)", "Terminé ($done/$total)")
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        attach()
    }

    /**
     * Sends strokes in groups: many strokes in a single gesture (GestureDescription), each
     * starting right after the previous one finishes. This removes the per-stroke send/callback delay.
     * If a group is cancelled it is retried once (redrawing the same place is harmless), otherwise it is skipped.
     * When finished (or stopped), onEnd(number of completed strokes) is called.
     */
    /** Stage 1 diagnostic: screen coordinates of the strokes sent (x0,y0>x1,y1/length~pointCount). Doesn't change behavior. */
    private fun strokeDesc(sent: List<List<PointF>>): String {
        val sb = StringBuilder()
        for (p in sent) {
            if (p.isEmpty()) continue
            var len = 0f
            for (k in 1 until p.size) len += hypot(p[k].x - p[k - 1].x, p[k].y - p[k - 1].y)
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(p[0].x.toInt()).append(',').append(p[0].y.toInt())
            if (p.size > 1) sb.append('>').append(p[p.size - 1].x.toInt()).append(',').append(p[p.size - 1].y.toInt())
            sb.append('/').append(len.toInt())
            if (p.size > 2) sb.append('~').append(p.size)
        }
        return sb.toString()
    }

    /** Stage 1 diagnostic: of the strokes in a completed gesture, how many are new places and how many are places the same layer already painted. */
    private fun overlapLog(gid: Int, sent: List<List<PointF>>) {
        if (!DrawDiag.ready) return
        var tn = 0
        var ts = 0
        var to = 0
        val hv = StringBuilder()
        for ((qi, p) in sent.withIndex()) {
            val r = DrawDiag.mark(curLayerIdx, p, DrawState.brushPx)
            tn += r[0]
            ts += r[1]
            to += r[2]
            val tot = r[0] + r[1] + r[2]
            if (tot > 0 && r[1] * 100 >= tot * 30) {
                hv.append(" #").append(qi).append('=').append(r[1] * 100 / tot).append("%@").append(DrawDiag.coords(listOf(p), 1))
            }
        }
        DrawLog.log("G$gid OVERLAP new=$tn self=$ts other=$to" + (if (hv.isNotEmpty()) " heavy:$hv" else ""))
    }

    private fun btnRect(): String {
        val v = stopBtn ?: return "none"
        return try {
            val l = IntArray(2)
            v.getLocationOnScreen(l)
            "${l[0]},${l[1]}+${v.width}x${v.height}"
        } catch (_: Throwable) {
            "?"
        }
    }

    private fun drawNext(list: List<List<PointF>>, i: Int, fails: Int, onEnd: (Int) -> Unit) {
        if (cancelled || i >= list.size || fails >= 5) {
            onEnd(i)
            return
        }
        if (paused) {   // v43: paused; wait until resumed or stopped
            handler.postDelayed({ drawNext(list, i, fails, onEnd) }, 250)
            return
        }
        val variant = if (AB_TEST && curLayerIdx in 0..1) (abCounter++ % 4) else 0
        val maxN0 = paceCap.coerceIn(1, DrawState.strokesPerGesture())
        val maxN = if (variant == 1 || variant == 3) min(4, maxN0) else maxN0
        val gapMul = if (variant >= 2) 2 else 1
        val speed = DrawState.speed * paceScale
        val builder = GestureDescription.Builder()
        var t = 0L
        var n = 0
        var added = 0
        val sent = ArrayList<List<PointF>>()
        val mSrc = ArrayList<List<PointF>>()
        val mOff = ArrayList<Long>()
        val mDur = ArrayList<Long>()
        val mLen = ArrayList<Int>()
        val mPts = ArrayList<Int>()
        while (i + n < list.size && added < maxN) {
            val pts = PathSimplify.rdp(list[i + n], DrawTiming.SIMPLIFY_TOL)
            if (pts.isEmpty()) {
                n++
                continue
            }
            val dur = DrawTiming.duration(pts, 1f, 1f, speed)
            if (added > 0 && t + dur > 30000L) break
            val path = Path()
            path.moveTo(pts[0].x, pts[0].y)
            var len = 0f
            for (k in 1 until pts.size) {
                path.lineTo(pts[k].x, pts[k].y)
                len += hypot(pts[k].x - pts[k - 1].x, pts[k].y - pts[k - 1].y)
            }
            if (len < 1f) path.lineTo(pts[0].x + 0.6f, pts[0].y)   // nokta
            // v21: the v20 log + screenshot showed the line ENDS stay incomplete (on the white layer ink is 97-99% at the start,
            // ~45-50% in the last 3-9 px). The line end is extended by TAIL_EXT px; the size of the deviation is tracked from the MISS table in the log.
            if (TAIL_EXT > 0f && len >= 6f && pts.size >= 2) {
                val pa = pts[pts.size - 2]; val pb = pts[pts.size - 1]
                val dd = hypot(pb.x - pa.x, pb.y - pa.y)
                if (dd > 0.5f) path.lineTo(pb.x + (pb.x - pa.x) / dd * TAIL_EXT, pb.y + (pb.y - pa.y) / dd * TAIL_EXT)
            }
            // v24: end RETRACE. v23 screenshot: on the white layer ink is 97% at the start of a line, 55-70% in the last ~14 px (a 3 px extension
            // made no difference). From the line end, the path is walked back RETRACE_PX along the same route: even if the system / Instagram doesn't
            // draw the last part of the path, that part is already painted; no spill outside the shape. The duration is increased in proportion to the path length.
            var durX = dur
            if (RETRACE_PX > 0f && len >= 8f && pts.size >= 2) {
                val pa = pts[pts.size - 2]; val pb = pts[pts.size - 1]
                val dd = hypot(pb.x - pa.x, pb.y - pa.y)
                if (dd > 2f) {
                    val back = min(RETRACE_PX, dd * 0.9f)
                    path.lineTo(pb.x - (pb.x - pa.x) / dd * back, pb.y - (pb.y - pa.y) / dd * back)
                    durX = dur + (dur * (back + TAIL_EXT) / max(len, 1f)).toLong() + 1L
                }
            }
            builder.addStroke(GestureDescription.StrokeDescription(path, t, durX))
            sent.add(pts)
            mSrc.add(pieceOwner[list[i + n]] ?: list[i + n]); mOff.add(t); mDur.add(dur); mLen.add(len.toInt()); mPts.add(pts.size)
            if (AB_TEST) abTag[list[i + n]] = variant
            t += durX + DrawTiming.gapMs() * gapMul
            n++
            added++
        }
        if (added == 0) {
            drawNext(list, i + n, fails, onEnd)
            return
        }
        val next = i + n
        val t0 = SystemClock.uptimeMillis()
        val planned = t
        val gid = DrawLog.nextId()
        var pcount = 0
        for (q in i until next) pcount += list[q].size
        val ss = DrawLog.st
        val idle = if (ss.lastDone > 0L) t0 - ss.lastDone else -1L
        if (idle > 0L) ss.idleSum += idle
        DrawLog.log("G$gid SEND i=$i n=$added pts=$pcount planned=${planned}ms idle=${idle}ms pause=$pacePause cap=$paceCap fails=$fails" + (if (gid % 10 == 1) " | " + DrawLog.state() else ""))
        DrawLog.log("G$gid STROKES L${curLayerIdx + 1} i=$i " + strokeDesc(sent))
        for (q in mSrc.indices) smeta[mSrc[q]] = SMeta(gid, q, mSrc.size, mOff[q], mDur[q], mLen[q], mPts[q], idle, paceCap, pacePause, curLayerIdx + 1)
        val ok = try {
            dispatchGesture(builder.build(), object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    // How late did the system keep up with the plan? If late, slow down; if comfortable, speed up again.
                    val lagMs = SystemClock.uptimeMillis() - t0 - planned
                    DrawLog.log("G$gid DONE lag=${lagMs}ms total=${SystemClock.uptimeMillis() - t0}ms")
                    gLag[gid] = lagMs
                    overlapLog(gid, sent)
                    ss.gestures++
                    ss.lagSum += lagMs
                    ss.plannedSum += planned
                    if (lagMs > ss.lagMax) ss.lagMax = lagMs
                    ss.lastDone = SystemClock.uptimeMillis()
                    adaptPace(lagMs, false)
                    handler.postDelayed({ drawNext(list, next, 0, onEnd) }, pacePause)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gLag[gid] = -2L
                    DrawLog.log("G$gid CANCELLED after ${SystemClock.uptimeMillis() - t0}ms (planned=${planned}ms)")
                    ss.cancelled++
                    ss.lastDone = 0L
                    adaptPace(0L, true)
                    handler.postDelayed({ drawNext(list, if (fails < 3) i else next, fails + 1, onEnd) }, max(200L, pacePause))
                }
            }, null)
        } catch (e: Exception) {
            DrawLog.log("G$gid ERR dispatch exception: $e")
            false
        }
        if (!ok) {
            DrawLog.log("G$gid ERR dispatchGesture refused/false i=$i n=$added")
            ss.refused++
            onEnd(i)
        }
    }

    /** Draws the strokes in order (with batched gestures). When finished, onEnd(number of completed strokes) is called. */
    private fun drawStrokes(list: List<List<PointF>>, onEnd: (Int) -> Unit) {
        showStopButton()
        if (!paceWarmed) {
            pacePause = DrawTiming.batchPauseMs()
            // Turbo 2/3: start with small groups, climb up to batchMax if the system is comfortable
            paceCap = if (DrawState.turbo >= 2) min(8, DrawState.strokesPerGesture()) else DrawState.strokesPerGesture()
            paceWarmed = true
        }
        DrawLog.log(
            "SESSION strokes=${list.size} turbo=${DrawState.turbo} speed=${DrawState.speed} batch=${DrawState.batch} " +
                "batchMax=${DrawState.batchMax} perGesture=${DrawState.strokesPerGesture()} color=${DrawState.colorMode} " +
                "simplify=${DrawState.simplify} brush=${DrawState.brushPx} | ${DrawLog.state()}"
        )
        DrawLog.sessionStart(list.size)
        val sp = splitLong(list)
        val pl = sp.first
        val ends = sp.second
        drawNext(pl, 0, 0) { donePieces ->
            var done = 0
            while (done < ends.size && ends[done] <= donePieces) done++
            DrawLog.sessionEnd(done, list.size)
            onEnd(done)
        }
    }

    /**
     * v26: Splits long straight rows into ~SPLIT_PX pieces (only while drawing; verification uses the original lines).
     * Why: v23 screenshot + log: ink is 97% at the end of 26-50 px rows, but 40-50% in the last ~20 px of 130+ px rows.
     * The longer the line, the more of its end is missing. Returns: (pieces, the index after the last piece of each original line).
     */
    private fun splitLong(list: List<List<PointF>>): Pair<List<List<PointF>>, IntArray> {
        val out = ArrayList<List<PointF>>(list.size + list.size / 4)
        val ends = IntArray(list.size)
        pieceOwner.clear()
        for ((idx, p) in list.withIndex()) {
            if (SPLIT_PX > 0f && p.size == 2) {
                val dx = p[1].x - p[0].x
                val dy = p[1].y - p[0].y
                val len = hypot(dx, dy)
                if (len > SPLIT_PX * 1.25f && kotlin.math.abs(dy) <= 1.5f) {
                    val k = kotlin.math.ceil((len / SPLIT_PX).toDouble()).toInt()
                    val ux = dx / len
                    val uy = dy / len
                    for (j in 0 until k) {
                        val a = PointF(p[0].x + dx * j / k, p[0].y + dy * j / k)
                        var bx = p[0].x + dx * (j + 1) / k
                        var by = p[0].y + dy * (j + 1) / k
                        if (j < k - 1) { bx += ux; by += uy }   // pieces overlap by 1 px
                        val piece = listOf(a, PointF(bx, by))
                        pieceOwner[piece] = p
                        out.add(piece)
                    }
                    ends[idx] = out.size
                    continue
                }
            }
            out.add(p)
            ends[idx] = out.size
        }
        return Pair(out, ends)
    }

    // ---------- Uyarlanabilir tempo ----------
    // Same image, same speed: the stroke count / durations don't change. Only the wait between groups and the group size
    // adjust themselves according to the system's actual response (callback delay, cancellations, heat).

    @Volatile private var pacePause = 0L
    @Volatile private var paceCap = 10

    private fun thermalLevel(): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        return try {
            val st = (getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            if (st >= PowerManager.THERMAL_STATUS_SEVERE) 2 else if (st >= PowerManager.THERMAL_STATUS_MODERATE) 1 else 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun adaptPace(lag: Long, cancelled: Boolean) {
        val base = DrawState.strokesPerGesture()
        val minPause = if (DrawState.turbo >= 2) 5L else 0L   // turbo 2/3: at least 5 ms, others 0
        val th = thermalLevel()
        if (cancelled) {
            chunkCancels++
            // In the log most cancellations come within a few ms: not load, but the touch being cut off. Slow down with a small step;
            // previously the wait doubled and got stuck at 300 ms, dropping only 5 ms per success (recovery took minutes).
            pacePause = min(120L, max(pacePause + 20L, 40L))
            paceCap = max(3, paceCap * 2 / 3)
        } else if (lag > 400L || th >= 2) {
            pacePause = min(300L, max(pacePause * 2, 40L))
            paceCap = max(2, paceCap - 2)
        } else if (lag < 220L && th == 0) {
            // On success recover fast: halve the wait, group size +2
            pacePause = if (pacePause <= minPause + 2L) minPause else max(minPause, pacePause / 2)
            paceCap = min(base, paceCap + 2)
        }
    }

    // ---------- Renkli ----------

    private fun startColor() {
        val v = overlay ?: return
        val cl = DrawState.layers ?: return
        DrawLog.log("START color layers=${cl.count} (outline=${cl.outline != null}) | " + DrawLog.settings())
        paceScale = 1f
        repickedIdx = -1
        DrawTiming.floorScale = 1f
        floorMin = 0.45f
        DrawState.canvasSkipOk = true
        paceWarmed = false
        cleanStreak = 0
        carryShot?.recycle()
        carryShot = null
        if (!DrawState.brushMeasured) {
            DrawLog.log("WARN brush not measured (assumed ${DrawState.brushPx}px)")
            say(
                "Fırça ölçülmedi: MEASURE ile ölçersen çizim çok daha doğru çıkar",
                "Brush not measured: use MEASURE for a much more accurate drawing",
                "Pinceau non mesuré : utilisez MEASURE pour un dessin plus précis"
            )
        }

        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val fit = DrawState.fit(v.width.toFloat(), v.height.toFloat())
        val ox = loc[0] + fit.left
        val oy = loc[1] + fit.top
        val fw = fit.width()
        val fh = fit.height()
        frameRect = RectF(ox, oy, ox + fw, oy + fh)
        DrawDiag.begin(frameRect)

        if (DrawState.autoPick && Build.VERSION.SDK_INT >= 30) {
            // Remove the box (so the palette looks clean in the screenshot), then scan the palette
            detach()
            drawing = true
            cancelled = false
            Toast.makeText(
                this,
                L.t("Palet taranıyor… (Durdurmak için ses kısma tuşu)", "Scanning palette… (volume down stops)", "Analyse de la palette… (volume bas pour arrêter)"),
                Toast.LENGTH_SHORT
            ).show()
            handler.postDelayed({ scanThenDraw(cl, ox, oy, fw, fh) }, 600)
            return
        }
        startManual(cl, ox, oy, fw, fh)
    }

    /** Layer -> strokes in screen coordinates. [colorOf] gives the color of each layer. */
    private fun buildSteps(
        cl: ColorLayers, ox: Float, oy: Float, fw: Float, fh: Float, maxX: Float, maxY: Float,
        face: ColorLayers? = DrawState.faceLayers,
        detail: List<DetailPass> = DrawState.detail
    ): List<ColorStep> {
        val tG = System.nanoTime()
        val fill = ColorFill.generate(
            cl, fw, fh, DrawState.brushPx,
            ColorFill.strokeCap(DrawState.brushPx), ColorFill.linkRows(), DrawState.mainSimplify(face != null && DrawState.faceRect != null)
        )
        DrawLog.log("BUILDSTEPS generate ${DrawLog.ms(tG)}ms box=${fw.toInt()}x${fh.toInt()} brush=${DrawState.brushPx} strokes=${ColorFill.countStrokes(fill)} est=${ColorFill.estimateSeconds(fill, fw, fh, DrawState.speed)}s")
        val list = ArrayList<ColorStep>()
        val fr: RectF? = if (face != null) DrawState.faceRect else null
        for (k in 0 until cl.count) {
            if (k >= fill.size || fill[k].isEmpty()) continue
            // v38: main strokes inside the face region are dropped (the face second pass redraws it)
            var src = if (fr != null) ColorFill.clipOutside(fill[k], ColorFill.faceInner(fr)) else fill[k]
            for (d in detail) src = ColorFill.clipOutside(src, ColorFill.faceInner(d.rect))
            if (src.isEmpty()) continue
            DrawLog.log("  STEP layer=$k color=#%06X strokes=${src.size}".format(cl.colors[k] and 0xFFFFFF))
            val scrStrokes = src.flatMap { st ->
                clipStroke(st.map { PointF(ox + it.x * fw, oy + it.y * fh) }, maxX, maxY)
            }
            list.add(ColorStep(cl.colors[k], scrStrokes, k >= cl.fillCount))
        }
        fun addPass(face: ColorLayers, fr: RectF, simp: Int, tag: String) {
            try {
                val tF = System.nanoTime()
                val rw = fr.width()
                val rh = fr.height()
                val faceFill = ColorFill.generate(
                    face, rw * fw, rh * fh, DrawState.brushPx,
                    ColorFill.strokeCap(DrawState.brushPx), ColorFill.linkRows(), simp, ColorFill.faceMask(face)
                )
                val faceSteps = ArrayList<ColorStep>()
                for (k in 0 until face.count) {
                    if (k >= faceFill.size || faceFill[k].isEmpty()) continue
                    DrawLog.log("  $tag STEP layer=$k color=#%06X strokes=${faceFill[k].size}".format(face.colors[k] and 0xFFFFFF))
                    val scr = faceFill[k].flatMap { st ->
                        clipStroke(st.map { PointF(ox + (fr.left + it.x * rw) * fw, oy + (fr.top + it.y * rh) * fh) }, maxX, maxY)
                    }
                    faceSteps.add(ColorStep(face.colors[k], scr, k >= face.fillCount))
                }
                // Face layers go after the main fill, before the main outline / highlight
                var at = list.indexOfFirst { it.special }
                if (at < 0) at = list.size
                // v44: a face layer whose colour is very close to a main fill layer is placed right behind it (mergeSteps reduces it to a single colour pick:
                // every colour pick costs ~3.8 s). There are no main strokes in the face region (clipped); order only matters in the ring margin.
                val rest = ArrayList<ColorStep>()
                for (fs in faceSteps) {
                    var bi = -1
                    var bd = 150f
                    for (j in 0 until at) {
                        val m = list[j]
                        if (m.special || m.fromFace) continue
                        val dd = ColorQuant.colorDist2(m.color and 0xFFFFFF, fs.color and 0xFFFFFF)
                        if (dd < bd) { bd = dd; bi = j }
                    }
                    if (bi >= 0 && !fs.special) {
                        var pos = bi + 1
                        while (pos < at && list[pos].fromFace) pos++   // those attached to the same layer keep their order
                        list.add(pos, ColorStep(fs.color, fs.strokes, false, true)); at++
                    } else rest.add(fs)
                }
                list.addAll(at, rest)
                DrawLog.log("$tag steps=${faceSteps.size} strokes=${ColorFill.countStrokes(faceFill)} ${DrawLog.ms(tF)}ms rect=%.3f,%.3f,%.3f,%.3f".format(fr.left, fr.top, fr.right, fr.bottom))
            } catch (e: Throwable) {
                DrawLog.log("ERR $tag steps: " + android.util.Log.getStackTraceString(e))
            }
        }
        if (face != null && fr != null) addPass(face, fr, 1, "FACE")
        for (d in detail) addPass(d.cl, d.rect, DrawState.DETAIL_SIMPLIFY, "DETAIL")
        return list
    }

    /**
     * Merges consecutive fill layers that are very close to each other (falling on the same palette circle, small Lab difference) into one layer:
     * each color pick takes 3-4 s, and these two layers were being drawn with the same color anyway. The outline / highlight layer
     * always stays separate (it must be drawn on top).
     */
    private fun mergeSteps(list: List<ColorStep>, swatches: List<Swatch>): List<ColorStep> {
        if (list.size < 3 || swatches.isEmpty()) return list
        val shade = DrawState.shadePick
        fun base(c: Int): Swatch? = if (shade) PaletteScanner.nearestBase(swatches, c) else PaletteScanner.nearest(swatches, c)
        val out = ArrayList<ColorStep>()
        for (st in list) {
            val prev = out.lastOrNull()
            if (prev != null && !prev.special && !st.special &&
                ColorQuant.colorDist2(prev.color and 0xFFFFFF, st.color and 0xFFFFFF) < 150f &&
                base(prev.color) === base(st.color)
            ) {
                val keepColor = if (st.strokes.size > prev.strokes.size) st.color else prev.color
                out[out.size - 1] = ColorStep(keepColor, prev.strokes + st.strokes, false)
                DrawLog.log("MERGE steps #%06X + #%06X -> #%06X (same palette colour, saves one colour pick)".format(prev.color and 0xFFFFFF, st.color and 0xFFFFFF, keepColor and 0xFFFFFF))
            } else {
                out.add(st)
            }
        }
        return out
    }

    /** The old behavior: stops before each layer, the user picks the color. The calculation is done in the background. */
    private fun startManual(cl: ColorLayers, ox: Float, oy: Float, fw: Float, fh: Float) {
        val scr = screenSize()
        val maxX = scr.x - 1f
        val maxY = scr.y - 1f
        preparing = true
        Thread {
            var list: List<ColorStep> = emptyList()
            try {
                list = buildSteps(cl, ox, oy, fw, fh, maxX, maxY)
            } catch (_: Throwable) {
            }
            handler.post {
                if (instance !== this) return@post
                preparing = false
                if (list.isEmpty()) {
                    Toast.makeText(this, L.t("Çizilecek bir şey yok", "Nothing to draw", "Rien à dessiner"), Toast.LENGTH_SHORT).show()
                    if (drawing) {
                        drawing = false
                        attach()
                    }
                } else {
                    steps = list
                    // Remove the box so touches go to the app underneath; in its place a thin non-touchable frame
                    detach()
                    drawing = true
                    cancelled = false
                    showFrame()
                    showPanel(0)
                }
            }
        }.start()
    }

    // ---------- Otomatik palet ----------

    /** Takes a screenshot (API 30+). Returns null if it fails. The callback is on the main thread. */
    @android.annotation.SuppressLint("NewApi")
    private fun grab(cb: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            cb(null)
            return
        }
        lastShot = SystemClock.uptimeMillis()
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    var out: Bitmap? = null
                    try {
                        val hb = screenshot.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                        val raw = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        out = toSrgb(raw)
                        hw?.recycle()
                        hb.close()
                    } catch (_: Exception) {
                    }
                    cb(out)
                }

                override fun onFailure(errorCode: Int) {
                    cb(null)
                }
            })
        } catch (_: Exception) {
            cb(null)
        }
    }

    /** If the screenshot is in a wide color gamut (Display P3 etc.), converts it to sRGB: so color matching is always in the same space. */
    private fun toSrgb(b: Bitmap?): Bitmap? {
        if (b == null) return null
        return try {
            val cs = b.colorSpace
            if (cs == null || cs == android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)) {
                b
            } else {
                val o = Bitmap.createBitmap(
                    b.width, b.height, Bitmap.Config.ARGB_8888, false,
                    android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                )
                Canvas(o).drawBitmap(b, 0f, 0f, null)
                b.recycle()
                o
            }
        } catch (_: Throwable) {
            b
        }
    }

    private val dens get() = resources.displayMetrics.density

    /** Leaves at least ~1.1 s between screenshots and runs [block]. */
    private fun afterShotGap(block: () -> Unit) {
        val wait = max(0L, 1100L - (SystemClock.uptimeMillis() - lastShot))
        handler.postDelayed({ block() }, wait)
    }

    // ---------- Brush measurement ----------

    private fun say(tr: String, en: String, fr: String? = null) {
        showBanner(L.t(tr, en, fr), 3500L)
    }

    /** Our own overlay instead of a Toast: Toasts weren't visible on Instagram's draw screen. */
    private fun showBanner(text: String, ms: Long, bg: Int = 0xF0202026.toInt()) {
        removeBanner()
        val scr = screenSize()
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(bg, 22)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            maxWidth = scr.x - dp(40)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.y = dp(96)
        try {
            wm.addView(tv, lp)
            banner = tv
            val rm = Runnable { removeBanner() }
            bannerRm = rm
            handler.postDelayed(rm, ms)
        } catch (_: Exception) {}
    }

    private fun removeBanner() {
        bannerRm?.let { handler.removeCallbacks(it) }
        bannerRm = null
        banner?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        banner = null
    }

    /**
     * Measures the brush thickness: draws a short horizontal test line in the middle of the box, compares the screenshots before and after
     * drawing, finds the line thickness (screen pixels) and writes it to DrawState.brushPx.
     * Works on Instagram's draw screen, with an opaque pen and a color different from the background.
     */
    private fun calibrateBrush() {
        val v = overlay
        if (v == null || drawing || preparing) return
        if (Build.VERSION.SDK_INT < 30) {
            say("Ölçüm için Android 11 veya üstü gerekir", "Measuring needs Android 11 or newer", "La mesure nécessite Android 11 ou plus récent")
            return
        }
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val cx = loc[0] + v.width / 2f
        val cy = loc[1] + v.height / 2f
        detach()
        handler.postDelayed({
            grab { before ->
                if (before == null) {
                    attach()
                    say("Ekran görüntüsü alınamadı", "Could not take a screenshot", "Impossible de faire une capture d'écran")
                    return@grab
                }
                afterShotGap {
                    val path = Path()
                    path.moveTo(cx - 140f, cy)
                    path.lineTo(cx + 140f, cy)
                    val g = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, 500))
                        .build()
                    val ok = try {
                        dispatchGesture(g, object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                handler.postDelayed({
                                    afterShotGap {
                                        grab { after -> finishCalibration(before, after, cx.toInt(), cy.toInt()) }
                                    }
                                }, 350)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                before.recycle()
                                attach()
                                say("Test çizgisi çizilemedi", "Test line could not be drawn", "Impossible de tracer le trait de test")
                            }
                        }, null)
                    } catch (_: Exception) {
                        false
                    }
                    if (!ok) {
                        before.recycle()
                        attach()
                    }
                }
            }
        }, 450)
    }

    private fun finishCalibration(before: Bitmap, after: Bitmap?, cx: Int, cy: Int) {
        attach()
        val px = if (after == null) 0f else measureStroke(before, after, cx, cy)
        before.recycle()
        after?.recycle()
        if (px < 1f) {
            say(
                "Çizgi görünmedi. Instagram'ın çizim ekranında olduğundan, opak bir kalem ve zeminden farklı bir renk seçtiğinden emin ol",
                "No line detected. Make sure you're on Instagram's draw screen with an opaque pen and a color different from the background",
                "Aucun trait détecté. Vérifiez que vous êtes sur l'écran de dessin d'Instagram, avec un stylo opaque et une couleur différente du fond"
            )
            return
        }
        val r = Math.round(px.coerceIn(2f, 40f)).toFloat()
        DrawLog.log("MEASURE raw=${"%.3f".format(px)} -> brush=$r")
        DrawState.brushPx = r
        DrawState.brushMeasured = true
        refreshOverlay()
        showBanner(L.t("Doğru ✓", "Correct ✓", "Correct ✓"), 1000L, 0xF0228B4A.toInt())
        handler.postDelayed({
            say(
                "Fırça ≈ ${r.toInt()} px olarak ayarlandı. Instagram'da geri al ile test çizgisini sil",
                "Brush set to ≈ ${r.toInt()} px. Undo the test line in Instagram",
                "Pinceau réglé à ≈ ${r.toInt()} px. Annulez le trait de test dans Instagram"
            )
        }, 1150)
    }

    /** Total color difference between two pixels (0..765). */
    private fun colorDiff(a: Int, b: Int): Int =
        kotlin.math.abs(Color.red(a) - Color.red(b)) +
            kotlin.math.abs(Color.green(a) - Color.green(b)) +
            kotlin.math.abs(Color.blue(a) - Color.blue(b))

    /**
     * Finds the thickness (screen pixels) of the horizontal test line around (cx, cy) from the before/after images.
     * Scans vertically across many columns and takes the median; anti-aliasing pixels at the edge count as fractions. 0 = not found.
     */
    private fun measureStroke(before: Bitmap, after: Bitmap, cx: Int, cy: Int): Float {
        if (before.width != after.width || before.height != after.height) return 0f
        val half = 60
        val widths = ArrayList<Float>()
        var x = cx - 60
        while (x <= cx + 60) {
            if (x in 0 until after.width) {
                val d = IntArray(2 * half + 1)
                for (i in -half..half) {
                    val y = cy + i
                    if (y in 0 until after.height) {
                        d[i + half] = colorDiff(before.getPixel(x, y), after.getPixel(x, y))
                    }
                }
                var peak = half
                for (i in half - 3..half + 3) if (d[i] > d[peak]) peak = i
                val mx = d[peak]
                if (mx >= 60) {
                    val thr = 0.12f * mx
                    var lo = peak
                    while (lo > 0 && d[lo - 1] >= thr) lo--
                    var hi = peak
                    while (hi < d.size - 1 && d[hi + 1] >= thr) hi++
                    var sum = 0f
                    for (i in lo..hi) sum += minOf(1f, d[i].toFloat() / mx)
                    widths.add(sum)
                }
            }
            x += 4
        }
        if (widths.size < 5) return 0f
        widths.sort()
        return widths[widths.size / 2]
    }

    /** Scrolls the page in the palette row (next = next page). When done, waits ~450 ms, then [done]. */
    private fun swipePage(next: Boolean, done: () -> Unit) {
        val scr = screenSize()
        val a = scr.x * 0.80f
        val b = scr.x * 0.40f
        val path = Path()
        if (next) {
            path.moveTo(a, rowY)
            path.lineTo(b, rowY)
        } else {
            path.moveTo(b, rowY)
            path.lineTo(a, rowY)
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 350))
            .build()
        val cb = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                handler.postDelayed({ done() }, 450)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                handler.postDelayed({ done() }, 450)
            }
        }
        if (!dispatchGesture(g, cb, null)) done()
    }

    private fun swipePages(next: Boolean, n: Int, done: () -> Unit) {
        if (n <= 0 || cancelled) {
            done()
            return
        }
        swipePage(next) { swipePages(next, n - 1, done) }
    }

    /** First finds the palette row (if on the last page, tries scrolling back). */
    private fun findRow(attempt: Int, cb: (Boolean) -> Unit) {
        if (cancelled) {
            cb(false)
            return
        }
        grab { bmp ->
            val pal = if (bmp != null) PaletteScanner.detect(bmp, dens) else emptyList()
            bmp?.recycle()
            if (pal.isNotEmpty()) {
                rowY = pal.map { it.y }.average().toFloat()
                rowD = pal.map { it.d }.sorted()[pal.size / 2]
                slots = pal.map { it.x }
                pitch = PaletteScanner.pitchOf(pal)
                cb(true)
            } else if (attempt < 3) {
                // There may be a single circle on the last page: guess the row position and scroll back
                if (rowY <= 0f) rowY = screenSize().y * 0.9f
                swipePage(false) { afterShotGap { findRow(attempt + 1, cb) } }
            } else {
                cb(false)
            }
        }
    }

    /** Walks through all palette pages in order and collects the colors. Ends on the last page. */
    private fun scanPages(cb: (List<List<Swatch>>) -> Unit) {
        findRow(0) { ok ->
            if (!ok || cancelled) {
                cb(emptyList())
                return@findRow
            }
            // Go back to the start (over-scrolling does no harm)
            swipePages(false, 4) {
                afterShotGap { collectPage(ArrayList(), cb) }
            }
        }
    }

    private fun collectPage(acc: ArrayList<List<Swatch>>, cb: (List<List<Swatch>>) -> Unit) {
        if (cancelled) {
            cb(emptyList())
            return
        }
        grab { bmp ->
            val pg = if (bmp != null) PaletteScanner.detectNear(bmp, dens, rowY, rowD, slots, pitch) else emptyList()
            bmp?.recycle()
            val prev = acc.lastOrNull()
            if (pg.isEmpty() || (prev != null && PaletteScanner.samePage(prev, pg)) || acc.size >= 8) {
                cb(acc)
                return@grab
            }
            for (s in pg) s.page = acc.size
            acc.add(pg)
            swipePage(true) { afterShotGap { collectPage(acc, cb) } }
        }
    }

    /** If the canvas background is flat and in the base layer color, the base layer can be skipped; on a photo / patterned background it isn't. */
    private fun checkCanvas(shot: Bitmap, cl: ColorLayers) {
        val k = ColorFill.baseLayer(cl, true)
        if (k < 0) return
        val r = frameRect
        val x0 = max(1, r.left.toInt()); val x1 = min(shot.width - 2, r.right.toInt())
        val y0 = max(1, r.top.toInt()); val y1 = min(shot.height - 2, r.bottom.toInt())
        if (x1 - x0 < 8 || y1 - y0 < 8) return
        var n = 0
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        var qr = 0.0
        var qg = 0.0
        var qb = 0.0
        val gx = 24
        val gy = 24
        for (iy in 0 until gy) {
            for (ix in 0 until gx) {
                val c = shot.getPixel(x0 + (x1 - x0) * ix / (gx - 1), y0 + (y1 - y0) * iy / (gy - 1))
                val r8 = ((c shr 16) and 255).toDouble()
                val g8 = ((c shr 8) and 255).toDouble()
                val b8 = (c and 255).toDouble()
                sr = sr + r8
                sg = sg + g8
                sb = sb + b8
                qr = qr + r8 * r8
                qg = qg + g8 * g8
                qb = qb + b8 * b8
                n = n + 1
            }
        }
        val nn = n.toDouble()
        val mr = sr / nn
        val mg = sg / nn
        val mb = sb / nn
        val sdR = Math.sqrt(max(0.0, qr / nn - mr * mr))
        val sdG = Math.sqrt(max(0.0, qg / nn - mg * mg))
        val sdB = Math.sqrt(max(0.0, qb / nn - mb * mb))
        val std = max(sdR, max(sdG, sdB))
        val mean = intArrayOf(mr.toInt(), mg.toInt(), mb.toInt())
        val bc = cl.colors[k]
        val dd = abs(((bc shr 16) and 255) - mean[0]) + abs(((bc shr 8) and 255) - mean[1]) + abs((bc and 255) - mean[2])
        val ok = std < 14.0 && dd < 70
        DrawState.canvasSkipOk = ok
        DrawLog.log("CANVAS mean=#%02X%02X%02X std=%.1f baseLayer=#%06X diff=%d -> skipBase %s".format(mean[0], mean[1], mean[2], std, bc and 0xFFFFFF, dd, if (ok) "ok" else "OFF (background not flat / not the base colour, base layer will be drawn)"))
    }

    private fun scanThenDraw(cl: ColorLayers, ox: Float, oy: Float, fw: Float, fh: Float) {
        // First take a screenshot of the clean canvas and check the background (the box was already removed)
        grab { shot ->
            try {
                if (shot != null) checkCanvas(shot, cl)
            } catch (e: Throwable) {
                DrawLog.log("ERR canvas check: $e")
            }
            shot?.recycle()
            scanThenDrawInner(cl, ox, oy, fw, fh)
        }
    }

    private fun scanThenDrawInner(cl: ColorLayers, ox: Float, oy: Float, fw: Float, fh: Float) {
        val tScan = SystemClock.uptimeMillis()
        DrawLog.log("SCAN START layers=${cl.count} map=${cl.w}x${cl.h} box=${fw.toInt()}x${fh.toInt()} | " + DrawLog.settings() + " | " + DrawLog.state())
        if (cancelled) {
            finishColor(true)
            return
        }
        scanPages { pgs ->
            DrawLog.log("SCAN DONE pages=${pgs.size} swatches=${pgs.map { it.size }.sum()} ms=${SystemClock.uptimeMillis() - tScan} cancelled=$cancelled")
            if (cancelled) {
                finishColor(true)
                return@scanPages
            }
            if (pgs.isEmpty()) {
                Toast.makeText(
                    this,
                    L.t(
                        "Palet bulunamadı (Instagram'ın Çiz ekranı açık mı?). Elle moda geçildi.",
                        "Palette not found (is Instagram's draw screen open?). Switched to manual.",
                        "Palette introuvable (l'écran de dessin d'Instagram est-il ouvert ?). Passage en mode manuel."
                    ),
                    Toast.LENGTH_LONG
                ).show()
                startManual(cl, ox, oy, fw, fh)
                return@scanPages
            }
            // If the draw box spills above the palette row, the touches go to the palette
            if (rowY >= frameRect.top - rowD && rowY <= frameRect.bottom + rowD) {
                Toast.makeText(
                    this,
                    L.t(
                        "Çizim kutusu renk paletinin üstüne biniyor. Kutuyu küçült ya da yukarı al.",
                        "The box overlaps the color palette. Make it smaller or move it up.",
                        "Le cadre chevauche la palette de couleurs. Réduisez-le ou déplacez-le vers le haut."
                    ),
                    Toast.LENGTH_LONG
                ).show()
                drawing = false
                attach()
                return@scanPages
            }
            pages = pgs
            val all = pgs.flatten()
            paletteSwatches = all
            DrawLog.log("PALETTE SWATCHES n=${all.size}: " + all.joinToString(" ") { "p${it.page}(${it.x.toInt()},${it.y.toInt()} d=${it.d.toInt()} #%06X)".format(it.color and 0xFFFFFF) })
            val maxC = DrawState.maxColors
            val scr = screenSize()
            val maxX = scr.x - 1f
            val maxY = scr.y - 1f
            Thread {
                var list: List<ColorStep> = emptyList()
                try {
                    // If the shade strip is on, the image's real colors are used (preview = drawing);
                    // otherwise they're rounded to the ready-made palette colors as before.
                    val snapped = if (DrawState.shadePick) cl
                    else ColorQuant.snapToPalette(cl, IntArray(all.size) { all[it].color }, maxC)
                    val tBs = SystemClock.uptimeMillis()
                    val fl = DrawState.faceLayers
                    val faceSnapped = if (fl == null || DrawState.shadePick) fl
                    else ColorQuant.snapToPalette(fl, IntArray(all.size) { all[it].color }, maxC)
                    val detailSnapped = DrawState.detail.map {
                        if (DrawState.shadePick) it else DetailPass(ColorQuant.snapToPalette(it.cl, IntArray(all.size) { i -> all[i].color }, maxC), it.rect)
                    }
                    list = buildSteps(snapped, ox, oy, fw, fh, maxX, maxY, faceSnapped, detailSnapped)
                    list = mergeSteps(list, all)
                    DrawLog.log("STEPS built=${list.size} ms=${SystemClock.uptimeMillis() - tBs}")
                } catch (e: Throwable) {
                    DrawLog.log("ERR buildSteps: " + android.util.Log.getStackTraceString(e))
                }
                handler.post {
                    if (instance !== this) return@post
                    if (cancelled) {
                        finishColor(true)
                        return@post
                    }
                    if (list.isEmpty()) {
                        Toast.makeText(this, L.t("Çizilecek bir şey yok", "Nothing to draw", "Rien à dessiner"), Toast.LENGTH_SHORT).show()
                        drawing = false
                        attach()
                        return@post
                    }
                    steps = list
                    showFrame()
                    Toast.makeText(
                        this,
                        L.t(
                            "${pgs.size} sayfa, ${all.size} palet rengi bulundu · ${list.size} renk çizilecek",
                            "${pgs.size} pages, ${all.size} palette colors · drawing ${list.size}",
                            "${pgs.size} pages, ${all.size} couleurs de palette · dessin de ${list.size}"
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                    autoLayer(0)
                }
            }.start()
        }
    }

    /** For layer idx: switch to the right page, tap the nearest color on that page, draw. */
    private fun autoLayer(idx: Int) {
        if (cancelled) {
            finishColor(true)
            return
        }
        if (idx >= steps.size) {
            finishColor(false)
            return
        }
        val step = steps[idx]
        val hex = String.format("#%06X", step.color and 0xFFFFFF)
        Toast.makeText(this, "${idx + 1}/${steps.size}  $hex", Toast.LENGTH_SHORT).show()
        val shade = DrawState.shadePick
        val stored = if (shade) PaletteScanner.nearestBase(paletteSwatches, step.color)
        else PaletteScanner.nearest(paletteSwatches, step.color)
        if (stored == null) {
            finishColor(true)
            return
        }
        pickedColor = -1
        val tP = SystemClock.uptimeMillis()
        // NOTE: an ARGB color Int is NEGATIVE since alpha is 0xFF; the "shade >= 0" check was never true,
        // so the shade strip selection never worked. We drop the alpha (0..0xFFFFFF) and send it, -1 = no shade strip.
        pickColor(stored, if (shade) stored.color else step.color, 0, if (shade) (step.color and 0xFFFFFF) else -1) { ok ->
            DrawLog.log("PICK layer=${idx + 1}/${steps.size} target=$hex base=#%06X page=${stored.page} ok=$ok ms=${SystemClock.uptimeMillis() - tP}".format(stored.color and 0xFFFFFF))
            if (!ok || cancelled) {
                if (!cancelled) {
                    Toast.makeText(
                        this,
                        L.t(
                            "Renk seçilemedi ($hex), çizim durduruldu.",
                            "Could not select the color ($hex), drawing stopped.",
                            "Impossible de sélectionner la couleur ($hex), dessin arrêté."
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
                finishColor(true)
            } else {
                handler.postDelayed({ drawLayerAuto(idx) }, 450)
            }
        }
    }

    /** Finds from the colors which saved page the on-screen page is (-1 if not found). */
    private fun identifyPage(near: List<Swatch>): Int {
        if (near.isEmpty()) return -1
        var best = -1
        var bd = Float.MAX_VALUE
        for ((pi, pg) in pages.withIndex()) {
            if (abs(pg.size - near.size) > 1) continue
            var sum = 0f
            for (ns in near) {
                var m: Swatch? = null
                var md = Float.MAX_VALUE
                for (ps in pg) {
                    val dx = abs(ps.x - ns.x)
                    if (dx < md) {
                        md = dx
                        m = ps
                    }
                }
                sum += if (m != null && md < pitch * 0.4f) ColorQuant.colorDist2(m.color, ns.color) else 5000f
            }
            val mean = sum / near.size
            if (mean < bd) {
                bd = mean
                best = pi
            }
        }
        return if (bd < 300f) best else -1
    }

    /**
     * Goes to the page of the target color and taps it. At each step it reads the screen and verifies
     * which page it is on (scrolling progresses by what it sees, not by guess). Returns false if it fails;
     * it does not continue drawing with the wrong color.
     */
    private fun pickColor(target: Swatch, color: Int, tries: Int, shade: Int = -1, done: (Boolean) -> Unit) {
        if (cancelled) {
            done(false)
            return
        }
        afterShotGap {
            if (cancelled) {
                done(false)
                return@afterShotGap
            }
            grab { bmp ->
                val near = if (bmp != null) {
                    PaletteScanner.detectNear(bmp, dens, rowY, rowD, slots, pitch)
                } else {
                    emptyList()
                }
                val here = identifyPage(near)
                DrawLog.log("PICKTRY try=$tries here=$here targetPage=${target.page} near=${near.size} shot=${if (bmp == null) "NULL" else "ok"}")
                if (here == target.page) {
                    val sw = PaletteScanner.nearest(near, color)
                    if (sw != null && ColorQuant.colorDist2(sw.color, color and 0xFFFFFF) < 400f) {
                        if (shade >= 0) {
                            // bmp = the image before pressing the circle; compared to find the shade strip.
                            // fb: if the strip doesn't work, the READY palette color nearest to the target in Lab (so it's no worse than the old behavior)
                            val fb = PaletteScanner.nearest(near, shade)
                            pickShade(sw, shade, bmp, fb, done)
                        } else {
                            bmp?.recycle()
                            pickedColor = sw.color and 0xFFFFFF
                        tapAt(sw.x, sw.y) { done(true) }
                        }
                    } else {
                        bmp?.recycle()
                        done(false)
                    }
                } else if (tries >= 8) {
                    bmp?.recycle()
                    done(false)
                } else {
                    bmp?.recycle()
                    // Scroll one page toward the target page; if the page is unknown, go toward the start
                    val forward = here >= 0 && target.page > here
                    swipePage(forward) { pickColor(target, color, tries + 1, shade, done) }
                }
            }
        }
    }

    /**
     * Long-presses the circle (the finger stays down), takes a screenshot of the shade strip Instagram opens,
     * finds the point on the strip nearest to the target color, slides the finger there and releases. If the strip isn't found or
     * there is no suitable shade, the finger is released on the circle (the base color is picked); drawing doesn't stop.
     * [before]: the screenshot before pressing (this function recycles it).
     */
    private fun pickShade(sw: Swatch, target: Int, before: Bitmap?, fb: Swatch?, done: (Boolean) -> Unit) {
        val p0 = Path()
        p0.moveTo(sw.x, sw.y)
        p0.lineTo(sw.x + 0.5f, sw.y)
        val s1 = GestureDescription.StrokeDescription(p0, 0, 800, true)
        val cb = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                fun attempt(n: Int) {
                afterShotGap {
                    grab { after ->
                        val hit: ShadeHit? = try {
                            if (before != null && after != null) findShadeTarget(before, after, sw, target) else null
                        } catch (_: Throwable) {
                            null
                        }
                        after?.recycle()
                        val tgt = target and 0xFFFFFF
                        val baseD = ColorQuant.colorDist2(sw.color and 0xFFFFFF, tgt)
                        val fbD = if (fb != null) ColorQuant.colorDist2(fb.color and 0xFFFFFF, tgt) else Float.MAX_VALUE
                        // If the screenshot was taken before the strip appeared (intermittent failure), retry
                        if (hit == null && baseD > 150f && before != null && n < 2) {
                            DrawLog.log("SHADE retry ${n + 1}")
                            attempt(n + 1)
                            return@grab
                        }
                        before?.recycle()
                        // Three candidates: the nearest shade on the strip, the base circle, the ready circle nearest to the target. The nearest wins.
                        // On a tie the strip also wins: the point found on the strip is that color's exact place; leaving it to the base picked the shade in the middle of the strip
                        val useStrip = hit != null && hit.d2 <= baseD + 1f && hit.d2 <= fbD + 1f
                        val useFb = !useStrip && fb != null && fb !== sw && fbD + 1f < baseD
                        val t: PointF? = if (useStrip) hit!!.p else null
                        pickedColor = (if (useStrip) hit!!.color else if (useFb && fb != null) fb.color else sw.color) and 0xFFFFFF
                        DrawLog.log(
                            "SHADE target=#%06X base=#%06X d=%.0f strip=%s d=%.0f fb=%s d=%.0f use=%s".format(
                                tgt, sw.color and 0xFFFFFF, baseD,
                                if (hit == null) "none" else "#%06X@%d,%d".format(hit.color and 0xFFFFFF, hit.p.x.toInt(), hit.p.y.toInt()),
                                hit?.d2 ?: -1f,
                                if (fb == null) "none" else "#%06X".format(fb.color and 0xFFFFFF), fbD,
                                if (useStrip) "strip" else if (useFb) "fallback" else "base"
                            )
                        )
                        val p1 = Path()
                        p1.moveTo(sw.x + 0.5f, sw.y)
                        if (t != null) p1.lineTo(t.x, t.y) else p1.lineTo(sw.x + 1f, sw.y)
                        val s2 = s1.continueStroke(p1, 0, if (t != null) 450 else 60, false)
                        val fin = object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                handler.postDelayed({ if (useFb && fb != null) tapAt(fb.x, fb.y) { done(true) } else done(true) }, 350)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                handler.postDelayed({ if (useFb && fb != null) tapAt(fb.x, fb.y) { done(true) } else done(true) }, 350)
                            }
                        }
                        if (!dispatchGesture(GestureDescription.Builder().addStroke(s2).build(), fin, null)) {
                            done(false)
                        }
                    }
                }
                }
                attempt(0)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                before?.recycle()
                // No long press happened: pick the base color with an ordinary tap
                pickedColor = sw.color and 0xFFFFFF
                        tapAt(sw.x, sw.y) { done(true) }
            }
        }
        if (!dispatchGesture(GestureDescription.Builder().addStroke(s1).build(), cb, null)) {
            before?.recycle()
            pickedColor = sw.color and 0xFFFFFF
                        tapAt(sw.x, sw.y) { done(true) }
        }
    }

    /**
     * Compares the image before pressing ([b]) and while pressed ([a]): among only the changed and flat-colored
     * points, returns the one nearest to the target color in Lab (shade strip). null if there is none or the base color
     * is already closer.
     */
    private class ShadeHit(val p: PointF, val color: Int, val d2: Float)

    private fun findShadeTarget(b: Bitmap, a: Bitmap, sw: Swatch, target: Int): ShadeHit? {
        val w = a.width
        val h = a.height
        if (b.width != w || b.height != h) return null
        val pa = IntArray(w * h)
        val pb = IntArray(w * h)
        a.getPixels(pa, 0, w, 0, 0, w, h)
        b.getPixels(pb, 0, w, 0, 0, w, h)
        val y0 = max(3, (sw.y - h * 0.45f).toInt())
        val y1 = min(h - 4, (sw.y + h * 0.12f).toInt())
        val step = max(2, (w * 0.004f).toInt())
        val lt = FloatArray(3)
        val lc = FloatArray(3)
        ColorQuant.rgbToLab(target and 0xFFFFFF, lt, 0)

        fun changed(i: Int): Boolean {
            val p = pa[i]
            val q = pb[i]
            return abs(((p shr 16) and 255) - ((q shr 16) and 255)) +
                abs(((p shr 8) and 255) - ((q shr 8) and 255)) +
                abs((p and 255) - (q and 255)) > 45
        }

        fun near(p: Int, q: Int): Boolean =
            abs(((p shr 16) and 255) - ((q shr 16) and 255)) <= 30 &&
                abs(((p shr 8) and 255) - ((q shr 8) and 255)) <= 30 &&
                abs((p and 255) - (q and 255)) <= 30

        // A background dimming (the whole screen darkens proportionally) doesn't count as new content; only genuinely newly
        // appearing colors (the shade strip) are searched for.
        fun dimmed(i: Int): Boolean {
            val p = pa[i]
            val q = pb[i]
            var lo = 9f
            var hi = 0f
            var n = 0
            for (sh in intArrayOf(16, 8, 0)) {
                val bq = (q shr sh) and 255
                val ap = (p shr sh) and 255
                if (bq >= 20) {
                    val r = ap.toFloat() / bq
                    lo = min(lo, r)
                    hi = max(hi, r)
                    n++
                }
            }
            if (n == 0) {
                return (((p shr 16) and 255) <= ((q shr 16) and 255) + 3) &&
                    (((p shr 8) and 255) <= ((q shr 8) and 255) + 3) &&
                    ((p and 255) <= (q and 255) + 3)
            }
            return hi - lo <= 0.1f && hi < 0.97f
        }

        var best: PointF? = null
        var bestC = 0
        var bd = Float.MAX_VALUE
        var cnt = 0
        val dumpPts = ArrayList<IntArray>()
        // The eyedropper / undo buttons to the left of the palette row are not the strip (picking pink used to press the eyedropper and draw white)
        var minSwX = Float.MAX_VALUE
        for (q in paletteSwatches) if (q.x < minSwX) minSwX = q.x.toFloat()
        val xStart = if (minSwX < Float.MAX_VALUE) max(3, (minSwX - sw.d * 0.6f).toInt()) else 3
        var y = y0
        while (y <= y1) {
            var x = xStart
            while (x <= w - 4) {
                val i = y * w + x
                if (hypot(x - sw.x, y - sw.y) > sw.d * 0.7f && changed(i) && !dimmed(i)) {
                    val c = pa[i]
                    // flat-colored region: all 4 neighbors must also have changed and be the same color (text / edges are eliminated)
                    if (near(c, pa[i - 3]) && near(c, pa[i + 3]) && near(c, pa[i - 3 * w]) && near(c, pa[i + 3 * w]) &&
                        changed(i - 3) && changed(i + 3) && changed(i - 3 * w) && changed(i + 3 * w)
                    ) {
                        cnt++
                        if (dumpPts.size < 4000) dumpPts.add(intArrayOf(x, y, c and 0xFFFFFF))
                        ColorQuant.rgbToLab(c and 0xFFFFFF, lc, 0)
                        val dl = lc[0] - lt[0]
                        val da = lc[1] - lt[1]
                        val db = lc[2] - lt[2]
                        val dd = dl * dl + da * da + db * db
                        if (dd < bd) {
                            bd = dd
                            bestC = c
                            best = PointF(x.toFloat(), y.toFloat())
                        }
                    }
                }
                x += step
            }
            y += step
        }
        DrawLog.log("SHADE strip px=$cnt bestDist2=${if (best == null) -1f else bd}")
        // Stage 1 diagnostic (doesn't change behavior): does the left exclusion (xStart) exclude valid strip pixels + strip samples
        try {
            var excl = 0
            val exS = StringBuilder()
            var yy = y0
            while (yy <= y1) {
                var xx = 3
                while (xx < xStart) {
                    val i = yy * w + xx
                    if (hypot(xx - sw.x, yy - sw.y) > sw.d * 0.7f && changed(i) && !dimmed(i)) {
                        val c = pa[i]
                        if (near(c, pa[i - 3]) && near(c, pa[i + 3]) && near(c, pa[i - 3 * w]) && near(c, pa[i + 3 * w]) &&
                            changed(i - 3) && changed(i + 3) && changed(i - 3 * w) && changed(i + 3 * w)
                        ) {
                            excl++
                            if (exS.length < 240) exS.append(' ').append(xx).append(',').append(yy).append(":#%06X".format(c and 0xFFFFFF))
                        }
                    }
                    xx += step
                }
                yy += step
            }
            var bx0 = Int.MAX_VALUE
            var bx1 = -1
            var by0 = Int.MAX_VALUE
            var by1 = -1
            for (q in dumpPts) {
                if (q[0] < bx0) bx0 = q[0]
                if (q[0] > bx1) bx1 = q[0]
                if (q[1] < by0) by0 = q[1]
                if (q[1] > by1) by1 = q[1]
            }
            val sm = StringBuilder()
            val every = max(1, dumpPts.size / 40)
            var q = 0
            while (q < dumpPts.size) {
                val e = dumpPts[q]
                sm.append(' ').append(e[0]).append(',').append(e[1]).append(":#%06X".format(e[2]))
                q += every
            }
            DrawLog.log(
                "PALETTE DUMP swatch=(${sw.x.toInt()},${sw.y.toInt()} d=${sw.d.toInt()} page=${sw.page} base=#%06X) target=#%06X ".format(sw.color and 0xFFFFFF, target and 0xFFFFFF) +
                    "strip=$cnt bbox=x[$bx0..$bx1] y[$by0..$by1] scanY[$y0..$y1] xStart=$xStart minSwX=${minSwX.toInt()} exclByXStart=$excl" +
                    (if (exS.isNotEmpty()) " exclSamples:$exS" else "") + " samples:$sm"
            )
        } catch (_: Throwable) {
        }
        if (best == null || cnt < 20) return null
        return ShadeHit(best, bestC, bd)   // the decision (strip, base, or ready circle) is made by the caller
    }

    private fun drawLayerAuto(idx: Int) {
        curLayerIdx = idx
        if (cancelled) {
            carryShot?.recycle()
            carryShot = null
            finishColor(true)
            return
        }
        val list = steps[idx].strokes
        val tL = SystemClock.uptimeMillis()
        DrawLog.log("LAYER START ${idx + 1}/${steps.size} strokes=${list.size} paceScale=${"%.2f".format(paceScale)} cap=$paceCap pause=$pacePause")
        if (Build.VERSION.SDK_INT < 30 || list.size < 8) {
            carryShot?.recycle()
            carryShot = null
            drawChunksPlain(idx, listOf(list), 0, tL)
            return
        }
        val chunks = splitChunks(list)
        val carried = carryShot
        carryShot = null
        if (carried != null) {
            runChunk(idx, chunks, 0, carried, tL)
        } else {
            afterShotGap {
                grab { b ->
                    if (b == null) drawChunksPlain(idx, chunks, 0, tL) else runChunk(idx, chunks, 0, b, tL)
                }
            }
        }
    }

    /**
     * Splits the layer into pieces of about 25 s. After each piece is drawn, the screen is read; so the speed setting
     * (and the repair of missing lines) takes effect within ~25 s at the latest, without waiting for the layer to finish.
     */
    private fun splitChunks(list: List<List<PointF>>): List<List<List<PointF>>> {
        val target = 25000L
        val speed = DrawState.speed * paceScale
        val bounds = ArrayList<Int>()
        var start = 0
        var acc = 0L
        for (k in list.indices) {
            acc += DrawTiming.duration(PathSimplify.rdp(list[k], DrawTiming.SIMPLIFY_TOL), 1f, 1f, speed) + DrawTiming.gapMs()
            if (acc >= target) {
                bounds.add(k + 1)
                start = k + 1
                acc = 0L
            }
        }
        if (start < list.size) {
            // Don't spend a separate verification round (≈1.4 s) on a short tail: fold it into the last piece
            if (bounds.isNotEmpty() && acc < target / 3) bounds[bounds.size - 1] = list.size else bounds.add(list.size)
        }
        val out = ArrayList<List<List<PointF>>>(bounds.size)
        var from = 0
        for (e in bounds) {
            out.add(list.subList(from, e))
            from = e
        }
        return out
    }

    /** If a screenshot can't be taken: draw only in pieces, without verification. */
    private fun drawChunksPlain(idx: Int, chunks: List<List<List<PointF>>>, ci: Int, tL: Long) {
        if (ci >= chunks.size) {
            DrawLog.log("LAYER END ${idx + 1}/${steps.size} (unverified) ms=${SystemClock.uptimeMillis() - tL}")
            DrawLog.log(DrawDiag.layerSummary(idx + 1))
            autoLayer(idx + 1)
            return
        }
        val c = chunks[ci]
        drawStrokes(c) { done ->
            if (cancelled || done < c.size) finishColor(true) else drawChunksPlain(idx, chunks, ci + 1, tL)
        }
    }

    /** [before]: the screen before this piece was drawn. This function owns it when done (recycles it or hands it to the next). */
    private fun runChunk(idx: Int, chunks: List<List<List<PointF>>>, ci: Int, before: Bitmap, tL: Long) {
        if (cancelled) {
            before.recycle()
            finishColor(true)
            return
        }
        if (ci >= chunks.size) {
            DrawLog.log("LAYER END ${idx + 1}/${steps.size} chunks=${chunks.size} ms=${SystemClock.uptimeMillis() - tL} paceScale=${"%.2f".format(paceScale)} | ${DrawLog.state()}")
            DrawLog.log(DrawDiag.layerSummary(idx + 1))
            carryShot = before   // the "before" image of the next layer (no extra screenshot + ~1.1 s wait needed)
            autoLayer(idx + 1)
            return
        }
        val chunk = chunks[ci]
        DrawLog.log("CHUNK ${ci + 1}/${chunks.size} layer=${idx + 1} strokes=${chunk.size}")
        drawStrokes(chunk) { done ->
            if (cancelled || done < chunk.size) {
                before.recycle()
                finishColor(true)
            } else {
                verifyChunk(if (pickedColor >= 0) pickedColor else steps[idx].color, chunk, before, 0) { next ->
                    if (next == null) drawChunksPlain(idx, chunks, ci + 1, tL) else runChunk(idx, chunks, ci + 1, next, tL)
                }
            }
        }
    }

    /**
     * After drawing the piece, reads the screen; finds undrawn or half-finished lines and redraws ONLY those.
     * The speed adjusts itself: if many are missing it slows down (x0.6), if two pieces in a row are perfectly clean it speeds up (x1.2, at most 1.6),
     * that is, it settles at the highest speed at which the phone can currently draw without errors.
     * [next]: called with the screenshot after this piece (the "before" of the next piece), or null if no screenshot could be taken.
     */
    private fun verifyChunk(color: Int, list: List<List<PointF>>, before: Bitmap, round: Int, next: (Bitmap?) -> Unit) {
        afterShotGap {
            grab { after ->
                if (cancelled) {
                    after?.recycle()
                    before.recycle()
                    finishColor(true)
                    return@grab
                }
                if (after == null) {
                    before.recycle()
                    next(null)
                    return@grab
                }
                var bad: List<List<PointF>> = emptyList()
                try {
                    bad = findMissing(list, color, before, after)
                } catch (e: Throwable) {
                    DrawLog.log("ERR verify: $e")
                }
                if (round == 0 && AB_TEST && abTag.isNotEmpty()) {
                    val tot = IntArray(4)
                    val bd = IntArray(4)
                    for (st in list) { val v = abTag[st]; if (v != null) tot[v]++ }
                    for (st in bad) { val v = abTag[st]; if (v != null) bd[v]++ }
                    DrawLog.log("AB missing/total: V0(20 strokes,gap1)=${bd[0]}/${tot[0]} V1(4 strokes,gap1)=${bd[1]}/${tot[1]} V2(20 strokes,gap2)=${bd[2]}/${tot[2]} V3(4 strokes,gap2)=${bd[3]}/${tot[3]}")
                    abTag.clear()
                }
                try { missReport(list, bad, round) } catch (e: Throwable) { DrawLog.log("ERR missReport: $e") }
                smeta.clear(); gLag.clear(); pieceOwner.clear()
                if (bad.isNotEmpty()) DrawLog.log("VERIFY bad coords round=$round (${bad.size}): " + DrawDiag.coords(bad, 12))
                if (round == 0) DrawLog.log("VERIFY color intended=#%06X drawn~=#%06X".format(color and 0xFFFFFF, if (lastDrawnRgb >= 0) lastDrawnRgb and 0xFFFFFF else 0))
                val total = max(1, list.size)
                // If the drawn color is completely different from the expected one (e.g. white drawn instead of pink), the color pick didn't take:
                // re-pick the color once per layer and redraw the layer from the start (continuing with the wrong color ruins the whole layer).
                if (round == 0 && lastDrawnRgb >= 0 && curLayerIdx >= 0 && repickedIdx != curLayerIdx) {
                    val dr = abs(((color shr 16) and 255) - ((lastDrawnRgb shr 16) and 255)) +
                        abs(((color shr 8) and 255) - ((lastDrawnRgb shr 8) and 255)) +
                        abs((color and 255) - (lastDrawnRgb and 255))
                    if (dr > 200) {
                        repickedIdx = curLayerIdx
                        DrawLog.log("VERIFY wrong colour: expected=#%06X drawn=#%06X -> re-picking colour".format(color and 0xFFFFFF, lastDrawnRgb and 0xFFFFFF))
                        after.recycle()
                        before.recycle()
                        carryShot = null
                        val ri = curLayerIdx
                        handler.postDelayed({ autoLayer(ri) }, 300)
                        return@grab
                    }
                }
                DrawLog.log("VERIFY round=$round bad=${bad.size}/${list.size} (${bad.size * 100 / total}%) paceScale=${"%.2f".format(paceScale)} streak=$cleanStreak floor=${"%.2f".format(DrawTiming.floorScale)}")
                if (round == 0) {
                    val probing = DrawTiming.floorScale < 1f
                    val thr = if (probing) max(3, total / 100) else max(4, total * 3 / 100)
                    // If there are no cancellations / delays, missing lines aren't a speed problem (thin-line gap, color difference): they are only
                    // redrawn, the speed isn't lowered. In the log, 1-5% "missing" without cancellations dropped the speed to the floor (x0.25)
                    // and made the drawing 2-3 times longer.
                    val hadTrouble = chunkCancels > 0
                    chunkCancels = 0
                    val troubled = bad.size >= thr && (probing || hadTrouble)
                    if (troubled) {
                        cleanStreak = 0
                        if (probing) {
                            // First restore the shortened speed floors; the speed (paceScale) drops only when the floor is at a full frame
                            floorMin = min(1f, max(floorMin, DrawTiming.floorScale * 1.15f))
                            DrawTiming.floorScale = min(1f, DrawTiming.floorScale * 1.4f)
                            DrawLog.log("VERIFY floor back -> floorScale=${"%.2f".format(DrawTiming.floorScale)} (min ${"%.2f".format(floorMin)})")
                        } else {
                            paceScale = max(0.4f, paceScale * 0.6f)
                            DrawLog.log("VERIFY slow down -> paceScale=${"%.2f".format(paceScale)}")
                        }
                    } else if (!hadTrouble) {
                        cleanStreak++
                        if (paceScale < 1f) {
                            // Slowing down when there are no cancellations doesn't reduce the missing ones (even at 0.4% the log showed 12% missing): give the speed back immediately
                            paceScale = min(1f, paceScale * 1.35f)
                            DrawLog.log("VERIFY speed back -> paceScale=${"%.2f".format(paceScale)}")
                        } else if (cleanStreak >= 2) {
                            cleanStreak = 0
                            val nf = max(floorMin, DrawTiming.floorScale * 0.8f)
                            if (nf < DrawTiming.floorScale - 0.01f) {
                                DrawTiming.floorScale = nf
                                DrawLog.log("VERIFY floor down -> floorScale=${"%.2f".format(nf)}")
                            } else if (paceScale < 1.6f) {
                                paceScale = min(1.6f, paceScale * 1.2f)
                                DrawLog.log("VERIFY speed up -> paceScale=${"%.2f".format(paceScale)}")
                            }
                        }
                    } else {
                        cleanStreak = 0
                    }
                }
                // v18: single round. A second round with the same geometry mostly didn't take in the v15 log (69%), it only cost time.
                // v46: a stroke that did not take (leaving a dark gap on the canvas) is retried not with the same geometry but slightly modified
                // (ends extended by 1.5 px, y shifted by ±0.6 px); two rounds. Only the failures (~1-3%) are retried, so the time cost is small.
                val maxRound = 2
                if (bad.isNotEmpty() && round < maxRound) {
                    after.recycle()
                    drawStrokes(jitterRetry(bad, round)) { d ->
                        if (cancelled || d < bad.size) {
                            before.recycle()
                            finishColor(true)
                        } else {
                            verifyChunk(color, bad, before, round + 1, next)
                        }
                    }
                } else {
                    if (bad.isNotEmpty()) {
                        DrawLog.log("VERIFY gave up on ${bad.size} strokes")
                        DrawLog.log("VERIFY persistent: " + DrawDiag.coords(bad, 40) + " | finishBtn=" + btnRect())
                    }
                    before.recycle()
                    next(after)
                }
            }
        }
    }

    private fun jitterRetry(bad: List<List<PointF>>, round: Int): List<List<PointF>> {
        val dy = if (round == 0) 0.6f else -0.6f
        return bad.map { st ->
            if (st.size < 2) st.map { PointF(it.x, it.y + dy) }
            else {
                val p0 = st[0]; val p1 = st[1]
                val q0 = st[st.size - 2]; val q1 = st[st.size - 1]
                val d0 = hypot(p0.x - p1.x, p0.y - p1.y).coerceAtLeast(0.01f)
                val d1 = hypot(q1.x - q0.x, q1.y - q0.y).coerceAtLeast(0.01f)
                val out = ArrayList<PointF>(st.size)
                out.add(PointF(p0.x + (p0.x - p1.x) / d0 * 1.5f, p0.y + (p0.y - p1.y) / d0 * 1.5f + dy))
                for (k in 1 until st.size - 1) out.add(PointF(st[k].x, st[k].y + dy))
                out.add(PointF(q1.x + (q1.x - q0.x) / d1 * 1.5f, q1.y + (q1.y - q0.y) / d1 * 1.5f + dy))
                out
            }
        }
    }

    /** 3 sample points along the line: two near the ends (12%, 88%) and one in the middle (50%): so half-finished rows are caught too. */
    private fun samplePoints(st: List<PointF>): List<PointF> {
        if (st.size == 1) return st
        var len = 0f
        for (k in 1 until st.size) len += hypot(st[k].x - st[k - 1].x, st[k].y - st[k - 1].y)
        if (len < 3f) return listOf(PointF((st[0].x + st[st.size - 1].x) / 2f, (st[0].y + st[st.size - 1].y) / 2f))
        val out = ArrayList<PointF>(3)
        for (f in floatArrayOf(0.12f, 0.5f, 0.88f)) {
            var want = len * f
            for (k in 1 until st.size) {
                val seg = hypot(st[k].x - st[k - 1].x, st[k].y - st[k - 1].y)
                if (want <= seg || k == st.size - 1) {
                    val t = if (seg > 0f) (want / seg).coerceIn(0f, 1f) else 0f
                    out.add(PointF(st[k - 1].x + (st[k].x - st[k - 1].x) * t, st[k - 1].y + (st[k].y - st[k - 1].y) * t))
                    break
                }
                want -= seg
            }
        }
        return out
    }

    /**
     * Compares the image before ([b]) and after ([a]) drawing. Two criteria:
     *  - loose: no change at all in the 3x3 neighborhood of the sample point -> the line was really not drawn;
     *  - strict: less than half of the color reached the center pixel -> a missing row hidden by neighboring rows (thin-line gap).
     * If more than half fail the strict criterion, the problem isn't missing lines but a color difference (the picked color
     * differs from the expected one): in that case only the loose criterion is used, so correctly drawn lines aren't redrawn again and again.
     * Only the drawing frame is read.
     */
    private fun bk(v: Float, e: FloatArray): String {
        for (k in e.indices) if (v < e[k]) return if (k == 0) "<${e[0].toInt()}" else "${e[k - 1].toInt()}-${e[k].toInt()}"
        return ">=${e[e.size - 1].toInt()}"
    }

    /** v20 diagnostic: logs as a table which properties the missing lines cluster on (missing/total). */
    private fun missReport(list: List<List<PointF>>, bad: List<List<PointF>>, round: Int) {
        if (smeta.isEmpty() || list.isEmpty()) return
        val badSet = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<List<PointF>, Boolean>())
        badSet.addAll(bad)
        val dims = LinkedHashMap<String, LinkedHashMap<String, IntArray>>()
        fun add(d: String, k: String, b: Boolean) {
            val a = dims.getOrPut(d) { LinkedHashMap() }.getOrPut(k) { IntArray(2) }
            a[0]++; if (b) a[1]++
        }
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat(); val sh = dm.heightPixels.toFloat()
        val gS = LinkedHashMap<Int, IntArray>()
        var prev: List<PointF>? = null
        var prevBad = false
        val detail = ArrayList<String>()
        for (st in list) {
            val m = smeta[st]
            if (m == null || st.isEmpty()) { prev = st; continue }
            val b = badSet.contains(st)
            val x0 = st[0].x; val y0 = st[0].y
            val x1 = st[st.size - 1].x; val y1 = st[st.size - 1].y
            add("sira", bk(m.idx.toFloat(), floatArrayOf(1f, 3f, 6f, 10f, 15f)), b)
            add("hareketBoyu", bk(m.n.toFloat(), floatArrayOf(2f, 5f, 10f, 15f, 20f)), b)
            add("ofsetMs", bk(m.off.toFloat(), floatArrayOf(50f, 150f, 300f, 600f, 1200f, 2500f)), b)
            add("sureMs", bk(m.dur.toFloat(), floatArrayOf(30f, 40f, 60f, 100f, 200f)), b)
            add("uzunluk", bk(m.len.toFloat(), floatArrayOf(5f, 10f, 20f, 40f, 80f, 160f)), b)
            add("nokta", bk(m.pts.toFloat(), floatArrayOf(2f, 3f, 4f, 6f, 10f)), b)
            add("yon", if (x1 > x0 + 1f) "soldan-saga" else if (x1 < x0 - 1f) "sagdan-sola" else if (kotlin.math.abs(y1 - y0) > 1f) "dikey/capraz" else "nokta", b)
            add("x4", (x0 / sw * 4f).toInt().coerceIn(0, 3).toString(), b)
            add("y6", (y0 / sh * 6f).toInt().coerceIn(0, 5).toString(), b)
            add("y%2", (y0.toInt() % 2).toString(), b)
            add("y%3", (y0.toInt() % 3).toString(), b)
            add("x%2", (x0.toInt() % 2).toString(), b)
            add("yKesir", bk((y0 - Math.floor(y0.toDouble()).toFloat()) * 10f, floatArrayOf(1f, 3f, 5f, 7f, 9f)), b)
            val lag = gLag[m.gid] ?: -1L
            add("hareketLag", if (lag == -2L) "iptal" else bk(lag.toFloat(), floatArrayOf(0f, 20f, 60f, 150f, 400f)), b)
            add("oncekiBosta", bk(m.idle.toFloat(), floatArrayOf(0f, 40f, 100f, 250f, 600f)), b)
            add("cap", m.cap.toString(), b)
            add("pause", bk(m.pause.toFloat(), floatArrayOf(30f, 60f, 100f, 200f)), b)
            val pv = prev
            if (pv != null && pv.isNotEmpty()) {
                val dy = kotlin.math.abs(y0 - pv[pv.size - 1].y)
                val dx = kotlin.math.abs(x0 - pv[pv.size - 1].x)
                add("oncekiyleDy", bk(dy, floatArrayOf(1f, 2f, 3f, 5f, 10f)), b)
                add("oncekiyleDx", bk(dx, floatArrayOf(3f, 10f, 40f, 120f)), b)
                add("oncekiEksikmi", if (prevBad) "evet" else "hayir", b)
            }
            val g = gS.getOrPut(m.gid) { IntArray(2) }; g[0]++; if (b) g[1]++
            if (b && detail.size < 25)
                detail.add("G${m.gid} k=${m.idx}/${m.n} off=${m.off} dur=${m.dur} len=${m.len} lag=$lag idle=${m.idle} ${x0.toInt()},${y0.toInt()}>${x1.toInt()},${y1.toInt()}")
            prev = st; prevBad = b
        }
        DrawLog.log("MISS round=$round layer=${smeta.values.firstOrNull()?.layer} bad=${bad.size}/${list.size}")
        for ((d, mp) in dims) {
            val sb = StringBuilder("MISS $d:")
            for ((k, a) in mp) sb.append(' ').append(k).append('=').append(a[1]).append('/').append(a[0])
            DrawLog.log(sb.toString())
        }
        val gb = StringBuilder("MISS hareketler(eksik/n@lag):")
        var shown = 0
        for ((gid, a) in gS) if (a[1] > 0 && shown++ < 30) gb.append(" G").append(gid).append('=').append(a[1]).append('/').append(a[0]).append('@').append(gLag[gid] ?: -1L)
        DrawLog.log(gb.toString() + "  (eksikli hareket ${gS.values.count { it[1] > 0 }}/${gS.size})")
        for (d in detail) DrawLog.log("MISSD $d")
    }

    private fun findMissing(list: List<List<PointF>>, color: Int, b: Bitmap, a: Bitmap): List<List<PointF>> {
        lastDrawnRgb = -1
        if (b.width != a.width || b.height != a.height) return emptyList()
        val fx0 = max(0, frameRect.left.toInt() - 2)
        val fy0 = max(0, frameRect.top.toInt() - 2)
        val fx1 = min(a.width, frameRect.right.toInt() + 3)
        val fy1 = min(a.height, frameRect.bottom.toInt() + 3)
        val rw = fx1 - fx0
        val rh = fy1 - fy0
        if (rw < 8 || rh < 8) return emptyList()
        val pa = IntArray(rw * rh)
        val pb = IntArray(rw * rh)
        a.getPixels(pa, 0, rw, fx0, fy0, rw, rh)
        b.getPixels(pb, 0, rw, fx0, fy0, rw, rh)
        fun diff(p: Int, q: Int): Int =
            abs(((p shr 16) and 255) - ((q shr 16) and 255)) + abs(((p shr 8) and 255) - ((q shr 8) and 255)) + abs((p and 255) - (q and 255))
        val loose = ArrayList<List<PointF>>()
        val strictOnly = ArrayList<List<PointF>>()
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var nDrawn = 0
        for (st in list) {
            if (st.isEmpty()) continue
            var seen = 0
            var drawnLoose = 0
            var drawnStrict = 0
            val sp = samplePoints(st)
            val horiz = st.size > 1 && abs(st[st.size - 1].x - st[0].x) >= 2f * abs(st[st.size - 1].y - st[0].y)
            for ((si, pt) in sp.withIndex()) {
                val x = pt.x.toInt() - fx0
                val y = pt.y.toInt() - fy0
                if (x < 1 || y < 1 || x >= rw - 1 || y >= rh - 1) continue
                val ci = y * rw + x
                val full = diff(color, pb[ci])
                // If the layer color is a color that is already there (e.g. white over white), it can't be told whether it was drawn: don't count
                if (full < 60) continue
                seen++
                var mx = 0
                var pmx = -1f
                for (dy in -1..1) for (dx in -1..1) {
                    val i = (y + dy) * rw + x + dx
                    val d = diff(pa[i], pb[i])
                    if (d > mx) mx = d
                    val pp = DrawDiag.pAt(pa, pb, i, color)
                    if (pp > pmx) pmx = pp
                }
                DrawDiag.addSample(DrawDiag.pAt(pa, pb, ci, color), pmx)
                if (horiz && si == sp.size / 2) {
                    for (o in -3..3) {
                        val yy = y + o
                        if (yy >= 0 && yy < rh) DrawDiag.addProfile(o, DrawDiag.pAt(pa, pb, yy * rw + x, color))
                    }
                }
                val looseOk = mx > 40
                if (looseOk) {
                    drawnLoose++
                    val c = pa[ci]
                    sumR += ((c shr 16) and 255).toLong()
                    sumG += ((c shr 8) and 255).toLong()
                    sumB += (c and 255).toLong()
                    nDrawn++
                }
                val strictOk = if (full >= 90) diff(pa[ci], pb[ci]) * 2 >= full else looseOk
                if (strictOk) drawnStrict++
            }
            if (seen > 0) {
                if (drawnLoose < seen) loose.add(st) else if (drawnStrict < seen) strictOnly.add(st)
            }
        }
        if (nDrawn > 0) lastDrawnRgb = ((sumR / nDrawn).toInt() shl 16) or ((sumG / nDrawn).toInt() shl 8) or (sumB / nDrawn).toInt()
        DrawLog.log("VERIFY P " + DrawDiag.flush() + " loose=${loose.size} strictOnly=${strictOnly.size} of ${list.size}")
        // v16: the strict (center pixel) criterion was turned off. In the v15 log 86% of the warnings came from this criterion alone, and at 3x3
        // 99.3% of the samples were already painted; the redraws lengthened the time by 11% and didn't change the result.
        // To undo, STRICT_VERIFY = true.
        if (!STRICT_VERIFY) return loose
        if (strictOnly.size * 2 > list.size) {
            DrawLog.log("VERIFY colour diff: strict criterion failed on ${strictOnly.size}/${list.size} strokes -> loose criterion only")
            return loose
        }
        return loose + strictOnly
    }

    private fun tapAt(x: Float, y: Float, done: () -> Unit) {
        val path = Path()
        path.moveTo(x, y)
        path.lineTo(x + 0.5f, y)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done()
            override fun onCancelled(gestureDescription: GestureDescription?) = done()
        }, null)
        if (!ok) done()
    }

    private fun showFrame() {
        removeFrame()
        val pad = dp(3)
        val r = frameRect
        val fv = FrameView(this)
        val lp = WindowManager.LayoutParams(
            r.width().toInt() + 2 * pad, r.height().toInt() + 2 * pad,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = r.left.toInt() - pad
        lp.y = r.top.toInt() - pad
        try {
            wm.addView(fv, lp)
            frame = fv
        } catch (_: Exception) {}
    }

    /**
     * A small "Finish" button: visible both while the selection box is open and while drawing. You can drag it
     * wherever you like (the position is remembered); tapping it stops the drawing (same as the volume-down key). Tapping when not drawing does nothing.
     */
    private fun showStopButton() {
        if (stopBtn != null) return
        val prefs = getSharedPreferences("autodraw_ui", Context.MODE_PRIVATE)
        val scr = screenSize()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = prefs.getInt("stopX", scr.x - dp(110)).coerceIn(0, max(0, scr.x - dp(60)))
        lp.y = prefs.getInt("stopY", dp(36)).coerceIn(0, max(0, scr.y - dp(60)))
        val tv = TextView(this).apply {
            text = L.t("Bitir", "Finish", "Terminer")
            gravity = Gravity.CENTER
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = rounded(0xE68E2A2A.toInt(), 18)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            isClickable = true
            var dx = 0f
            var dy = 0f
            var sx = 0
            var sy = 0
            var moved = false
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val mx = e.rawX - dx
                        val my = e.rawY - dy
                        if (moved || abs(mx) > dp(8) || abs(my) > dp(8)) {
                            moved = true
                            lp.x = (sx + mx).toInt().coerceIn(0, max(0, scr.x - v.width))
                            lp.y = (sy + my).toInt().coerceIn(0, max(0, scr.y - v.height))
                            try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
                        }
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (moved) {
                            prefs.edit().putInt("stopX", lp.x).putInt("stopY", lp.y).apply()
                        } else if (drawing) {
                            cancelled = true
                            if (panel != null) finishColor(true)
                        }
                    }
                }
                true
            }
        }
        try {
            wm.addView(tv, lp)
            stopBtn = tv
        } catch (_: Exception) {}
        showPauseButton(lp.x, lp.y, scr.x)
    }

    private fun showPauseButton(stopX: Int, stopY: Int, scrW: Int) {
        if (pauseBtn != null) return
        paused = false
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        // To the left of Finish; below it if it doesn't fit
        val left = stopX - dp(124)
        if (left >= 0) { lp.x = left; lp.y = stopY } else { lp.x = stopX; lp.y = stopY + dp(52) }
        val tv = TextView(this).apply {
            text = L.t("Duraklat", "Pause", "Pause")
            gravity = Gravity.CENTER
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = rounded(0xE6444455.toInt(), 18)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isClickable = true
            setOnClickListener { if (drawing) setPaused(!paused) }
        }
        try {
            wm.addView(tv, lp)
            pauseBtn = tv
        } catch (_: Exception) {}
    }

    private fun removeStopButton() {
        paused = false
        pauseBtn?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        pauseBtn = null
        stopBtn?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        stopBtn = null
    }

    private fun removeFrame() {
        frame?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        frame = null
    }

    private fun removePanel() {
        panel?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        panel = null
    }

    private fun rounded(color: Int, r: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
    }

    /** The small panel that appears BEFORE a layer: color swatch, hex, counter, [Continue] [Skip] [Finish]. */
    private fun showPanel(idx: Int) {
        removePanel()
        if (cancelled) {
            finishColor(true)
            return
        }
        val step = steps[idx]
        val scr = screenSize()
        val hex = String.format("#%06X", step.color and 0xFFFFFF)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(0xF01E1E24.toInt(), 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(View(this).apply {
            background = GradientDrawable().apply {
                setColor(step.color)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(2), Color.WHITE)
            }
        }, LinearLayout.LayoutParams(dp(64), dp(64)))

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = hex
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        head.addView(TextView(this).apply {
            text = "${idx + 1}/${steps.size}"
            textSize = 14f
            setTextColor(0xFFB39DFF.toInt())
            setPadding(dp(10), 0, 0, 0)
        })
        col.addView(head)
        col.addView(TextView(this).apply {
            text = L.t(
                "Instagram'da rengi seç, Devam'a bas · fırça ≈ ${DrawState.brushPx.toInt()} px",
                "Pick the color in Instagram, tap Continue · brush ≈ ${DrawState.brushPx.toInt()} px",
                "Choisissez la couleur dans Instagram, puis touchez Continuer · pinceau ≈ ${DrawState.brushPx.toInt()} px"
            )
            textSize = 11f
            setTextColor(0xFF9A9AA5.toInt())
        })

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(label: String, bg: Int, onClick: () -> Unit) {
            btns.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = rounded(bg, 10)
                isClickable = true
                setOnClickListener {
                    if (panel == null) return@setOnClickListener
                    removePanel()
                    onClick()
                }
            }, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            })
        }
        btn(L.t("Devam", "Continue", "Continuer"), 0xFF7C4DFF.toInt()) {
            handler.postDelayed({ startLayer(idx) }, 700)
        }
        btn(L.t("Atla", "Skip", "Passer"), 0xFF3A3A44.toInt()) { nextStep(idx + 1) }
        btn(L.t("Bitir", "Finish", "Terminer"), 0xFF8E2A2A.toInt()) { finishColor(false) }
        col.addView(btns, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        root.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(12)
        })

        val pw = min(scr.x - dp(16), dp(420))
        val lp = WindowManager.LayoutParams(
            pw, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL

        // Don't cover the drawing area: first top, if it doesn't fit bottom, if not that, top
        val panelH = dp(130)
        val topY = dp(36)
        val botY = scr.y - panelH - dp(56)
        lp.y = when {
            frameRect.top >= topY + panelH + dp(8) -> topY
            scr.y - frameRect.bottom >= panelH + dp(56) -> botY
            else -> topY
        }

        try {
            wm.addView(root, lp)
            panel = root
        } catch (e: Exception) {
            finishColor(true)
        }
    }

    private fun startLayer(idx: Int) {
        if (cancelled) {
            finishColor(true)
            return
        }
        val list = steps[idx].strokes
        drawStrokes(list) { done ->
            if (cancelled || done < list.size) finishColor(true) else nextStep(idx + 1)
        }
    }

    private fun nextStep(idx: Int) {
        if (idx >= steps.size) finishColor(false) else showPanel(idx)
    }

    private fun finishColor(stopped: Boolean) {
        if (!drawing) return
        DrawLog.log("FINISH color stopped=$stopped cancelled=$cancelled | " + DrawLog.state())
        removeStopButton()
        removePanel()
        removeFrame()
        drawing = false
        cancelled = false
        steps = emptyList()
        paletteSwatches = emptyList()
        pages = emptyList()
        DrawState.canvasSkipOk = false
        paceScale = 1f
        repickedIdx = -1
        DrawTiming.floorScale = 1f
        floorMin = 0.45f
        carryShot?.recycle()
        carryShot = null
        val msg = if (stopped) L.t("Durduruldu", "Stopped", "Arrêté") else L.t("Bitti", "Done", "Terminé")
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        attach()
    }
}
