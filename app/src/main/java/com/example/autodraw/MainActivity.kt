package com.example.autodraw

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.exifinterface.media.ExifInterface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private val BG = 0xFF0E0E12.toInt()
    private val CARD = 0xFF17171C.toInt()
    private val FIELD = 0xFF222228.toInt()
    private val LINE = 0xFF2C2C34.toInt()
    private val ACCENT = 0xFF8B5CF6.toInt()
    private val ACCENT_SOFT = 0xFF2A2144.toInt()
    private val ACCENT_TEXT = 0xFFC4B5FD.toInt()
    private val TEXT = 0xFFF2F2F5.toInt()
    private val SUB = 0xFF9B9BA5.toInt()
    private val GOOD = 0xFF34D399.toInt()
    private val WARN = 0xFFF59E0B.toInt()
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private var bitmap: Bitmap? = null
    private var gen = 0

    private var mode = 2          // 0 lines, 1 shading, 2 mixed, 3 color
    private var darkBg = true
    private var detailP = 40
    private var edgeP = 40
    private var spacingP = 25
    private var toneP = 50
    private var speedP = 30
    private var colorsN = 5       // Color: number of colors (3..8)
    @Volatile private var brushP = 2   // Color: brush thickness = line spacing (screen px, 2..40)
    private var fillGen = 0
    private var statusText = ""
    private var autoTune = true
    private var advOpen = false

    /** Heavy calculations run in order on a single background thread; stale requests are skipped. */
    private val worker = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).apply {
        allowCoreThreadTimeOut(true)
    }
    private var scroll: ScrollView? = null
    private var originalHint: View? = null
    private var serviceBadge: TextView? = null

    private lateinit var original: ImageView
    private lateinit var preview: StrokePreview
    private lateinit var previewMini: StrokePreview

    private fun refreshPreviews() {
        preview.refresh()
        if (::previewMini.isInitialized) previewMini.refresh()
    }
    private lateinit var info: TextView
    private lateinit var edgeBox: View
    private lateinit var shadeBox: View
    private lateinit var colorBox: View
    private var selectBg: ((Int) -> Unit)? = null

    private val pick = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) loadImage(uri)
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DrawLog.init(this)
        DrawLog.log("APP START " + DrawLog.deviceInfo() + " | " + DrawLog.state())
        L.init(this)
        DrawState.speed = DrawState.speedFor(speedP)
        DrawState.brushPx = brushP.toFloat()
        buildUi()
    }

    // ---------- UI helpers ----------

    private fun rounded(color: Int, r: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun ripple(color: Int, r: Int, stroke: Int? = null): Drawable =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), rounded(color, r, stroke), null)

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, 20, LINE)
        setPadding(dp(18), dp(16), dp(18), dp(18))
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(14) }
    }

    private fun cardHeader(num: Int, title: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        row.addView(TextView(this).apply {
            text = num.toString()
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ACCENT_TEXT)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ACCENT_SOFT)
            }
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(10) })
        row.addView(TextView(this).apply {
            text = title
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT)
        })
        return row
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        typeface = MEDIUM
        setTextColor(TEXT)
        setPadding(0, dp(16), 0, dp(8))
    }

    private fun hint(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setLineSpacing(0f, 1.15f)
        setTextColor(SUB)
        setPadding(0, dp(6), 0, 0)
    }

    private fun pill(text: String, fg: Int, bgc: Int) = TextView(this).apply {
        this.text = text
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(fg)
        background = rounded(bgc, 10)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        background = if (primary) ripple(ACCENT, 14) else ripple(FIELD, 14, LINE)
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(52)).apply { topMargin = dp(12) }
    }

    private fun segmented(
        opts: List<String>,
        selected: Int,
        onSelect: (Int) -> Unit
    ): Pair<LinearLayout, (Int) -> Unit> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(FIELD, 12, LINE)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val tvs = ArrayList<TextView>()
        fun paint(sel: Int) {
            tvs.forEachIndexed { i, t ->
                t.background = if (i == sel) rounded(ACCENT, 9) else null
                t.setTextColor(if (i == sel) Color.WHITE else SUB)
                t.typeface = if (i == sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        opts.forEachIndexed { i, s ->
            val t = TextView(this).apply {
                text = s
                gravity = Gravity.CENTER
                textSize = 13.5f
                setPadding(dp(4), dp(10), dp(4), dp(10))
                setOnClickListener { paint(i); onSelect(i) }
            }
            tvs.add(t)
            box.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        paint(selected)
        return Pair(box, { i: Int -> paint(i) })
    }

    private fun switchRow(title: String, desc: String?, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(2))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 14f
            typeface = MEDIUM
            setTextColor(TEXT)
        })
        if (desc != null) {
            texts.addView(TextView(this).apply {
                text = desc
                textSize = 12f
                setTextColor(SUB)
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f).apply { rightMargin = dp(12) })
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        row.addView(SwitchCompat(this).apply {
            isChecked = checked
            thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, 0xFFB0B0BA.toInt()))
            trackTintList = ColorStateList(states, intArrayOf(ACCENT, 0xFF3A3A44.toInt()))
            setOnCheckedChangeListener { _, c -> onChange(c) }
        })
        return row
    }

    /** A slider with the title on the left and a live value badge on the right (lo..hi). */
    private fun slider(
        title: String,
        valueText: (Int) -> String,
        lo: Int,
        hi: Int,
        initial: Int,
        onStop: ((Int) -> Unit)?,
        onLive: ((Int) -> Unit)? = null
    ): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, dp(2))
        }
        head.addView(TextView(this).apply {
            text = title
            textSize = 14f
            typeface = MEDIUM
            setTextColor(TEXT)
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        val chip = pill(valueText(initial), ACCENT_TEXT, ACCENT_SOFT)
        head.addView(chip)
        box.addView(head)
        box.addView(SeekBar(this).apply {
            max = hi - lo
            progress = initial - lo
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF3A3A44.toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    chip.text = valueText(p + lo)
                    if (fromUser) onLive?.invoke(p + lo)
                }

                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {
                    onStop?.invoke(s.progress + lo)
                }
            })
        })
        return box
    }

    private fun sliderGroup(
        label: String,
        initial: Int,
        onStop: ((Int) -> Unit)?,
        onChange: ((Int) -> Unit)? = null
    ) = slider(label, { "$it%" }, 0, 100, initial, onStop, onChange)

    private fun valueSlider(
        title: String,
        fmt: (Int) -> String,
        lo: Int,
        hi: Int,
        initial: Int,
        onStop: (Int) -> Unit
    ) = slider(title, fmt, lo, hi, initial, onStop)

    /** A section that opens and closes when you tap the title. */
    private fun collapsible(title: String, open: Boolean, onToggle: (Boolean) -> Unit, content: View): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = TextView(this).apply {
            textSize = 14f
            typeface = MEDIUM
            setTextColor(ACCENT_TEXT)
            setPadding(0, dp(18), 0, dp(4))
        }
        var state = open
        fun sync() {
            head.text = (if (state) "▾  " else "▸  ") + title
            content.visibility = if (state) View.VISIBLE else View.GONE
        }
        sync()
        head.setOnClickListener {
            state = !state
            sync()
            onToggle(state)
        }
        box.addView(head)
        box.addView(content)
        return box
    }

    private fun setupRow(title: String, desc: String, trailing: View?, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ripple(FIELD, 14, LINE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 14.5f
            typeface = MEDIUM
            setTextColor(TEXT)
        })
        texts.addView(TextView(this).apply {
            text = desc
            textSize = 12f
            setTextColor(SUB)
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f).apply { rightMargin = dp(10) })
        row.addView(trailing ?: TextView(this).apply {
            text = "›"
            textSize = 24f
            setTextColor(SUB)
        })
        return row
    }

    private fun updateService() {
        val on = DrawService.instance != null
        serviceBadge?.apply {
            text = if (on) L.t("Açık", "On", "Activé") else L.t("Kapalı", "Off", "Désactivé")
            setTextColor(if (on) GOOD else WARN)
            background = rounded(if (on) 0x2234D399 else 0x22F59E0B, 10)
        }
    }

    private fun updateGroups() {
        edgeBox.visibility = if (mode == 0 || mode == 2) View.VISIBLE else View.GONE
        shadeBox.visibility = if (mode == 1 || mode == 2) View.VISIBLE else View.GONE
        colorBox.visibility = if (mode == 3) View.VISIBLE else View.GONE
    }

    // ---------- Build the screen ----------

    private fun buildUi() {
        val keepScroll = scroll?.scrollY ?: 0
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(112))
        }

        // Title + language
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "✎"
            gravity = Gravity.CENTER
            textSize = 22f
            setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(ACCENT, 0xFF6D28D9.toInt())
            ).apply { cornerRadius = dp(14).toFloat() }
        }, LinearLayout.LayoutParams(dp(46), dp(46)).apply { rightMargin = dp(12) })
        header.addView(TextView(this).apply {
            text = "AutoDraw"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT)
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        val (langSeg, _) = segmented(listOf("TR", "EN", "FR"), L.lang) { i ->
            L.set(this, i)
            root.post { buildUi() }
        }
        header.addView(langSeg, LinearLayout.LayoutParams(dp(132), WRAP))
        root.addView(header)
        root.addView(TextView(this).apply {
            text = L.t(
                "Resmi seç, Instagram'ın çizim ekranında senin yerine çizsin.",
                "Pick an image and let it draw itself on Instagram's draw screen.",
                "Choisissez une image et laissez-la se dessiner sur l'écran de dessin d'Instagram."
            )
            textSize = 14f
            setLineSpacing(0f, 1.1f)
            setTextColor(SUB)
            setPadding(0, dp(12), 0, dp(2))
        })

        // 1 - Resim
        val c1 = card()
        c1.addView(cardHeader(1, L.t("Resim", "Image", "Image")))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        original = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(FIELD, 14)
            bitmap?.let { setImageBitmap(it) }
        }
        val emptyHint = TextView(this).apply {
            text = L.t("Henüz\nresim yok", "No image\nyet", "Pas encore\nd'image")
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(SUB)
            visibility = if (bitmap == null) View.VISIBLE else View.GONE
        }
        originalHint = emptyHint
        val origFrame = FrameLayout(this)
        origFrame.addView(original, FrameLayout.LayoutParams(MATCH, MATCH))
        origFrame.addView(emptyHint, FrameLayout.LayoutParams(MATCH, MATCH))
        preview = StrokePreview(this)
        fun tile(v: View, cap: String) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(v, LinearLayout.LayoutParams(MATCH, dp(190)))
            addView(TextView(context).apply {
                text = cap
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(SUB)
                setPadding(0, dp(6), 0, 0)
            })
        }
        row.addView(tile(origFrame, L.t("Orijinal", "Original", "Original")),
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { rightMargin = dp(6) })
        row.addView(tile(preview, L.t("Çizim önizleme", "Draw preview", "Aperçu du dessin")),
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(6) })
        c1.addView(row)
        info = TextView(this).apply {
            text = if (statusText.isEmpty()) L.t("Henüz resim seçilmedi", "No image yet", "Aucune image choisie") else statusText
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(TEXT)
            background = rounded(FIELD, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        c1.addView(info, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        c1.addView(button(
            if (bitmap == null) L.t("Resim seç", "Choose image", "Choisir une image") else L.t("Resmi değiştir", "Change image", "Changer d'image"),
            true
        ) { pick.launch("image/*") })
        root.addView(c1)

        // 2 - Ayarlar
        val c2 = card()
        c2.addView(cardHeader(2, L.t("Ayarlar", "Settings", "Réglages")))
        c2.addView(switchRow(
            L.t("Otomatik ayar", "Auto settings", "Réglage auto"),
            L.t("Ayarlar resme göre seçilir", "Picks settings from the image", "Choisit les réglages d'après l'image"),
            autoTune
        ) { on ->
            autoTune = on
            if (on) bitmap?.let { b -> root.post { applyAuto(b) } }
        })
        c2.addView(label(L.t("Çizim tarzı", "Drawing style", "Style de dessin")))
        val (modeSeg, _) = segmented(
            listOf(L.t("Çizgi", "Lines", "Lignes"), L.t("Gölge", "Shading", "Ombres"), L.t("Karma", "Mixed", "Mixte"), L.t("Renkli", "Color", "Couleur")), mode
        ) { i ->
            mode = i
            updateGroups()
            recompute()
        }
        c2.addView(modeSeg)

        c2.addView(label(L.t("Instagram arka planı", "Instagram background", "Fond d'Instagram")))
        val (bgSeg, bgSelect) = segmented(
            listOf(L.t("Koyu", "Dark", "Sombre"), L.t("Açık", "Light", "Clair")),
            if (darkBg) 0 else 1
        ) { i ->
            darkBg = i == 0
            recompute()
        }
        selectBg = bgSelect
        c2.addView(bgSeg)
        c2.addView(hint(L.t(
            "Koyu: açık alanlar çizilir · Açık: koyu alanlar çizilir",
            "Dark: light parts drawn · Light: dark parts drawn",
            "Sombre : les zones claires sont dessinées · Clair : les zones sombres sont dessinées"
        )))

        c2.addView(sliderGroup(L.t("Detay (çözünürlük)", "Detail (resolution)", "Détail (résolution)"), detailP,
            { detailP = it; recompute() }))

        edgeBox = sliderGroup(L.t("Kenar miktarı", "Edge amount", "Quantité de contours"), edgeP,
            { edgeP = it; recompute() })
        c2.addView(edgeBox)

        val sBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sBox.addView(sliderGroup(L.t("Tarama sıklığı", "Hatch density", "Densité des hachures"),
            100 - spacingP * 100 / 100, { spacingP = 100 - it; recompute() }))
        sBox.addView(sliderGroup(L.t("Gölge miktarı", "Shading amount", "Quantité d'ombre"), toneP,
            { toneP = it; recompute() }))
        shadeBox = sBox
        c2.addView(shadeBox)

        val cBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cBox.addView(valueSlider(L.t("Renk sayısı", "Number of colors", "Nombre de couleurs"), { "$it" }, 3, 12, colorsN) {
            colorsN = it
            recompute()
        })
        cBox.addView(label(L.t("Renk seçimi", "Color picking", "Choix des couleurs")))
        val (pickSeg, _) = segmented(
            listOf(L.t("Otomatik (palet tara)", "Auto (scan palette)", "Auto (analyse de la palette)"), L.t("Elle", "Manual", "Manuel")),
            if (DrawState.autoPick) 0 else 1
        ) { i -> DrawState.autoPick = i == 0 }
        cBox.addView(pickSeg)
        cBox.addView(label(L.t("Ton seçimi", "Shade picking", "Choix des tons")))
        val (shadeSeg, _) = segmented(
            listOf(
                L.t("Uzun basış (tam renk)", "Long-press (exact)", "Appui long (exact)"),
                L.t("Sadece palet", "Palette only", "Palette seule")
            ),
            if (DrawState.shadePick) 0 else 1
        ) { i -> DrawState.shadePick = i == 0 }
        cBox.addView(shadeSeg)
        cBox.addView(valueSlider(L.t("Fırça kalınlığı", "Brush thickness", "Épaisseur du pinceau"), { "$it px" }, 2, 40, brushP) {
            brushP = it
            DrawState.brushPx = it.toFloat()
            refill()
        })
        cBox.addView(collapsible(
            L.t("Fırça px'i nasıl ölçülür?", "How to measure brush px?", "Comment mesurer les px du pinceau ?"), false, {},
            hint(L.t(
                "Instagram'da kalem boyunu seç, çizim kutusunun sol altındaki ÖLÇ düğmesine bas. Uygulama kutunun ortasına kısa bir test çizgisi çizip kalınlığını ekran görüntüsünden ölçer ve fırçayı otomatik ayarlar. Sonra Instagram'da geri al ile test çizgisini sil.",
                "Pick the pen size in Instagram, then tap MEASURE at the bottom-left of the draw box. The app draws a short test line in the middle of the box, measures its thickness from a screenshot and sets the brush automatically. Then undo the test line in Instagram.",
                "Choisissez la taille du stylo dans Instagram, puis touchez MESURER en bas à gauche du cadre de dessin. L'application trace un court trait de test au milieu du cadre, mesure son épaisseur à partir d'une capture d'écran et règle le pinceau automatiquement. Annulez ensuite le trait de test dans Instagram."
            ))
        ))
        cBox.addView(valueSlider(
            L.t("Sadeleştirme", "Simplify", "Simplification"), { "$it" }, 1, 8, DrawState.simplify
        ) {
            DrawState.simplify = it
            refill()
        })
        cBox.addView(hint(L.t(
            "1 = tüm detay, yüksek = daha hızlı. Küçük leke ve ince parçalar silinir (göz parıltısı gibi açık noktalar korunur). Aşağıdaki önizleme kaydırıcıyla birlikte canlı değişir.",
            "1 = full detail, higher = faster. Small specks and thin bits are removed (bright spots such as eye highlights are kept). The preview below updates live with the slider.",
            "1 = tous les détails, plus haut = plus rapide. Les petites taches et parties fines sont supprimées (les points lumineux comme les reflets des yeux sont conservés). L'aperçu ci-dessous se met à jour en direct."
        )))
        cBox.addView(switchRow(
            L.t("Yüz detayı (otomatik)", "Face detail (auto)", "Détail du visage (auto)"),
            L.t("Anime yüzü bulunursa yüz ayrı paletle, ekran çözünürlüğünde ve üstüne çizilir; geri kalan biraz kabalaşır.",
                "If an anime face is found it is drawn on top with its own palette at screen resolution; the rest gets slightly coarser.",
                "Si un visage anime est trouvé, il est dessiné par-dessus avec sa propre palette en pleine résolution ; le reste est un peu plus grossier."),
            DrawState.faceOn
        ) { c ->
            DrawState.faceOn = c
            recompute()
        })
        previewMini = StrokePreview(this)
        cBox.addView(previewMini, LinearLayout.LayoutParams(MATCH, dp(240)).apply { topMargin = dp(8) })
        colorBox = cBox
        c2.addView(colorBox)

        c2.addView(sliderGroup(
            L.t("Çizim hızı", "Draw speed", "Vitesse de dessin"), speedP,
            { if (mode == 3) refill() }   // bridge/zigzag decisions depend on speed: recompute on release
        ) {
            speedP = it
            DrawState.speed = DrawState.speedFor(it)
            updateInfo()
        })

        val adv = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        adv.addView(switchRow(
            L.t("Toplu çizim", "Batch drawing", "Dessin groupé"),
            L.t("Birçok çizgiyi tek harekette gönderir, çok daha hızlı", "Several strokes per gesture, much faster", "Plusieurs traits par geste, bien plus rapide"),
            DrawState.batch
        ) { on ->
            DrawState.batch = on
            if (mode == 3) refill() else updateInfo()
        })
        adv.addView(label(L.t("Turbo", "Turbo", "Turbo")))
        val (turboSeg, _) = segmented(
            listOf(L.t("Kapalı", "Off", "Désactivé"), "1", "2", "3"), DrawState.turbo
        ) { i ->
            DrawState.turbo = i
            updateInfo()
        }
        adv.addView(turboSeg)
        adv.addView(hint(L.t(
            "1 = kısa beklemeler · 2 = + köşe süresi kısa, 1,5× hız · 3 = en hızlı. Çizgiler eksik ya da bozuk çıkarsa bir kademe düşür.",
            "1 = shorter waits · 2 = + shorter corner time, 1.5x speed · 3 = fastest. If lines come out missing or broken, go down one level.",
            "1 = attentes plus courtes · 2 = + temps de coin réduit, vitesse ×1,5 · 3 = le plus rapide. Si des traits manquent ou sont cassés, baissez d'un niveau."
        )))
        adv.addView(hint(L.t(
            "Adaptif hız (otomatik, ayrı ayar yok): her grup çizildikten sonra uygulama ekranı kontrol eder. Telefon çizgileri iptal edip eksik bırakırsa kendiliğinden yavaşlar; iki grup temiz giderse tekrar hızlanır (en çok 1,6×). Turbo yalnızca başlangıç hızını ve bekleme sürelerini kısaltır.",
            "Adaptive speed (automatic, no setting): after each group the app checks the screen. If the phone cancels strokes and leaves gaps it slows down by itself; after two clean groups it speeds up again (up to 1.6x). Turbo only shortens the starting speed and waits.",
            "Vitesse adaptative (automatique, sans réglage) : après chaque groupe l'app vérifie l'écran. Si le téléphone annule des traits et laisse des trous, elle ralentit seule ; après deux groupes propres elle réaccélère (jusqu'à ×1,6). Turbo ne raccourcit que la vitesse de départ et les attentes."
        )))
        adv.addView(label(L.t("Ek detay bölgeleri (el, kordon...)", "Extra detail areas (hands, laces...)", "Zones de détail supplémentaires (mains, lacets...)")))
        val (detSeg, _) = segmented(
            listOf(L.t("Kapalı", "Off", "Désactivé"), "1", "2", "3"), DrawState.detailRois.coerceIn(0, 3)
        ) { i ->
            if (DrawState.detailRois != i) {
                DrawState.detailRois = i
                if (mode == 3) recompute()
            }
        }
        adv.addView(detSeg)
        adv.addView(hint(L.t(
            "Ana haritada en çok bozulan yerler (parmaklar, kordon, yazı) ekran çözünürlüğünde ayrıca çizilir. Her bölge yaklaşık %3-5 daha fazla çizgi ve ~20-30 sn ekler; 3 en detaylı, Kapalı en hızlı.",
            "The places that suffer most in the main map (fingers, laces, text) are drawn separately at screen resolution. Each area adds about 3-5% more strokes and ~20-30 s; 3 = most detail, Off = fastest.",
            "Les endroits les plus dégradés de la carte principale (doigts, lacets, texte) sont redessinés séparément en pleine résolution. Chaque zone ajoute env. 3-5 % de traits et ~20-30 s ; 3 = le plus détaillé, Désactivé = le plus rapide."
        )))
        adv.addView(hint(L.t(
            "Sadeleştirme ayarı küçük ve renkçe birbirine çok yakın lekeleri önce siler (gözde en az fark edilenler); belirgin renk farkı olan ince şeritler (kordon, bilek bandı) korunur.",
            "The simplify setting removes small blobs of very similar colour first (the least noticeable); thin strips with clear colour contrast (laces, wrist bands) are kept.",
            "Le réglage de simplification supprime d'abord les petites taches de couleur très proche (les moins visibles) ; les fines bandes bien contrastées (lacets, poignets) sont conservées."
        )))
        c2.addView(collapsible(L.t("Gelişmiş", "Advanced", "Avancé"), advOpen, { advOpen = it }, adv))
        updateGroups()
        root.addView(c2)

        // 3 - Setup
        val c3 = card()
        c3.addView(cardHeader(3, L.t("Hazırlık", "Setup", "Préparation")))
        c3.addView(setupRow(
            L.t("Kısıtlı ayarlara izin ver", "Allow restricted settings", "Autoriser les paramètres restreints"),
            L.t("Uygulama bilgisi › ⋮ › Kısıtlı ayarlara izin ver", "App info › ⋮ › Allow restricted settings", "Infos sur l'appli › ⋮ › Autoriser les paramètres restreints"),
            null
        ) {
            Toast.makeText(
                this,
                L.t("Sağ üstte ⋮ > Kısıtlı ayarlara izin ver", "Top right ⋮ > Allow restricted settings", "En haut à droite ⋮ > Autoriser les paramètres restreints"),
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        })
        serviceBadge = pill("", GOOD, 0x2234D399)
        c3.addView(setupRow(
            L.t("Erişilebilirlik servisi", "Accessibility service", "Service d'accessibilité"),
            L.t("Listeden AutoDraw'i aç", "Turn on AutoDraw in the list", "Activez AutoDraw dans la liste"),
            serviceBadge
        ) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        updateService()
        c3.addView(label(L.t("Nasıl çalışır?", "How it works", "Comment ça marche")))
        c3.addView(TextView(this).apply {
            text = L.t(
                "1. Alt çubuktaki düğmeyle alanı göster ve Instagram'ı aç\n2. Çiz ekranına gir ve kalemi seç\n3. Kutuyu ayarla ve ÇİZ'e bas\nDurdurmak için ses kısma tuşuna bas.",
                "1. Tap the bottom button to show the area and open Instagram\n2. Open the draw screen and pick a pen\n3. Adjust the box and tap DRAW\nPress volume down to stop.",
                "1. Touchez le bouton du bas pour afficher la zone et ouvrir Instagram\n2. Ouvrez l'écran de dessin et choisissez un stylo\n3. Ajustez le cadre et touchez DESSINER\nAppuyez sur volume bas pour arrêter."
            )
            textSize = 13f
            setLineSpacing(0f, 1.25f)
            setTextColor(SUB)
        })
        c3.addView(collapsible(
            L.t("Renkli mod ayrıntıları", "Color mode details", "Détails du mode couleur"), false, {},
            hint(L.t(
                "'Otomatik' seçiliyse uygulama Instagram'ın alttaki renk paletini ekran görüntüsüyle tarar, resme en yakın palet renklerini kendisi seçer ve dokunur (çizim kutusu paletin üstüne binmemeli). 'Elle' seçiliyse her katmandan önce durur: rengi sen seçip Devam'a basarsın.",
                "With 'Auto', the app screenshots Instagram's color palette, picks the closest palette colors for your image and taps them itself (keep the box clear of the palette). With 'Manual' it pauses before each layer: pick the color yourself and tap Continue.",
                "Avec « Auto », l'application capture la palette de couleurs d'Instagram, choisit les couleurs les plus proches de votre image et les touche elle-même (le cadre ne doit pas recouvrir la palette). Avec « Manuel », elle s'arrête avant chaque couche : choisissez la couleur vous-même, puis touchez Continuer."
            ))
        ))
        root.addView(c3)

        // Bottom fixed bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x000E0E12, BG, BG)
            )
        }
        bar.addView(button(L.t("Alanı göster ve Instagram'ı aç", "Show area and open Instagram", "Afficher la zone et ouvrir Instagram"), true) {
            showArea()
        })

        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        scroll = sv
        val frame = FrameLayout(this).apply { setBackgroundColor(BG) }
        frame.addView(sv, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(bar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        setContentView(frame)
        sv.post { sv.scrollTo(0, keepScroll) }

        refreshPreviews()
    }

    private fun showArea() {
        val svc = DrawService.instance
        if (svc == null) {
            Toast.makeText(
                this, L.t("Önce erişilebilirlik servisini aç", "Enable the accessibility service first", "Activez d'abord le service d'accessibilité"),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!DrawState.hasContent()) {
            Toast.makeText(this, L.t("Önce bir resim seç", "Choose an image first", "Choisissez d'abord une image"), Toast.LENGTH_LONG).show()
            return
        }
        svc.showOverlay()
        packageManager.getLaunchIntentForPackage("com.instagram.android")?.let { startActivity(it) }
    }

    // ---------- Image loading and calculation ----------

    private fun loadImage(uri: Uri) {
        info.text = L.t("Hesaplanıyor…", "Calculating…", "Calcul en cours…")
        DrawLog.log("LOADIMAGE start uri=$uri")
        worker.execute {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (max(bounds.outWidth, bounds.outHeight) / sample > 1200) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    // Photos in a wide color gamut (Display P3 etc.) are converted to sRGB: so colors are the same everywhere
                    inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                }
                var bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    ?: throw java.io.IOException("unreadable")
                val orientation = contentResolver.openInputStream(uri)?.use {
                    ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                } ?: ExifInterface.ORIENTATION_NORMAL
                // All EXIF orientations including mirrored ones (FLIP/TRANSPOSE/TRANSVERSE): if missing, the image comes out sideways / upside down / mirrored
                val mtx = Matrix()
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> mtx.postRotate(90f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> mtx.postRotate(180f)
                    ExifInterface.ORIENTATION_ROTATE_270 -> mtx.postRotate(270f)
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> mtx.postScale(-1f, 1f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> mtx.postScale(1f, -1f)
                    ExifInterface.ORIENTATION_TRANSPOSE -> { mtx.postRotate(90f); mtx.postScale(-1f, 1f) }
                    ExifInterface.ORIENTATION_TRANSVERSE -> { mtx.postRotate(270f); mtx.postScale(-1f, 1f) }
                    else -> {}
                }
                if (!mtx.isIdentity) {
                    val rot = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mtx, true)
                    if (rot !== bmp) bmp.recycle()
                    bmp = rot
                }
                val ready = bmp
                runOnUiThread { if (!isDestroyed) onImageLoaded(ready) }
            } catch (e: Throwable) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        L.t("Resim açılamadı: ", "Could not open image: ", "Impossible d'ouvrir l'image : ") +
                            (e.message ?: e.javaClass.simpleName),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun onImageLoaded(bmp: Bitmap) {
        bitmap = bmp
        original.setImageBitmap(bmp)
        originalHint?.visibility = View.GONE
        if (autoTune) {
            applyAuto(bmp)
        } else {
            darkBg = ImageTracer.isDark(bmp)
            selectBg?.invoke(if (darkBg) 0 else 1)
            recompute()
        }
    }

    /** Looks at the image, picks all the settings itself, refreshes the UI and calculates. */
    private fun applyAuto(bmp: Bitmap) {
        // The Instagram background and brush thickness depend not on the image but on the user's real setting in Instagram:
        // otomatik ayar bunlara dokunmaz.
        val r = AutoTune.analyze(bmp, darkBg)
        mode = r.mode
        detailP = r.detail
        edgeP = r.edge
        spacingP = r.spacing
        toneP = r.tone
        colorsN = r.colors
        DrawState.simplify = r.simplify
        buildUi()
        val names = listOf(L.t("Çizgi", "Lines", "Lignes"), L.t("Gölge", "Shading", "Ombres"), L.t("Karma", "Mixed", "Mixte"), L.t("Renkli", "Color", "Couleur"))
        Toast.makeText(
            this,
            L.t("Otomatik ayar: ", "Auto settings: ", "Réglage auto : ") + names[r.mode] +
                if (r.mode == 3) " · ${r.colors} " + L.t("renk", "colors", "couleurs") else "",
            Toast.LENGTH_SHORT
        ).show()
        recompute()
    }

    /** Generates the fill at the default box for the main-screen preview and the time estimate: [boxW, boxH, fitW, fitH]. */
    private fun boxFor(cl: ColorLayers): FloatArray = boxForDims(cl.w, cl.h)

    private fun boxForDims(w: Int, h: Int): FloatArray {
        val dm = resources.displayMetrics
        val bw = dm.widthPixels * 0.7f
        val asp = w.toFloat() / h
        val bh = (bw / asp).coerceIn(300f, dm.heightPixels * 0.7f)
        val sc = min(bw / w, bh / h)
        return floatArrayOf(bw, bh, w * sc, h * sc)
    }

    private fun applyFill(fill: List<List<List<PointF>>>, box: FloatArray, brush: Int) {
        val tAp = System.nanoTime()
        DrawState.previewFill = fill
        DrawState.previewFitW = box[2]
        DrawState.previewFitH = box[3]
        DrawState.previewBrush = brush.toFloat()
        DrawState.brushPx = brush.toFloat()
        refreshPreviews()
        DrawService.instance?.refreshOverlay()
        updateInfo()
        DrawLog.log("APPLY ui-thread ${DrawLog.ms(tAp)}ms strokes=${ColorFill.countStrokes(fill)} info='${info.text}'")
    }

    /** Only the brush changed: labels are the same, regenerate the fill. */
    /** If the brush was changed by MEASURE in the draw box (in the service), syncs the slider when returning to the screen. */
    override fun onResume() {
        super.onResume()
        updateService()
        // Auto brush sync from MEASURE disabled: the thickness slider is only changed by hand.
        // The slider value is pushed back so drawing always uses it.
        DrawState.brushPx = brushP.toFloat()
    }

    private fun refill() {
        val cl = DrawState.layers ?: return
        if (mode != 3) return
        val my = ++fillGen
        val brush = brushP
        worker.execute {
            if (my != fillGen) return@execute
            try {
                val box = boxFor(cl)
                val tRf = System.nanoTime()
                val fc = DrawState.faceLayers
                var fill = ColorFill.generate(cl, box[2], box[3], brush.toFloat(), ColorFill.strokeCap(brush.toFloat()), ColorFill.linkRows(), DrawState.mainSimplify(fc != null && DrawState.faceRect != null))
                val fr = DrawState.faceRect
                var faceFill: List<List<List<PointF>>>? = null
                if (fc != null && fr != null) {
                    faceFill = ColorFill.generate(fc, fr.width() * box[2], fr.height() * box[3], brush.toFloat(), ColorFill.strokeCap(brush.toFloat()), ColorFill.linkRows(), 1, ColorFill.faceMask(fc))
                    fill = fill.map { ColorFill.clipOutside(it, ColorFill.faceInner(fr)) }
                }
                var dFill: List<List<List<List<PointF>>>> = emptyList()
                val dp = DrawState.detail
                if (dp.isNotEmpty()) {
                    fill = ColorFill.clipMain(fill, dp.map { it.rect })
                    dFill = dp.map { ColorFill.detailFill(it, box[2], box[3], brush.toFloat()) }
                }
                DrawLog.log("REFILL brush=$brush ${DrawLog.ms(tRf)}ms strokes=${ColorFill.countStrokes(fill)} face=${faceFill?.let { ColorFill.countStrokes(it) } ?: 0}")
                runOnUiThread {
                    if (my != fillGen || DrawState.layers !== cl || mode != 3) return@runOnUiThread
                    DrawState.facePreviewFill = faceFill
                    DrawState.detailFill = dFill
                    applyFill(fill, box, brush)
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    DrawLog.log("ERR " + android.util.Log.getStackTraceString(e))
                        Toast.makeText(this, L.t("Hata: ", "Error: ", "Erreur : ") + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun updateInfo() {
        if (mode != 3) return
        val cl = DrawState.layers ?: return
        val fill = DrawState.previewFill ?: return
        var sec = ColorFill.estimateSeconds(fill, DrawState.previewFitW, DrawState.previewFitH, DrawState.speed)
        var strokeTotal = ColorFill.countStrokes(fill)
        var colorTxt = "${cl.fillCount}"
        val fc = DrawState.faceLayers
        val fr = DrawState.faceRect
        val ff = DrawState.facePreviewFill
        if (fc != null && fr != null && ff != null) {
            sec += ColorFill.estimateSeconds(ff, fr.width() * DrawState.previewFitW, fr.height() * DrawState.previewFitH, DrawState.speed)
            strokeTotal += ColorFill.countStrokes(ff)
            colorTxt += "+${fc.fillCount}"
        }
        val dpv = DrawState.detail
        val dfv = DrawState.detailFill
        for (i in dpv.indices) {
            if (i >= dfv.size) break
            sec += ColorFill.estimateSeconds(dfv[i], dpv[i].rect.width() * DrawState.previewFitW, dpv[i].rect.height() * DrawState.previewFitH, DrawState.speed)
            strokeTotal += ColorFill.countStrokes(dfv[i])
            colorTxt += "+${dpv[i].cl.fillCount}"
        }
        var t = "$colorTxt " + L.t("renk", "colors", "couleurs") + " · " +
            strokeTotal + " " + L.t("çizgi", "strokes", "traits") + " · " + ColorFill.formatTime(sec)
        if (sec > 480) {
            t += "\n" + L.t(
                "Uzun sürer: fırçayı kalınlaştır veya renk sayısını azalt.",
                "Long run: use a thicker brush or fewer colors.",
                "Dessin long : utilisez un pinceau plus épais ou moins de couleurs."
            )
        }
        statusText = t
        info.text = t
    }

    private var faceCacheBmp: Bitmap? = null
    private var faceCache: RectF? = null

    /** Face box (cached; called on the worker thread). */
    private fun faceFor(bmp: Bitmap): RectF? {
        if (faceCacheBmp === bmp) return faceCache
        val r = FaceDetect.detect(applicationContext, bmp)
        faceCacheBmp = bmp
        faceCache = r
        return r
    }

    /**
     * Region for the face second pass (0..1 in image space): ~1.5x the face box (hair + neck). Not used if the face is already very large (wider than
     * ~46% of the image) or very small (<6%, false-positive risk).
     */
    private fun roiFor(face: RectF?, bw: Int, bh: Int): RectF? {
        if (face == null) return null
        val fwn = face.width()
        if (fwn < 0.04f || fwn > 0.38f) return null
        val wpx = fwn * bw
        val cx = (face.left + face.right) / 2f * bw
        val cy = (face.top + face.bottom) / 2f * bh
        val s = 1.5f * wpx
        val x0 = max(0f, cx - s / 2f)
        val y0 = max(0f, cy - s / 2f)
        val x1 = min(bw.toFloat(), cx + s / 2f)
        val y1 = min(bh.toFloat(), cy + s / 2f)
        if (x1 - x0 < 48f || y1 - y0 < 48f) return null
        val r = RectF(x0 / bw, y0 / bh, x1 / bw, y1 / bh)
        if (r.width() * r.height() > 0.45f) return null
        return r
    }

    private fun recompute() {
        val bmp = bitmap ?: return
        val my = ++gen
        info.text = L.t("Hesaplanıyor…", "Calculating…", "Calcul en cours…")
        DrawLog.log("RECOMPUTE gen=$my mode=$mode colors=$colorsN detail=$detailP brushP=$brushP | " + DrawLog.settings())

        if (mode == 3) {
            val n = colorsN
            DrawState.maxColors = n
            // v37: above 70 the curve steepens: detail 100 -> 790 (screen box resolution ~504x787). Offline test: map 500 -> 787
            // brings out eyes/brows/iris on a face; strokes 10326 -> ~12900 (+25%). 70 and below use the old curve (200+3*d).
            val maxSide0 = if (detailP <= 70) 200 + detailP * 3 else 410 + ((detailP - 70) * 12.7f).toInt()
            val dark = darkBg
            worker.execute {
                if (my != gen) return@execute
                try {
                    val tA = System.currentTimeMillis()
                    // v38: if a face was found, the face region is drawn separately, at screen resolution and with a local palette.
                    // v41: since the face pass carries the face detail, the main map does not exceed 400 (offline: same ΔE, ~8% fewer strokes).
                    val roi = if (DrawState.faceOn) roiFor(faceFor(bmp), bmp.width, bmp.height) else null
                    val maxSide = if (roi != null) min(maxSide0, DrawState.FACE_MAIN_SIDE) else maxSide0
                    val brush = brushP
                    // v47: the face pass is built AT THE SAME TIME as the main map (independent of each other); total waiting gets shorter.
                    // The screen/source ratio depends only on the aspect ratio, so it can be computed before the main map finishes.
                    val faceTask: java.util.concurrent.FutureTask<ColorLayers?>? = if (roi != null) {
                        val t = java.util.concurrent.FutureTask<ColorLayers?> {
                            try {
                                val x0 = (roi.left * bmp.width).toInt().coerceIn(0, bmp.width - 2)
                                val y0 = (roi.top * bmp.height).toInt().coerceIn(0, bmp.height - 2)
                                val cw = (roi.width() * bmp.width).toInt().coerceIn(2, bmp.width - x0)
                                val ch = (roi.height() * bmp.height).toInt().coerceIn(2, bmp.height - y0)
                                val crop = Bitmap.createBitmap(bmp, x0, y0, cw, ch)
                                val bx = boxForDims(bmp.width, bmp.height)
                                val scr = bx[2] / bmp.width            // ekran pikseli / kaynak pikseli
                                val faceSide = (max(cw, ch) * scr).roundToInt().coerceIn(100, 600)
                                val built = ColorQuant.build(crop, min(8, max(6, n)), faceSide, dark, HybridLabel.FACE_LAMBDA)
                                val r = SkinLines.attach(built)
                                DrawLog.log("FACE roi=%.3f,%.3f,%.3f,%.3f crop=${cw}x$ch map=${built.w}x${built.h} colors=${built.fillCount}".format(roi.left, roi.top, roi.right, roi.bottom))
                                r
                            } catch (e: Throwable) {
                                DrawLog.log("FACE build ERR " + android.util.Log.getStackTraceString(e))
                                null
                            }
                        }
                        Thread(t, "face-build").start()
                        t
                    } else null
                    var cl = ColorQuant.build(bmp, n, maxSide, dark)
                    val clFace: ColorLayers? = faceTask?.get()
                    val tB = System.currentTimeMillis()
                    val faceCl = clFace
                    // v41: if the face pass could not be built the main drawing must not stay coarse: rebuild at full detail
                    if (roi != null && faceCl == null && maxSide != maxSide0) {
                        cl = ColorQuant.build(bmp, n, maxSide0, dark)
                        DrawLog.log("FACE none -> main map rebuilt at full detail maxSide=$maxSide0")
                    }
                    val clMain = cl
                    val boxMain = boxFor(clMain)
                    val faceActive = roi != null && faceCl != null
                    val simpMain = DrawState.mainSimplify(faceActive)
                    val fillRaw = ColorFill.generate(clMain, boxMain[2], boxMain[3], brush.toFloat(), ColorFill.strokeCap(brush.toFloat()), ColorFill.linkRows(), simpMain)
                    var fill = fillRaw
                    var faceFill: List<List<List<PointF>>>? = null
                    if (roi != null && faceCl != null) {
                        faceFill = ColorFill.generate(faceCl, roi.width() * boxMain[2], roi.height() * boxMain[3], brush.toFloat(), ColorFill.strokeCap(brush.toFloat()), ColorFill.linkRows(), 1, ColorFill.faceMask(faceCl))
                        fill = fillRaw.map { ColorFill.clipOutside(it, ColorFill.faceInner(roi)) }
                        DrawLog.log("FACE strokes main ${ColorFill.countStrokes(fillRaw)} -> ${ColorFill.countStrokes(fill)} (outside face region) + face ${ColorFill.countStrokes(faceFill)} mainSide=$maxSide simplify=$simpMain")
                    }
                    // v49: extra detail pass for the region(s) with the highest error (hand, cord...)
                    var passes: List<DetailPass> = emptyList()
                    var passFills: List<List<List<List<PointF>>>> = emptyList()
                    if (DrawState.detailRois > 0) {
                        try {
                            val tD = System.currentTimeMillis()
                            val rects = DetailRoi.pick(bmp, clMain, if (faceActive) roi else null, DrawState.detailRois)
                            val scr = boxMain[2] / bmp.width
                            passes = rects.mapNotNull { r -> DetailRoi.buildPass(bmp, r, n, dark, scr)?.let { DetailPass(it, r) } }
                            passFills = passes.map { ColorFill.detailFill(it, boxMain[2], boxMain[3], brush.toFloat()) }
                            fill = ColorFill.clipMain(fill, passes.map { it.rect })
                            DrawLog.log("DETAIL passes=${passes.size} strokes=${passFills.sumOf { ColorFill.countStrokes(it) }} ${System.currentTimeMillis() - tD}ms")
                        } catch (e: Throwable) {
                            DrawLog.log("DETAIL ERR " + android.util.Log.getStackTraceString(e))
                            passes = emptyList(); passFills = emptyList()
                        }
                    }
                    val passesF = passes
                    val passFillsF = passFills
                    DrawLog.log("CALC build=${tB - tA}ms fill=${System.currentTimeMillis() - tB}ms map=${clMain.w}x${clMain.h} strokes=${ColorFill.countStrokes(fill)}")
                    val faceRoiFinal = if (faceCl != null) roi else null
                    runOnUiThread {
                        if (my != gen) return@runOnUiThread
                        DrawState.faceLayers = faceCl
                        DrawState.faceRect = faceRoiFinal
                        DrawState.facePreviewFill = faceFill
                        DrawState.detail = passesF
                        DrawState.detailFill = passFillsF
                        DrawState.colorMode = true
                        DrawState.layers = clMain
                        DrawState.strokes = emptyList()
                        DrawState.aspect = clMain.w.toFloat() / clMain.h
                        DrawState.darkBg = dark
                        applyFill(fill, boxMain, brush)
                        if (brush != brushP) refill()   // if the brush changed while the calculation was running
                    }
                } catch (e: Throwable) {
                    runOnUiThread {
                        DrawLog.log("ERR " + android.util.Log.getStackTraceString(e))
                        Toast.makeText(this, L.t("Hata: ", "Error: ", "Erreur : ") + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                    }
                }
            }
            return
        }

        val params = ImageTracer.Params(
            maxSide = 100 + detailP * 4,
            mode = mode,
            edgeKeep = 5 + (edgeP * 0.6f).toInt(),
            spacingFrac = 0.008f + spacingP * 0.0003f,
            toneShift = (50 - toneP) / 250f,
            darkBg = darkBg
        )
        worker.execute {
            if (my != gen) return@execute
            try {
                val tTr = System.nanoTime()
                val r = ImageTracer.trace(bmp, params)
                DrawLog.log("TRACE mode=$mode ${DrawLog.ms(tTr)}ms strokes=${r.strokes.size} maxSide=${params.maxSide}")
                runOnUiThread {
                    if (my != gen) return@runOnUiThread
                    DrawState.colorMode = false
                    DrawState.layers = null
                    DrawState.previewFill = null
                    DrawState.faceLayers = null
                    DrawState.faceRect = null
                    DrawState.facePreviewFill = null
                    DrawState.detail = emptyList()
                    DrawState.detailFill = emptyList()
                    DrawState.strokes = r.strokes
                    DrawState.aspect = r.aspect
                    DrawState.darkBg = params.darkBg
                    refreshPreviews()
                    DrawService.instance?.refreshOverlay()
                    val n = r.strokes.size
                    val sec = DrawTiming.estimateLinesSeconds(
                        r.strokes, resources.displayMetrics.widthPixels.toFloat(), resources.displayMetrics.heightPixels.toFloat()
                    )
                    val time = if (sec < 90) "~$sec " + L.t("sn", "s", "s") else "~${sec / 60} " + L.t("dk", "min", "min")
                    statusText = "$n " + L.t("çizgi", "strokes", "traits") + " · " + time
                    info.text = statusText
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    DrawLog.log("ERR " + android.util.Log.getStackTraceString(e))
                        Toast.makeText(this, L.t("Hata: ", "Error: ", "Erreur : ") + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

/** Preview of the lines on the main screen. In color mode, layers are drawn in their own colors. */
class StrokePreview(ctx: android.content.Context) : View(ctx) {
    private val path = Path()
    private val layerPaths = ArrayList<Path>()
    private val layerColors = ArrayList<Int>()
    private val d = ctx.resources.displayMetrics.density
    private val pad = 6f * d
    private val bg = Paint()
    private val bmpPaint = Paint().apply { isFilterBitmap = false }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        refresh()
    }

    fun refresh() {
        path.reset()
        layerPaths.clear()
        layerColors.clear()
        if (width > 0 && height > 0) {
            val f = DrawState.fit(width - 2 * pad, height - 2 * pad)
            val cl = DrawState.layers
            val fill = DrawState.previewFill
            if (DrawState.colorMode) {
                if (cl != null && fill != null) {
                    for (k in fill.indices) {
                        if (k >= cl.count) break
                        val p = Path()
                        for (st in fill[k]) {
                            DrawState.appendStroke(p, st, pad + f.left, pad + f.top, f.width(), f.height())
                        }
                        layerPaths.add(p)
                        layerColors.add(cl.colors[k])
                    }
                    val fc = DrawState.faceLayers
                    val ff = DrawState.facePreviewFill
                    val fr = DrawState.faceRect
                    if (fc != null && ff != null && fr != null) {
                        for (k in ff.indices) {
                            if (k >= fc.count) break
                            val p = Path()
                            for (st in ff[k]) {
                                DrawState.appendStroke(
                                    p, st,
                                    pad + f.left + fr.left * f.width(), pad + f.top + fr.top * f.height(),
                                    f.width() * fr.width(), f.height() * fr.height()
                                )
                            }
                            layerPaths.add(p)
                            layerColors.add(fc.colors[k])
                        }
                    }
                    val dpp = DrawState.detail
                    val dff = DrawState.detailFill
                    for (i in dpp.indices) {
                        if (i >= dff.size) break
                        val pr = dpp[i].rect
                        for (k in dff[i].indices) {
                            if (k >= dpp[i].cl.count) break
                            val p = Path()
                            for (st in dff[i][k]) {
                                DrawState.appendStroke(p, st, pad + f.left + pr.left * f.width(), pad + f.top + pr.top * f.height(), f.width() * pr.width(), f.height() * pr.height())
                            }
                            layerPaths.add(p)
                            layerColors.add(dpp[i].cl.colors[k])
                        }
                    }
                }
            } else {
                for (s in DrawState.strokes) {
                    if (s.isEmpty()) continue
                    path.moveTo(pad + f.left + s[0].x * f.width(), pad + f.top + s[0].y * f.height())
                    for (k in 1 until s.size) {
                        path.lineTo(pad + f.left + s[k].x * f.width(), pad + f.top + s[k].y * f.height())
                    }
                }
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val dark = DrawState.darkBg
        bg.color = if (dark) Color.BLACK else Color.WHITE
        val r = 14f * d
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, bg)

        if (DrawState.colorMode) {
            val f = DrawState.fit(width - 2 * pad, height - 2 * pad)
            if (layerPaths.isNotEmpty()) {
                line.strokeWidth = max(1f, DrawState.previewBrush * f.width() / DrawState.previewFitW)
                for (i in layerPaths.indices) {
                    line.color = layerColors[i]
                    canvas.drawPath(layerPaths[i], line)
                }
            } else {
                DrawState.layers?.let {
                    canvas.drawBitmap(
                        it.preview, null,
                        RectF(pad + f.left, pad + f.top, pad + f.right, pad + f.bottom), bmpPaint
                    )
                }
            }
        } else {
            line.strokeWidth = 1f * d
            line.color = if (dark) Color.WHITE else Color.BLACK
            canvas.drawPath(path, line)
        }
    }
}
