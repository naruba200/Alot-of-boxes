package com.naruba200.pose_speed_probe

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.*

// Hộp Dựng Hình v1: pure Kotlin, design from chosen demo-ui.html.
// ENERGY 2 / RHYTHM 1 / MOTION 1: charcoal studio, red pencil accent,
// blue construction boxes. One focal point per screen (the image).
class MainActivity : Activity() {
    companion object {
        val BG = Color.parseColor("#1E1E24")
        val STAGE_BG = Color.parseColor("#101014")
        val PANEL = Color.parseColor("#26262F")
        val PANEL_PRESS = Color.parseColor("#2E2E39")
        val TEXT = Color.parseColor("#F2EFE9")
        val MUTED = Color.parseColor("#A8A49B")
        val LINE = Color.parseColor("#3A3A46")
        val RED = Color.parseColor("#BF3527")
        val BLUE = Color.parseColor("#8FC8FF")
        val WARN_BG = Color.parseColor("#3A2F18")
        val WARN_LINE = Color.parseColor("#57451F")
        val WARN_TEXT = Color.parseColor("#F3D9A4")
        val PALETTE = intArrayOf(
            Color.parseColor("#8FC8FF"), Color.parseColor("#E04A3A"),
            Color.parseColor("#E8B34B"), Color.parseColor("#7FC97F"),
            Color.parseColor("#C792EA"), Color.parseColor("#F2EFE9")
        )
        val PART_NAMES = arrayOf("Khung xương", "Hộp ngực", "Hộp chậu")
        val FACTORY_COLORS = intArrayOf(Color.parseColor("#E8E3D8"), BLUE, BLUE)
        const val FACTORY_LINE_WIDTH = 2.5f
        const val FACTORY_ALPHA = 1f
        // Must match res/xml/shortcuts.xml; never reuse the ID for a
        // different target, ranking history is keyed by it.
        const val SHARE_SHORTCUT_ID = "share_to_hop_dung_hinh"
        const val SHARE_SHORTCUT_CATEGORY =
            "com.naruba200.pose_speed_probe.category.SHARE_TARGET"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var generation = 0
    private var fromShare = false

    // Result state
    private var bitmap: Bitmap? = null
    private var pose: PoseResult? = null
    private val boxes = arrayOfNulls<EditableBox>(2) // rib, pelvis
    private val autoBoxes = arrayOfNulls<EditableBox>(2)
    private val partVisible = booleanArrayOf(true, true, true)
    private val partColor = intArrayOf(Color.parseColor("#E8E3D8"), BLUE, BLUE)
    private var selectedPart = 1
    private var lineWidth = 2.5f
    private var overlayAlpha = 1f
    private val partLineWidth = floatArrayOf(2.5f,2.5f,2.5f)
    private val partAlpha = floatArrayOf(1f,1f,1f)
    private var warningText: String? = null

    private val undoStack = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()

    private lateinit var stage: StageView
    private var controlsHost: LinearLayout? = null
    private var warningBar: View? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    // True 3D box, same correction model as the HTML page
    // (correctedBox in test-v8-detector-multicrop.html): the automatic
    // box keeps its camera-space corners and axes; edits are yaw /
    // pitch / lean rotations around the box's own axes plus width /
    // length scales and a pixel shift, then corners are reprojected.
    // No 2D face shifting, so the box turns like a real 3D object and
    // hidden/visible faces follow the rotated anterior axis.
    class EditableBox(
        val baseCornersCam: Array<Vec3>,
        val baseAxes: Frame,
        val focal: Double, val cx: Double, val cy: Double
    ) {
        var yawDeg = 0.0    // around down axis, full 360
        var pitchDeg = 0.0  // around lateral axis, full 360
        var leanDeg = 0.0   // around anterior axis, full 360
        var widthScale = 1.0
        var lengthScale = 1.0
        var shiftPxX = 0.0
        var shiftPxY = 0.0

        val corners = DoubleArray(16) // projected, image px
        var anteriorZ = 0.0
        var farCorner = 0

        init { recompute() }

        fun copy(): EditableBox {
            val b = EditableBox(baseCornersCam, baseAxes, focal, cx, cy)
            b.yawDeg = yawDeg; b.pitchDeg = pitchDeg; b.leanDeg = leanDeg
            b.widthScale = widthScale; b.lengthScale = lengthScale
            b.shiftPxX = shiftPxX; b.shiftPxY = shiftPxY
            b.recompute()
            return b
        }

        fun center(): PointF {
            var x = 0.0; var y = 0.0
            for (i in 0 until 8) { x += corners[i * 2]; y += corners[i * 2 + 1] }
            return PointF((x / 8).toFloat(), (y / 8).toFloat())
        }

        private fun rotateAround(v: Vec3, axis: Vec3, deg: Double): Vec3 {
            if (deg == 0.0) return v
            val a = deg * PI / 180; val c = cos(a); val s = sin(a)
            val u = axis.unit(axis)
            return v * c + u.cross(v) * s + u * (u.dot(v) * (1 - c))
        }

        fun recompute() {
            var lateral = baseAxes.lateral
            var down = baseAxes.down
            var anterior = baseAxes.anterior
            fun rotateAll(axis: Vec3, deg: Double) {
                if (deg == 0.0) return
                lateral = rotateAround(lateral, axis, deg).unit(lateral)
                down = rotateAround(down, axis, deg).unit(down)
                anterior = rotateAround(anterior, axis, deg).unit(anterior)
            }
            // Same order as HTML: lean, then pitch, then yaw.
            rotateAll(anterior, leanDeg)
            rotateAll(lateral, pitchDeg)
            rotateAll(down, yawDeg)
            anteriorZ = anterior.z

            var center = Vec3(0.0, 0.0, 0.0)
            for (p in baseCornersCam) center += p
            center *= 1.0 / 8
            val depth = max(center.z, 0.05)
            val shift = Vec3(shiftPxX * depth / focal, shiftPxY * depth / focal, 0.0)
            var farZ = Double.NEGATIVE_INFINITY
            for (i in 0 until 8) {
                val rel = baseCornersCam[i] - center
                val local = Vec3(
                    rel.dot(baseAxes.lateral) * widthScale,
                    rel.dot(baseAxes.down) * lengthScale,
                    rel.dot(baseAxes.anterior)
                )
                val p = center + shift + lateral * local.x + down * local.y + anterior * local.z
                val z = max(p.z, 0.05)
                corners[i * 2] = focal * p.x / z + cx
                corners[i * 2 + 1] = focal * p.y / z + cy
                if (p.z > farZ) { farZ = p.z; farCorner = i }
            }
        }
    }

    private class Snapshot(
        val boxes: Array<EditableBox?>,
        val visible: BooleanArray,
        val colors: IntArray,
        val lineWidth: Float,
        val alpha: Float,
        val partWidths: FloatArray,
        val partAlphas: FloatArray
    )

    private fun snapshot() = Snapshot(
        arrayOf(boxes[0]?.copy(), boxes[1]?.copy()),
        partVisible.copyOf(), partColor.copyOf(), lineWidth, overlayAlpha, partLineWidth.copyOf(), partAlpha.copyOf()
    )

    private fun restore(s: Snapshot) {
        boxes[0] = s.boxes[0]?.copy(); boxes[1] = s.boxes[1]?.copy()
        s.visible.copyInto(partVisible); s.colors.copyInto(partColor)
        lineWidth = s.lineWidth; overlayAlpha = s.alpha
        s.partWidths.copyInto(partLineWidth); s.partAlphas.copyInto(partAlpha)
        stage.invalidate(); refreshControls()
    }

    private fun pushUndo() {
        undoStack.addLast(snapshot())
        while (undoStack.size > 60) undoStack.removeFirst()
        redoStack.clear()
    }

    // targetSdk 36 forces edge-to-edge on Android 15+: without insets the
    // status bar draws over the top controls. Every screen root gets
    // system-bar padding through showContent() instead of setContentView().
    private fun showContent(root: View) {
        if (root.background == null) root.setBackgroundColor(BG)
        val baseL = root.paddingLeft; val baseT = root.paddingTop
        val baseR = root.paddingRight; val baseB = root.paddingBottom
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
            )
            v.setPadding(baseL + bars.left, baseT + bars.top, baseR + bars.right, baseB + bars.bottom)
            insets
        }
        setContentView(root)
        root.requestApplyInsets()
    }

    // Display defaults chosen in Settings, persisted across launches and
    // applied at the start of every new analysis. Editing colours on the
    // result screen stays per-image and never rewrites these defaults.
    private fun prefs() = getSharedPreferences("display_defaults", MODE_PRIVATE)

    private fun loadDefaults() {
        val p = prefs()
        for (i in 0..2) partColor[i] = p.getInt("color$i", FACTORY_COLORS[i])
        lineWidth = p.getFloat("lineWidth", FACTORY_LINE_WIDTH).coerceIn(1f, 6f)
        overlayAlpha = p.getFloat("alpha", FACTORY_ALPHA).coerceIn(0.3f, 1f)
        for (i in 0..2) { partLineWidth[i]=lineWidth; partAlpha[i]=overlayAlpha }
    }

    private fun saveDefaults() {
        prefs().edit()
            .putInt("color0", partColor[0]).putInt("color1", partColor[1])
            .putInt("color2", partColor[2])
            .putFloat("lineWidth", lineWidth).putFloat("alpha", overlayAlpha)
            .apply()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadDefaults()
        @Suppress("DEPRECATION")
        window.statusBarColor = BG
        @Suppress("DEPRECATION")
        window.navigationBarColor = BG
        publishShareShortcut()
        // Warm the model sessions in the background (HTML keeps them
        // loaded too) so the first image does not pay creation cost.
        executor.execute { Pipeline.prewarm(this) }
        if (!handleIntent(intent)) showHome()
    }

    // Sharing Shortcuts (Android 10+): the SEND intent-filters alone only
    // list this app in the plain app row, ranked by past share usage, so a
    // never-shared-to app sits far down (in X's own share sheet, off the
    // visible end of its horizontal row). The Direct Share row that X and
    // the system sheet surface first only shows dynamic shortcuts, and only
    // when res/xml/shortcuts.xml declares a matching share-target (linked
    // from the manifest via android.app.shortcuts) AND the app publishes a
    // shortcut with that category at runtime. This is that publish step;
    // it is idempotent, so running it on every launch is fine and keeps
    // the shortcut fresh. Framework API only, no AndroidX dependency.
    private fun publishShareShortcut() {
        if (Build.VERSION.SDK_INT < 29) return // Sharing Shortcuts API
        try {
            val manager = getSystemService(ShortcutManager::class.java) ?: return
            if (manager.isRateLimitingActive) return
            val shortcut = ShortcutInfo.Builder(this, SHARE_SHORTCUT_ID)
                .setShortLabel("Dựng Hình")
                .setLongLabel("Hộp Dựng Hình")
                .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                .setCategories(setOf(SHARE_SHORTCUT_CATEGORY))
                .setLongLived(true)
                .setRank(0)
                // Launcher long-press tap: open home, not the share-error
                // screen. A real share arrives as ACTION_SEND to this
                // activity with EXTRA_SHORTCUT_ID, built by the system
                // from the share-target declaration.
                .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                .build()
            manager.pushDynamicShortcut(shortcut)
        } catch (e: Exception) {
            // Never let share-target bookkeeping crash the app.
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                // Arrived via the Direct Share shortcut: reporting the use
                // is what raises its rank in future share sheets.
                if (intent.hasExtra(Intent.EXTRA_SHORTCUT_ID)) {
                    try {
                        getSystemService(ShortcutManager::class.java)
                            ?.reportShortcutUsed(SHARE_SHORTCUT_ID)
                    } catch (e: Exception) { /* ranking only, never fatal */ }
                }
                @Suppress("DEPRECATION")
                val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (stream != null) { fromShare = true; loadUri(stream); return true }
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                if (!uris.isNullOrEmpty()) {
                    fromShare = true
                    if (uris.size > 1) toast("Đã nhận nhiều ảnh. Vòng này chỉ xử lý ảnh đầu tiên.")
                    loadUri(uris[0]); return true
                }
                // X and most social apps share a post as text/plain (or text/html)
                // containing only the post URL, never the image file itself.
                val clipText = intent.clipData?.let { clip ->
                    (0 until clip.itemCount).joinToString(" ") {
                        clip.getItemAt(it).coerceToText(this)?.toString() ?: ""
                    }
                } ?: ""
                val text = listOf(
                    intent.getStringExtra(Intent.EXTRA_TEXT),
                    intent.getStringExtra(Intent.EXTRA_HTML_TEXT),
                    intent.getStringExtra(Intent.EXTRA_SUBJECT),
                    clipText
                ).filterNotNull().joinToString(" ")
                val url = Regex("https?://[^\\s<>\"']+").find(text)?.value
                    ?.trimEnd('.', ',', ')', ']', '}', '!', '?')
                if (url != null) { fromShare = true; loadLink(url); return true }
                if (intent.action == Intent.ACTION_SEND) {
                    fromShare = true
                    showErrorScreen(
                        "Bài chia sẻ không có ảnh hay liên kết",
                        "Ứng dụng bạn chia sẻ từ đó không gửi kèm ảnh hoặc liên kết bài đăng, nên Hộp Dựng Hình không có gì để mở.",
                        "Hãy lưu ảnh về máy rồi bấm Chia sẻ trên chính tệp ảnh."
                    )
                    return true
                }
            }
        }
        return false
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ---------- shared view helpers ----------
    private fun bg(color: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun text(s: String, size: Float, color: Int = TEXT, bold: Boolean = false) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun primaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 16f; setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        background = bg(RED, 14); isAllCaps = false
        setPadding(dp(16), dp(14), dp(16), dp(14))
        setOnClickListener { onClick() }
    }

    private fun secondaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 14f; setTextColor(TEXT)
        background = bg(PANEL, 14, LINE); isAllCaps = false
        setPadding(dp(12), dp(12), dp(12), dp(12))
        minHeight = dp(48)
        setOnClickListener { onClick() }
    }

    private fun iconButton(label: String, desc: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 18f; setTextColor(TEXT)
        background = bg(PANEL, 11, LINE); isAllCaps = false
        contentDescription = desc
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setOnClickListener { onClick() }
    }

    private fun topBar(title: String, onBack: () -> Unit, right: List<View> = emptyList()): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundColor(BG)
        }
        bar.addView(iconButton("←", "Quay lại", onBack))
        bar.addView(text(title, 16f, TEXT, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12), 0, dp(8), 0)
        })
        right.forEach {
            val lp = it.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            lp.leftMargin = dp(8)
            it.layoutParams = lp
            bar.addView(it)
        }
        return bar
    }

    // ---------- Home ----------
    private fun showHome() {
        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(26), dp(18), dp(26))
        }
        root.addView(LogoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
        })
        root.addView(text("Hộp Dựng Hình", 27f, TEXT, true).apply {
            setPadding(0, dp(16), 0, dp(8))
        })
        root.addView(text(
            "Chọn một ảnh người, ứng dụng gắn khung xương cùng hộp lồng ngực và hộp xương chậu để bạn nhìn rõ cấu trúc thân.",
            14.5f, MUTED
        ).apply { setLineSpacing(0f, 1.55f) })
        root.addView(primaryButton("Chọn ảnh") { pickImage() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22) }
        })
        root.addView(text(
            "Hoặc mở ảnh trong ứng dụng khác, bấm Chia sẻ rồi chọn Hộp Dựng Hình. Trong X, bấm Chia sẻ qua hoặc Khác để mở danh sách ứng dụng của máy, rồi tìm Hộp Dựng Hình.",
            13.5f, MUTED
        ).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), LINE, dp(6).toFloat(), dp(4).toFloat())
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22) }
        }
        row.addView(secondaryButton("Xem ảnh mẫu") {
            try {
                val bytes = assets.open("sample.jpg").readBytes()
                fromShare = false; startAnalysis(bytes)
            } catch (e: Throwable) { showError("Ảnh này không đọc được. Hãy chọn ảnh khác.") }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(secondaryButton("Ảnh đã lưu (${savedFiles().size})") { showSaved() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(10) }
        })
        root.addView(row)
        root.addView(secondaryButton("Cài đặt màu và nét mặc định") { showSettings() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        scroll.addView(root)
        showContent(scroll)
    }

    // Settings: only the display defaults the user asked for. Each part
    // gets its own colour row because skeleton and boxes are told apart
    // by colour on the image; width and opacity are shared, matching the
    // result screen controls.
    private fun showSettings() {
        loadDefaults()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        root.addView(topBar("Cài đặt", { showHome() }))
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(26))
        }
        host.addView(text(
            "Màu và nét dưới đây áp dụng cho mỗi ảnh phân tích mới. Đổi màu trên màn hình kết quả chỉ sửa ảnh đó.",
            13.5f, MUTED
        ).apply { setLineSpacing(0f, 1.5f) })
        for (i in 0..2) {
            host.addView(text(PART_NAMES[i], 15f, TEXT, true).apply {
                setPadding(0, dp(20), 0, dp(10))
            })
            val swatches = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val choices = if (FACTORY_COLORS[i] in PALETTE) PALETTE.toList()
                else listOf(FACTORY_COLORS[i]) + PALETTE.toList()
            for (c in choices) {
                swatches.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL; setColor(c)
                        if (c == partColor[i]) setStroke(dp(3), Color.WHITE)
                        else setStroke(dp(1), LINE)
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(44))
                        .apply { rightMargin = dp(6) }
                    isClickable = true; isFocusable = true
                    contentDescription =
                        "Màu mặc định ${PART_NAMES[i]} #${Integer.toHexString(c).takeLast(6).uppercase()}"
                    setOnClickListener {
                        partColor[i] = c; saveDefaults(); showSettings()
                    }
                })
            }
            host.addView(swatches)
        }
        host.addView(text("Nét vẽ", 15f, TEXT, true).apply {
            setPadding(0, dp(24), 0, dp(2))
        })
        host.addView(sliderRow("Độ dày nét", 1f, 6f, lineWidth,
            { String.format("%.1f", it) }) { v, _ ->
            lineWidth = v; saveDefaults()
        })
        host.addView(sliderRow("Độ mờ lớp phủ", 30f, 100f, overlayAlpha * 100,
            { "${it.roundToInt()}%" }) { v, _ ->
            overlayAlpha = v / 100f; saveDefaults()
        })
        host.addView(secondaryButton("Đặt lại mặc định ban đầu") {
            prefs().edit().clear().apply()
            loadDefaults()
            toast("Đã đặt lại màu và nét mặc định")
            showSettings()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(26) }
        })
        scroll.addView(host)
        root.addView(scroll)
        showContent(root)
    }

    private fun pickImage() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, 41)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 41 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        fromShare = false
        loadUri(uri)
    }

    private fun loadUri(uri: Uri) {
        executor.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.readBytes()
                    ?: throw IllegalArgumentException("empty")
                runOnUiThread { startAnalysis(bytes) }
            } catch (e: Throwable) {
                runOnUiThread { showError("Ảnh này không đọc được. Hãy chọn ảnh khác.") }
            }
        }
    }

    private fun loadLink(url: String) {
        showProcessing(null)
        val gen = ++generation
        executor.execute {
            try {
                var target = url
                var bytes: ByteArray? = null
                val xId = Regex(
                    "(?:x\\.com|twitter\\.com|mobile\\.twitter\\.com)/[^/]+/status/(\\d+)",
                    RegexOption.IGNORE_CASE
                ).find(url)?.groupValues?.get(1)
                if (xId != null) {
                    // x.com pages usually block og:image scraping; these public
                    // embed helpers return the post media URLs as JSON.
                    for (api in listOf(
                        "https://api.fxtwitter.com/status/$xId",
                        "https://api.vxtwitter.com/Twitter/status/$xId"
                    )) {
                        val json = download(api)?.toString(Charsets.UTF_8) ?: continue
                        val media = Regex(
                            "https://pbs\\.twimg\\.com/media/[^\"\\\\]+",
                            RegexOption.IGNORE_CASE
                        ).find(json.replace("\\/", "/"))?.value ?: continue
                        target = media.substringBefore("?") + "?format=jpg&name=orig"
                        bytes = download(target)
                        if (bytes != null &&
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size) != null
                        ) break
                        bytes = null
                    }
                }
                if (bytes == null) bytes = download(target)
                if (bytes == null || BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) {
                    val html = bytes?.toString(Charsets.UTF_8) ?: ""
                    val og = Regex(
                        """<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""",
                        RegexOption.IGNORE_CASE
                    ).find(html)?.groupValues?.get(1)
                        ?: Regex(
                            """<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image["']""",
                            RegexOption.IGNORE_CASE
                        ).find(html)?.groupValues?.get(1)
                    val pbs = Regex(
                        "https://pbs\\.twimg\\.com/media/[^\"\\\\< ]+",
                        RegexOption.IGNORE_CASE
                    ).find(html.replace("\\/", "/"))?.value
                    if (pbs != null) {
                        target = pbs.replace("&amp;", "&").substringBefore("?") +
                            "?format=jpg&name=orig"
                        bytes = download(target)
                    } else if (og != null) {
                        target = URL(URL(url), og.replace("&amp;", "&")).toString()
                        bytes = download(target)
                    }
                }
                val finalBytes = bytes
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    if (finalBytes != null &&
                        BitmapFactory.decodeByteArray(finalBytes, 0, finalBytes.size) != null
                    ) startAnalysis(finalBytes) else showLinkError()
                }
            } catch (e: Throwable) {
                runOnUiThread { if (gen == generation) showLinkError() }
            }
        }
    }

    private fun download(url: String): ByteArray? {
        var current = url
        repeat(5) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.connectTimeout = 12000; conn.readTimeout = 20000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; Twitterbot/1.0) HopDungHinh/1.0.1")
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: return null
                current = URL(URL(current), loc).toString()
                conn.disconnect()
                return@repeat
            }
            if (code !in 200..299) { conn.disconnect(); return null }
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 25 * 1024 * 1024) return null
                }
            }
            conn.disconnect()
            return out.toByteArray()
        }
        return null
    }

    private fun showLinkError() {
        showErrorScreen(
            "Liên kết này không cho tải ảnh",
            "Trang bạn chia sẻ chỉ gửi liên kết và chặn ứng dụng tải ảnh từ đó. Đây là giới hạn của trang đó, không phải lỗi ảnh của bạn.",
            "Cách chắc chắn hơn: lưu ảnh về máy, rồi bấm Chia sẻ trên chính tệp ảnh và chọn Hộp Dựng Hình."
        )
    }

    private fun showError(msg: String) = showErrorScreen("Không mở được ảnh", msg, null)

    private fun showErrorScreen(title: String, body: String, hint: String?) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        root.addView(topBar("Không mở được ảnh", { goBackHome() }))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(24))
        }
        content.addView(text(title, 21f, TEXT, true))
        content.addView(text(body, 14.5f, MUTED).apply {
            setPadding(0, dp(12), 0, 0); setLineSpacing(0f, 1.55f)
        })
        if (hint != null) content.addView(text(hint, 14.5f, MUTED).apply {
            setPadding(0, dp(12), 0, 0); setLineSpacing(0f, 1.55f)
        })
        content.addView(primaryButton("Chọn ảnh khác") { pickImage() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(24) }
        })
        content.addView(secondaryButton("Về màn hình chính") { showHome() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        root.addView(content)
        showContent(root)
    }

    private fun goBackHome() {
        generation++
        if (fromShare) finish() else showHome()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        generation++
        if (fromShare) finish() else showHome()
    }

    // ---------- Processing + Result ----------
    private fun showProcessing(bmp: Bitmap?) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        root.addView(topBar("Ảnh tham khảo", { goBackHome() }))
        val frame = FrameLayout(this).apply {
            setBackgroundColor(STAGE_BG)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        if (bmp != null) frame.addView(ImageView(this).apply {
            setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        })
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(184, 16, 16, 20))
        }
        overlay.addView(ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(RED)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        })
        overlay.addView(text("Đang tìm khung xương và hộp…", 14.5f, TEXT).apply {
            setPadding(0, dp(14), 0, dp(14))
        })
        overlay.addView(secondaryButton("Hủy") { goBackHome() })
        frame.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(frame)
        showContent(root)
    }

    private fun startAnalysis(bytes: ByteArray) {
        val bmp = try {
            Pipeline.decodeCapped(bytes, 1280)
        } catch (e: Throwable) {
            showError("Ảnh này không đọc được. Hãy chọn ảnh khác."); return
        }
        bitmap = bmp
        loadDefaults()
        pose = null; boxes[0] = null; boxes[1] = null
        undoStack.clear(); redoStack.clear()
        showProcessing(bmp)
        val gen = ++generation
        executor.execute {
            try {
                val result = Pipeline(this).analyze(bmp)
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    pose = result
                    boxes[0] = editable(result.rib); boxes[1] = editable(result.pelvis)
                    autoBoxes[0] = boxes[0]?.copy(); autoBoxes[1] = boxes[1]?.copy()
                    warningText = when {
                        result.pelvis.uncertainty >= 0.35 ->
                            "Hộp xương chậu chưa chắc chắn. Phần hông có thể đang bị che, bạn nên kiểm tra lại hoặc tự kéo hộp."
                        result.rib.uncertainty >= 0.35 ->
                            "Chưa chắc chắn về hộp lồng ngực. Vai có thể đang bị che, bạn nên kiểm tra lại hoặc tự kéo hộp."
                        else -> null
                    }
                    showResult()
                    toast("Đã gắn khung xương và hai hộp")
                }
            } catch (e: Pipeline.NoPersonException) {
                runOnUiThread {
                    if (gen == generation)
                        showError("Không tìm thấy người trong ảnh. Hãy chọn ảnh thấy rõ thân người hơn.")
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (gen == generation)
                        showError("Ảnh này không đọc được. Hãy chọn ảnh khác.")
                }
            }
        }
    }

    private fun editable(box: Box3D): EditableBox {
        val bmp = bitmap!!
        val focal = 1.05 * hypot(bmp.width.toDouble(), bmp.height.toDouble())
        return EditableBox(
            box.cornersCam.copyOf(), box.axes,
            focal, bmp.width / 2.0, bmp.height / 2.0
        )
    }

    private fun showResult() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        val shareBtn = iconButton("↗", "Chia sẻ kết quả") { shareResult() }
        val saveBtn = Button(this).apply {
            text = "Lưu"; textSize = 15f; setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD); isAllCaps = false
            background = bg(RED, 11)
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(48))
            setOnClickListener { saveResult() }
        }
        root.addView(topBar("Ảnh tham khảo", { goBackHome() }, listOf(shareBtn, saveBtn)))

        stage = StageView(this)
        val bmp = bitmap!!
        val screenH = resources.displayMetrics.heightPixels
        val stageH = min((screenH * 0.52).roundToInt(), dp(560))
        stage.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, stageH
        )
        root.addView(stage)

        warningText?.let { msg ->
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = bg(WARN_BG, 0, WARN_LINE)
                setPadding(dp(14), dp(8), dp(6), dp(8))
            }
            bar.addView(text(msg, 13f, WARN_TEXT).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            bar.addView(Button(this).apply {
                text = "×"; textSize = 18f; setTextColor(WARN_TEXT)
                setBackgroundColor(Color.TRANSPARENT); isAllCaps = false
                contentDescription = "Đóng cảnh báo"
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                setOnClickListener {
                    warningText = null
                    (bar.parent as? ViewGroup)?.removeView(bar)
                }
            })
            warningBar = bar
            root.addView(bar)
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        controlsHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(20))
        }
        scroll.addView(controlsHost)
        root.addView(scroll)
        showContent(root)
        refreshControls()
    }

    private var lastPartTapAt = 0L
    private var lastPartTapIndex = -1

    private fun refreshControls() {
        val host = controlsHost ?: return
        host.removeAllViews()

        // Part cards
        val cards = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0..2) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = bg(PANEL, 12, if (i == selectedPart) TEXT else LINE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                alpha = if (partVisible[i]) 1f else 0.42f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i > 0) leftMargin = dp(8) }
                isClickable = true; isFocusable = true
                contentDescription = PART_NAMES[i]
                setOnClickListener { selectedPart = i; refreshControls() }
            }
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(partColor[i])
                }
                layoutParams = LinearLayout.LayoutParams(dp(10), dp(10))
            })
            titleRow.addView(text(PART_NAMES[i], 13f, TEXT, true).apply {
                setPadding(dp(6), 0, 0, 0)
            })
            card.addView(titleRow)
            card.addView(Button(this@MainActivity).apply {
                text = if (partVisible[i]) "◉ Đang hiện" else "○ Đang ẩn"
                textSize = 12f; isAllCaps = false
                setTextColor(if (partVisible[i]) TEXT else MUTED)
                background = bg(if (partVisible[i]) PANEL_PRESS else PANEL, 8, LINE)
                contentDescription = (if (partVisible[i]) "Ẩn " else "Hiện ") + PART_NAMES[i]
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
                    .apply { topMargin = dp(6) }
                setOnClickListener {
                    pushUndo(); partVisible[i] = !partVisible[i]; selectedPart = i
                    stage.invalidate(); refreshControls()
                }
            })
            cards.addView(card)
        }
        host.addView(cards)

        // Colour row
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        colorRow.addView(text("Màu", 13f, MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        for (c in PALETTE) {
            val swatch = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(c)
                    if (c == partColor[selectedPart]) setStroke(dp(3), Color.WHITE)
                    else setStroke(dp(1), LINE)
                }
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(9) }
                isClickable = true; isFocusable = true
                contentDescription = "Màu #${Integer.toHexString(c).takeLast(6).uppercase()}"
                setOnClickListener {
                    pushUndo(); partColor[selectedPart] = c
                    stage.invalidate(); refreshControls()
                }
            }
            colorRow.addView(swatch)
        }
        host.addView(colorRow)

        host.addView(sliderRow("Dày nét: ${PART_NAMES[selectedPart]}", 1f, 6f, partLineWidth[selectedPart],
            { String.format("%.1f", it) }) { v, done ->
            if (done) pushUndoBeforeSlider()
            partLineWidth[selectedPart] = v; stage.invalidate()
        })
        host.addView(sliderRow("Độ mờ: ${PART_NAMES[selectedPart]}", 30f, 100f, partAlpha[selectedPart] * 100,
            { "${it.roundToInt()}%" }) { v, done ->
            if (done) pushUndoBeforeSlider()
            partAlpha[selectedPart] = v / 100f; stage.invalidate()
        })

        val selName = PART_NAMES[selectedPart]
        host.addView(text(
            if (selectedPart == 0)
                "Đang chọn: Khung xương. Chọn hộp ngực hoặc hộp chậu để chỉnh kích cỡ và góc."
            else
                "Đang chỉnh: $selName: kéo hộp để di chuyển, kéo góc trắng để đổi kích cỡ, nút ↻ Xoay ở trên để xoay ngang, nút ↕ Ngửa ở bên phải để ngửa hộp.",
            13f, MUTED
        ).apply { setPadding(0, dp(10), 0, dp(2)) })

        if (selectedPart > 0) {
            val box = boxes[selectedPart - 1]
            if (box != null) {
                val (w0, l0) = boxSize(box)
                var lastW = w0
                host.addView(sliderRow("Rộng", 30f, 900f, w0, { "${it.roundToInt()}" }) { v, done ->
                    if (done) pushUndoBeforeSlider()
                    if (lastW > 0) scaleBox(box, v / lastW, 1f)
                    lastW = v; stage.invalidate()
                })
                var lastL = l0
                host.addView(sliderRow("Dài", 22f, 900f, l0, { "${it.roundToInt()}" }) { v, done ->
                    if (done) pushUndoBeforeSlider()
                    if (lastL > 0) scaleBox(box, 1f, v / lastL)
                    lastL = v; stage.invalidate()
                })
                // Angle sliders span a full turn. Values are the box
                // correction itself, so reopening controls shows the
                // current 3D orientation instead of resetting to zero.
                host.addView(sliderRow("Xoay ngang", -180f, 180f, box.yawDeg.toFloat(),
                    { "${it.roundToInt()}°" }) { v, done ->
                    if (done) pushUndoBeforeSlider()
                    box.yawDeg = v.toDouble(); box.recompute(); stage.invalidate()
                })
                host.addView(sliderRow("Độ ngửa", -180f, 180f, box.pitchDeg.toFloat(),
                    { "${it.roundToInt()}°" }) { v, done ->
                    if (done) pushUndoBeforeSlider()
                    box.pitchDeg = v.toDouble(); box.recompute(); stage.invalidate()
                })
                host.addView(sliderRow("Độ nghiêng", -180f, 180f, box.leanDeg.toFloat(),
                    { "${it.roundToInt()}°" }) { v, done ->
                    if (done) pushUndoBeforeSlider()
                    box.leanDeg = v.toDouble(); box.recompute(); stage.invalidate()
                })
            }
        }

        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        tools.addView(secondaryButton("↩ Hoàn tác") {
            if (undoStack.isNotEmpty()) {
                redoStack.addLast(snapshot())
                restore(undoStack.removeLast())
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isEnabled = undoStack.isNotEmpty(); alpha = if (isEnabled) 1f else 0.35f
        })
        tools.addView(secondaryButton("↪ Làm lại") {
            if (redoStack.isNotEmpty()) {
                undoStack.addLast(snapshot())
                restore(redoStack.removeLast())
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(8) }
            isEnabled = redoStack.isNotEmpty(); alpha = if (isEnabled) 1f else 0.35f
        })
        tools.addView(secondaryButton("Đặt lại hộp") {
            pushUndo()
            if (selectedPart == 0) {
                boxes[0] = autoBoxes[0]?.copy(); boxes[1] = autoBoxes[1]?.copy()
                toast("Đã đặt lại cả hai hộp")
            } else {
                boxes[selectedPart - 1] = autoBoxes[selectedPart - 1]?.copy()
                toast("Đã đặt lại ${PART_NAMES[selectedPart]}")
            }
            stage.invalidate(); refreshControls()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(8) }
        })
        host.addView(tools)
    }

    // Sliders report continuously; snapshot taken at drag start is pushed on release.
    private var sliderStartSnapshot: Snapshot? = null
    private fun pushUndoBeforeSlider() {
        val s = sliderStartSnapshot ?: return
        undoStack.addLast(s)
        while (undoStack.size > 60) undoStack.removeFirst()
        redoStack.clear()
        sliderStartSnapshot = null
        refreshControls()
    }

    private fun sliderRow(
        label: String, min: Float, max: Float, value: Float,
        format: (Float) -> String, onChange: (Float, Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        row.addView(text(label, 13f, MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(dp(86), ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        val valueView = text(format(value), 13f, TEXT).apply {
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val seek = SeekBar(this).apply {
            this.max = 1000
            progress = (((value - min) / (max - min)) * 1000).roundToInt().coerceIn(0, 1000)
            progressTintList = android.content.res.ColorStateList.valueOf(RED)
            thumbTintList = android.content.res.ColorStateList.valueOf(RED)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            contentDescription = label
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = min + (max - min) * p / 1000f
                    valueView.text = format(v)
                    onChange(v, false)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {
                    sliderStartSnapshot = snapshot()
                }
                override fun onStopTrackingTouch(sb: SeekBar) {
                    val v = min + (max - min) * sb.progress / 1000f
                    onChange(v, true)
                }
            })
        }
        row.addView(seek)
        row.addView(valueView)
        return row
    }

    // Box editing math (image px space)
    private fun boxSize(box: EditableBox): Pair<Float, Float> {
        fun d(a: Int, b: Int) = hypot(
            box.corners[a * 2] - box.corners[b * 2],
            box.corners[a * 2 + 1] - box.corners[b * 2 + 1]
        ).toFloat()
        return d(0, 1) to d(0, 4)
    }

    private fun scaleBox(box: EditableBox, sx: Float, sy: Float) {
        box.widthScale = (box.widthScale * sx).coerceIn(0.05, 20.0)
        box.lengthScale = (box.lengthScale * sy).coerceIn(0.05, 20.0)
        box.recompute()
    }

    // Orbit drag / sliders: yaw around the box down axis and pitch
    // around its lateral axis, full 360 degrees, reprojected in 3D.
    private fun orbitBox(box: EditableBox, dYaw: Double, dPitch: Double) {
        box.yawDeg = wrap360(box.yawDeg + dYaw)
        box.pitchDeg = wrap360(box.pitchDeg + dPitch)
        box.recompute()
    }

    private fun wrap360(deg: Double): Double {
        var d = deg % 360.0
        if (d > 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return d
    }

    // ---------- Rendering / save / share ----------
    private fun drawOverlay(canvas: Canvas, scale: Float, ox: Float, oy: Float, forExport: Boolean) {
        val bmp = bitmap ?: return
        val p = pose ?: return
        val lw = max(1.5f, min(bmp.width, bmp.height) / 450f) * lineWidth / 2.5f * scale
        fun X(x: Double) = ox + x.toFloat() * scale
        fun Y(y: Double) = oy + y.toFloat() * scale
        val alphaMul = partAlpha[0]

        if (partVisible[0]) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = partColor[0]
                alpha = (230 * alphaMul).roundToInt()
                strokeWidth = max(1f, lw * partLineWidth[0]/2.5f * 0.65f)
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
            }
            for (e in Boxes.SKELETON_EDGES) {
                val a = p.joints2d[e[0]]; val b = p.joints2d[e[1]]
                canvas.drawLine(X(a[0]), Y(a[1]), X(b[0]), Y(b[1]), paint)
            }
            paint.style = Paint.Style.FILL
            val r = max(2f * scale, lw)
            for (j in p.joints2d) canvas.drawCircle(X(j[0]), Y(j[1]), r, paint)
        }

        val front = arrayOf(intArrayOf(0,1), intArrayOf(1,5), intArrayOf(5,4), intArrayOf(4,0))
        val back = arrayOf(intArrayOf(2,3), intArrayOf(3,7), intArrayOf(7,6), intArrayOf(6,2))
        val side = arrayOf(intArrayOf(0,2), intArrayOf(1,3), intArrayOf(4,6), intArrayOf(5,7))

        for (bi in 0..1) {
            if (!partVisible[bi + 1]) continue
            val box = boxes[bi] ?: continue
            val color = partColor[bi + 1]
            val width = lw * partLineWidth[bi+1]/2.5f * 1.5f
            val dash = max(5f * scale, width * 2.2f)
            fun paintFor(alpha: Float, wMul: Float, dashed: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                this.alpha = (255 * alpha * partAlpha[bi+1]).roundToInt().coerceIn(0, 255)
                strokeWidth = width * wMul
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                if (dashed) pathEffect = DashPathEffect(floatArrayOf(dash, dash * 0.75f), 0f)
            }
            fun edge(e: IntArray, paint: Paint) {
                canvas.drawLine(
                    X(box.corners[e[0] * 2]), Y(box.corners[e[0] * 2 + 1]),
                    X(box.corners[e[1] * 2]), Y(box.corners[e[1] * 2 + 1]), paint
                )
            }
            val frontVisible = box.anteriorZ < 0
            val hiddenFace = if (frontVisible) back else front
            val visibleFace = if (frontVisible) front else back
            val hiddenPaint = paintFor(0.50f, 0.80f, true)
            val sidePaint = paintFor(0.80f, 0.95f, false)
            val solidPaint = paintFor(0.95f, 1.15f, false)
            hiddenFace.forEach { edge(it, hiddenPaint) }
            side.filter { box.farCorner !in it }.forEach { edge(it, sidePaint) }
            side.filter { box.farCorner in it }.forEach { edge(it, hiddenPaint) }
            visibleFace.forEach { edge(it, solidPaint) }

            if (!forExport && selectedPart == bi + 1) {
                val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = Color.WHITE
                    alpha = (255 * 0.8f).roundToInt()
                    strokeWidth = max(1.5f, width * 0.6f)
                    style = Paint.Style.STROKE
                    pathEffect = DashPathEffect(floatArrayOf(6f * scale, 8f * scale), 0f)
                }
                visibleFace.forEach { edge(it, selPaint) }
                val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = Color.WHITE; style = Paint.Style.FILL
                }
                val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = BG; style = Paint.Style.STROKE; strokeWidth = 2f
                }
                val hr = dp(11).toFloat()
                val resize = stage.resizeHandlePos(box)
                val rotate = stage.rotateHandlePos(box)
                val tilt = stage.tiltHandlePos(box)
                canvas.drawCircle(resize.x, resize.y, hr, handleFill)
                canvas.drawCircle(resize.x, resize.y, hr, handleStroke)
                val c = stage.toScreen(box.center())
                canvas.drawLine(c.x, c.y, rotate.x, rotate.y, handleStroke)
                canvas.drawLine(c.x, c.y, tilt.x, tilt.y, handleStroke)
                val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    setColor(BG); textAlign = Paint.Align.CENTER; textSize = dp(15).toFloat(); isFakeBoldText = true
                }
                val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    setColor(Color.WHITE); textAlign = Paint.Align.CENTER; textSize = dp(11).toFloat(); isFakeBoldText = true
                    setShadowLayer(4f, 0f, 1f, Color.BLACK)
                }
                canvas.drawCircle(rotate.x, rotate.y, hr + dp(3), handleFill)
                canvas.drawCircle(rotate.x, rotate.y, hr + dp(3), handleStroke)
                canvas.drawText("↻", rotate.x, rotate.y + dp(5), iconPaint)
                canvas.drawText("Xoay", rotate.x, rotate.y - hr - dp(6), labelPaint)
                canvas.drawCircle(tilt.x, tilt.y, hr + dp(3), handleFill)
                canvas.drawCircle(tilt.x, tilt.y, hr + dp(3), handleStroke)
                canvas.drawText("↕", tilt.x, tilt.y + dp(5), iconPaint)
                canvas.drawText("Ngửa", tilt.x, tilt.y - hr - dp(6), labelPaint)
            }
        }
    }

    private fun renderResult(): Bitmap? {
        val bmp = bitmap ?: return null
        val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(bmp, 0f, 0f, null)
        drawOverlay(canvas, 1f, 0f, 0f, true)
        return out
    }

    private fun savedDir() = File(filesDir, "saved").apply { mkdirs() }
    private fun savedFiles(): List<File> =
        savedDir().listFiles { f -> f.name.endsWith(".png") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    private fun saveResult() {
        val rendered = renderResult() ?: return
        executor.execute {
            val file = File(savedDir(), "ket-qua-${System.currentTimeMillis()}.png")
            FileOutputStream(file).use { rendered.compress(Bitmap.CompressFormat.PNG, 100, it) }
            runOnUiThread { toast("Đã lưu ảnh kết quả vào ứng dụng") }
        }
    }

    private fun shareResult() {
        val rendered = renderResult() ?: return
        executor.execute {
            val dir = File(cacheDir, "share").apply { mkdirs() }
            val file = File(dir, "hop-dung-hinh.png")
            FileOutputStream(file).use { rendered.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val uri = Uri.parse("content://com.naruba200.pose_speed_probe.fileprovider/share/${file.name}")
            runOnUiThread {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Chia sẻ ảnh kết quả"))
            }
        }
    }

    // ---------- Saved ----------
    private var selectMode = false
    private val selectedSaved = mutableSetOf<String>()

    private fun showSaved() {
        selectMode = false; selectedSaved.clear()
        renderSaved()
    }

    private fun renderSaved() {
        val files = savedFiles()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        val title = if (selectMode) "Đã chọn ${selectedSaved.size} ảnh" else "Ảnh kết quả đã lưu"
        root.addView(topBar(title, { showHome() }, listOf(
            iconButton("☑", "Chọn nhiều ảnh") {
                selectMode = !selectMode
                if (!selectMode) selectedSaved.clear()
                renderSaved()
            }
        )))

        if (files.isEmpty()) {
            root.addView(text(
                "Chưa có ảnh kết quả nào. Mở một ảnh và bấm Lưu để giữ lại tại đây.",
                14.5f, MUTED
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(48), dp(24), dp(24))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            })
        } else {
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            val grid = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val cols = 3
            var i = 0
            while (i < files.size) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0 until cols) {
                    if (i + c >= files.size) {
                        row.addView(View(this).apply {
                            layoutParams = LinearLayout.LayoutParams(0, dp(120), 1f)
                                .apply { if (c > 0) leftMargin = dp(9) }
                        })
                        continue
                    }
                    val file = files[i + c]
                    val cell = FrameLayout(this).apply {
                        background = bg(STAGE_BG, 12,
                            if (file.name in selectedSaved) RED else LINE)
                        layoutParams = LinearLayout.LayoutParams(0, dp(140), 1f)
                            .apply { if (c > 0) leftMargin = dp(9) }
                        isClickable = true; isFocusable = true
                        setOnClickListener {
                            if (selectMode) {
                                if (file.name in selectedSaved) selectedSaved.remove(file.name)
                                else selectedSaved.add(file.name)
                                renderSaved()
                            } else {
                                openSaved(file)
                            }
                        }
                    }
                    val thumb = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                        inSampleSize = 4
                    })
                    cell.addView(ImageView(this).apply {
                        setImageBitmap(thumb)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    })
                    if (selectMode) {
                        val chosen = file.name in selectedSaved
                        cell.addView(text(if (chosen) "✓" else "", 14f, Color.WHITE, true).apply {
                            gravity = Gravity.CENTER
                            background = GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(if (chosen) RED else Color.TRANSPARENT)
                                setStroke(dp(2), if (chosen) RED else TEXT)
                            }
                            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28)).apply {
                                gravity = Gravity.TOP or Gravity.START
                                leftMargin = dp(8); topMargin = dp(8)
                            }
                        })
                    } else {
                        cell.addView(Button(this).apply {
                            text = "×"; textSize = 16f; setTextColor(TEXT)
                            background = bg(PANEL, 24, LINE); isAllCaps = false
                            contentDescription = "Xóa ảnh kết quả này"
                            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48)).apply {
                                gravity = Gravity.TOP or Gravity.END
                            }
                            setOnClickListener { confirmDelete(listOf(file)) }
                        })
                    }
                    row.addView(cell)
                }
                row.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(9) }
                grid.addView(row)
                i += cols
            }
            scroll.addView(grid)
            root.addView(scroll)
        }

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
            setBackgroundColor(BG)
        }
        if (selectMode) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(secondaryButton("Hủy chọn") {
                selectMode = false; selectedSaved.clear(); renderSaved()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(primaryButton("Xóa đã chọn (${selectedSaved.size})") {
                if (selectedSaved.isEmpty()) toast("Chưa chọn ảnh nào")
                else confirmDelete(savedFiles().filter { it.name in selectedSaved })
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { leftMargin = dp(10) }
            })
            bottom.addView(row)
        } else if (files.isNotEmpty()) {
            bottom.addView(secondaryButton("Xóa tất cả") { confirmDelete(files) }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })
        }
        bottom.addView(text(
            "Xóa tại đây chỉ xóa ảnh kết quả trong ứng dụng. Ảnh gốc trong thư viện của bạn không bị đụng tới.",
            12.5f, MUTED
        ).apply { setPadding(0, dp(10), 0, 0) })
        root.addView(bottom)
        showContent(root)
    }

    private fun confirmDelete(files: List<File>) {
        if (files.isEmpty()) return
        val title = if (files.size == 1) "Xóa ảnh kết quả này?"
            else "Xóa ${files.size} ảnh kết quả?"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Chỉ ảnh kết quả trong ứng dụng bị xóa. Ảnh gốc trong thư viện của bạn vẫn nguyên.")
            .setNegativeButton("Giữ lại", null)
            .setPositiveButton("Xóa") { _, _ ->
                files.forEach { it.delete() }
                selectedSaved.clear(); selectMode = false
                toast("Đã xóa ${files.size} ảnh kết quả. Ảnh gốc vẫn nguyên.")
                renderSaved()
            }
            .show()
    }

    private fun openSaved(file: File) {
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        root.addView(topBar("Ảnh kết quả đã lưu", { renderSaved() }, listOf(
            iconButton("↗", "Chia sẻ kết quả") {
                val uri = Uri.parse(
                    "content://com.naruba200.pose_speed_probe.fileprovider/saved/${file.name}"
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Chia sẻ ảnh kết quả"))
            }
        )))
        root.addView(ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(STAGE_BG)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        })
        showContent(root)
    }

    // ---------- Views ----------
    inner class LogoView(ctx: android.content.Context) : View(ctx) {
        override fun onDraw(canvas: Canvas) {
            val s = width.toFloat()
            val blue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = BLUE; style = Paint.Style.STROKE; strokeWidth = s * 0.06f
            }
            val red = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#E04A3A"); style = Paint.Style.STROKE
                strokeWidth = s * 0.06f
                pathEffect = DashPathEffect(floatArrayOf(s * 0.12f, s * 0.09f), 0f)
            }
            val grey = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = MUTED; style = Paint.Style.STROKE; strokeWidth = s * 0.04f
            }
            val a = RectF(s * 0.08f, s * 0.30f, s * 0.68f, s * 0.90f)
            val b = RectF(s * 0.32f, s * 0.08f, s * 0.92f, s * 0.68f)
            canvas.drawLine(a.left, a.top, b.left, b.top, grey)
            canvas.drawLine(a.right, a.top, b.right, b.top, grey)
            canvas.drawLine(a.right, a.bottom, b.right, b.bottom, grey)
            canvas.drawLine(a.left, a.bottom, b.left, b.bottom, grey)
            canvas.drawRect(b, red)
            canvas.drawRect(a, blue)
        }
    }

    inner class StageView(ctx: android.content.Context) : View(ctx) {
        private var zoom = 1f
        private var panX = 0f
        private var panY = 0f
        private var dragMode = 0 // 0 none, 1 move, 2 resize, 3 rotate, 4 pan
        private var lastX = 0f; private var lastY = 0f
        private var lastAngle = 0.0
        private var dragSnapshot: Snapshot? = null

        private val scaleDetector = ScaleGestureDetector(ctx,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoom = (zoom * detector.scaleFactor).coerceIn(1f, 6f)
                    if (zoom == 1f) { panX = 0f; panY = 0f }
                    invalidate()
                    return true
                }
            })

        init { setBackgroundColor(STAGE_BG) }

        private fun fitScale(): Float {
            val bmp = bitmap ?: return 1f
            return min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        }

        fun toScreen(p: PointF): PointF {
            val bmp = bitmap ?: return p
            val s = fitScale() * zoom
            val ox = (width - bmp.width * s) / 2 + panX
            val oy = (height - bmp.height * s) / 2 + panY
            return PointF(ox + p.x * s, oy + p.y * s)
        }

        private fun toImage(x: Float, y: Float): PointF {
            val bmp = bitmap ?: return PointF(x, y)
            val s = fitScale() * zoom
            val ox = (width - bmp.width * s) / 2 + panX
            val oy = (height - bmp.height * s) / 2 + panY
            return PointF((x - ox) / s, (y - oy) / s)
        }

        fun resizeHandlePos(box: EditableBox): PointF =
            toScreen(PointF(box.corners[10].toFloat(), box.corners[11].toFloat()))

        fun rotateHandlePos(box: EditableBox): PointF {
            val c = toScreen(box.center())
            val top = toScreen(PointF(
                ((box.corners[0] + box.corners[2]) / 2).toFloat(),
                ((box.corners[1] + box.corners[3]) / 2).toFloat()
            ))
            var dx = top.x - c.x; var dy = top.y - c.y
            val len = max(hypot(dx, dy), 1f)
            dx /= len; dy /= len
            return PointF(top.x + dx * dp(32), top.y + dy * dp(32))
        }

        fun tiltHandlePos(box: EditableBox): PointF {
            val c = toScreen(box.center())
            val right = toScreen(PointF(
                ((box.corners[2] + box.corners[10]) / 2).toFloat(),
                ((box.corners[3] + box.corners[11]) / 2).toFloat()
            ))
            var dx = right.x - c.x; var dy = right.y - c.y
            val len = max(hypot(dx, dy), 1f); dx /= len; dy /= len
            return PointF(right.x + dx * dp(32), right.y + dy * dp(32))
        }


        override fun onDraw(canvas: Canvas) {
            val bmp = bitmap ?: return
            val s = fitScale() * zoom
            val ox = (width - bmp.width * s) / 2 + panX
            val oy = (height - bmp.height * s) / 2 + panY
            canvas.drawBitmap(
                bmp, null,
                RectF(ox, oy, ox + bmp.width * s, oy + bmp.height * s),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
            drawOverlay(canvas, s, ox, oy, false)
        }

        private fun pointInBox(box: EditableBox, p: PointF): Boolean {
            // Hit-test both faces: after a 3D turn the visible face
            // may be the back one.
            return pointInFace(box, p, intArrayOf(0, 1, 5, 4)) ||
                pointInFace(box, p, intArrayOf(2, 3, 7, 6))
        }

        private fun pointInFace(box: EditableBox, p: PointF, idx: IntArray): Boolean {
            var inside = false
            var j = idx.size - 1
            for (i in idx.indices) {
                val xi = box.corners[idx[i] * 2]; val yi = box.corners[idx[i] * 2 + 1]
                val xj = box.corners[idx[j] * 2]; val yj = box.corners[idx[j] * 2 + 1]
                if ((yi > p.y) != (yj > p.y) &&
                    p.x < (xj - xi) * (p.y - yi) / (yj - yi) + xi
                ) inside = !inside
                j = i
            }
            return inside
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount > 1) {
                dragMode = 4
                lastX = event.getX(0); lastY = event.getY(0)
                return true
            }
            val img = toImage(event.x, event.y)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x; lastY = event.y
                    dragSnapshot = snapshot()
                    val sel = if (selectedPart > 0) boxes[selectedPart - 1] else null
                    dragMode = when {
                        sel != null && partVisible[selectedPart] &&
                            hypot(event.x - resizeHandlePos(sel).x, event.y - resizeHandlePos(sel).y) < dp(28) -> 2
                        sel != null && partVisible[selectedPart] &&
                            hypot(event.x - tiltHandlePos(sel).x, event.y - tiltHandlePos(sel).y) < dp(30) -> 5
                        sel != null && partVisible[selectedPart] &&
                            hypot(event.x - rotateHandlePos(sel).x, event.y - rotateHandlePos(sel).y) < dp(30) -> 3
                        else -> {
                            var hit = -1
                            for (bi in 0..1) {
                                val b = boxes[bi]
                                if (b != null && partVisible[bi + 1] && pointInBox(b, img)) hit = bi
                            }
                            if (hit >= 0) {
                                if (selectedPart != hit + 1) {
                                    selectedPart = hit + 1
                                    refreshControls()
                                }
                                1
                            } else 4
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dxScreen = event.x - lastX; val dyScreen = event.y - lastY
                    val s = fitScale() * zoom
                    val box = if (selectedPart > 0) boxes[selectedPart - 1] else null
                    when (dragMode) {
                        1 -> if (box != null) {
                            box.shiftPxX += dxScreen / s
                            box.shiftPxY += dyScreen / s
                            box.recompute()
                        }
                        2 -> if (box != null) {
                            val c = box.center()
                            val before = hypot(
                                box.corners[10] - c.x, box.corners[11] - c.y
                            )
                            val after = hypot((img.x - c.x).toDouble(), (img.y - c.y).toDouble())
                            if (before > 1) {
                                val f = (after / before).toFloat().coerceIn(0.5f, 2f)
                                scaleBox(box, f, f)
                            }
                        }
                        // Rotate handle = 3D orbit, like HTML Space+drag:
                        // horizontal drag yaws, vertical drag pitches.
                        // A full screen-width drag is about one full turn.
                        3 -> if (box != null) orbitBox(box, dxScreen.toDouble() / max(width, 1) * 360.0, 0.0)
                        5 -> if (box != null) orbitBox(box, 0.0, -dyScreen.toDouble() / max(height, 1) * 360.0)
                        4 -> if (zoom > 1f) {
                            panX += dxScreen; panY += dyScreen
                        }
                    }
                    lastX = event.x; lastY = event.y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode in 1..3 || dragMode == 5) {
                        val snap = dragSnapshot
                        if (snap != null) {
                            undoStack.addLast(snap)
                            while (undoStack.size > 60) undoStack.removeFirst()
                            redoStack.clear()
                            refreshControls()
                        }
                    }
                    dragMode = 0; dragSnapshot = null
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
