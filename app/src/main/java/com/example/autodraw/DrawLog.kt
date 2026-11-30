package com.example.autodraw

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Log for crash / restart diagnosis. Written to the Downloads folder as "AutoDraw-log-....txt".
 * Every line is forced to disk (fsync), so the last lines survive even if the phone restarts.
 * The last line usually shows the stroke sent just before the crash.
 */
object DrawLog {
    /** Set per build flavor in app/build.gradle.kts. False = no log file is created in Downloads. */
    val ENABLED: Boolean = BuildConfig.LOGGING
    @Volatile var verboseDiag = false

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var ctx: Context? = null
    private var out: FileOutputStream? = null
    // strong reference to pfd: otherwise the GC finalizer closes the file and the log silently stops
    private var pfd: ParcelFileDescriptor? = null
    private var errCount = 0
    private var failed = false
    private var seq = 0
    private var inited = false
    private var lineCount = 0
    private val pending = ArrayList<String>()

    /** Drawing session counters (summarized on the SESSION END line). */
    class Stats {
        var t0 = 0L
        var total = 0
        var gestures = 0
        var cancelled = 0
        var refused = 0
        var lagSum = 0L
        var lagMax = 0L
        var plannedSum = 0L
        var idleSum = 0L
        var lastDone = 0L
    }

    @Volatile var st = Stats()

    fun ms(t0: Long): Long = (System.nanoTime() - t0) / 1_000_000L

    fun sessionStart(total: Int) {
        val s = Stats()
        s.t0 = SystemClock.uptimeMillis()
        s.total = total
        st = s
        log("SESSION START strokes=$total | " + settings() + " | " + state())
    }

    fun sessionEnd(done: Int, total: Int) {
        val s = st
        val el = SystemClock.uptimeMillis() - s.t0
        val g = max1(s.gestures)
        log(
            "SESSION END done=$done/$total elapsed=${el}ms gestures=${s.gestures} cancelled=${s.cancelled} refused=${s.refused} " +
                "plannedSum=${s.plannedSum}ms lagSum=${s.lagSum}ms avgLag=${s.lagSum / g}ms maxLag=${s.lagMax}ms idleSum=${s.idleSum}ms " +
                "avgIdle=${s.idleSum / g}ms | other=${el - s.plannedSum - s.lagSum - s.idleSum}ms | " + state()
        )
    }

    private fun max1(v: Int) = if (v < 1) 1 else v

    fun settings(): String =
        "turbo=${DrawState.turbo} speed=${DrawState.speed} batch=${DrawState.batch} batchMax=${DrawState.batchMax} " +
            "brush=${DrawState.brushPx} simplify=${DrawState.simplify} maxColors=${DrawState.maxColors} darkBg=${DrawState.darkBg} " +
            "skipBase=${DrawState.skipBase} autoPick=${DrawState.autoPick} shadePick=${DrawState.shadePick} colorMode=${DrawState.colorMode}"

    /** Called once when the service connects; the file is opened with the first line. */
    fun init(c: Context) {
        ctx = c.applicationContext
        if (!inited) {
            inited = true
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                try {
                    logNow("UNCAUGHT EXCEPTION in ${t.name}: " + android.util.Log.getStackTraceString(e))
                } catch (_: Throwable) {
                }
                prev?.uncaughtException(t, e)
            }
        }
        // so lines written before init (e.g. the calculation while the app is opening) aren't lost
        io.execute {
            val p = ArrayList(pending)
            pending.clear()
            for (l in p) write(l)
        }
    }

    fun log(msg: String) {
        val line = clock.format(Date()) + "  " + msg + "\n"
        io.execute { write(line) }
    }

    /** Called right before a crash: writes on this thread without waiting for the queue. */
    private fun logNow(msg: String) {
        write(clock.format(Date()) + "  " + msg + "\n")
    }

    /** Device state: heat, battery, free memory. One line. */
    fun state(): String {
        val c = ctx ?: return ""
        var th = -1
        if (Build.VERSION.SDK_INT >= 29) {
            th = try {
                (c.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            } catch (_: Throwable) {
                -1
            }
        }
        var bat = "?"
        try {
            val i: Intent? = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (i != null) {
                val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) / 10f
                val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                bat = "${temp}C/%$lvl"
            }
        } catch (_: Throwable) {
        }
        var mem = "?"
        try {
            val mi = ActivityManager.MemoryInfo()
            (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
            mem = "${mi.availMem / 1048576}MB" + if (mi.lowMemory) "(LOW)" else ""
        } catch (_: Throwable) {
        }
        val rt = Runtime.getRuntime()
        val heap = "${(rt.totalMemory() - rt.freeMemory()) / 1048576}/${rt.maxMemory() / 1048576}MB"
        return "thermal=$th bat=$bat freeMem=$mem heap=$heap"
    }

    fun deviceInfo(): String =
        "${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) " +
            "build=${Build.DISPLAY}"

    private fun write(line: String) {
        if (!ENABLED || failed) return
        if (ctx == null) {
            if (pending.size < 800) pending.add(line)
            return
        }
        try {
            if (out == null) open()
            val o = out ?: return
            o.write(line.toByteArray())
            o.flush()
            lineCount++
            // fsync on every line is a load on a slow phone: only on important lines and every 8th line
            if (lineCount % 8 == 0 || line.contains("ERR") || line.contains("CANCEL") || line.contains("EXCEPTION") || line.contains("END")) {
                try {
                    o.fd.sync()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            // Don't permanently close the log on a single write error: try a few more times
            if (++errCount > 20) failed = true
        }
    }

    private fun open() {
        val c = ctx ?: return
        val name = "AutoDraw-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        var where = ""
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                val p = if (uri != null) c.contentResolver.openFileDescriptor(uri, "wa") else null
                if (p != null) {
                    pfd = p
                    out = FileOutputStream(p.fileDescriptor)
                    where = "Downloads/$name"
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                val f = File(dir, name)
                out = FileOutputStream(f, true)
                where = f.absolutePath
            }
        } catch (_: Throwable) {
            out = null
        }
        if (out == null) {
            // Last resort: the app's own folder
            try {
                val dir = c.getExternalFilesDir(null) ?: c.filesDir
                val f = File(dir, name)
                out = FileOutputStream(f, true)
                where = f.absolutePath
            } catch (_: Throwable) {
                failed = true
                return
            }
        }
        val o = out ?: return
        o.write(("AutoDraw log\n" + deviceInfo() + "\n" + state() + "\n\n").toByteArray())
        o.flush()
        val w = where
        ui.post {
            Toast.makeText(
                c,
                L.t("Log kaydediliyor: ", "Logging to: ", "Journal : ") + w,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun nextId(): Int = ++seq
}
