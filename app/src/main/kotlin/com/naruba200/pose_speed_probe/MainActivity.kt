package com.naruba200.pose_speed_probe

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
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
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

// Hộp Dựng Hình v2: pure Kotlin, design from chosen demo-ui.html.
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
            Color.parseColor("#7FC97F"),
            Color.parseColor("#C792EA"), Color.parseColor("#F2EFE9")
        )
        val PART_NAMES = arrayOf("Khung xương", "Hộp ngực", "Hộp chậu")
        // Joints the user can drag by hand (v2). Fingers and toes are
        // excluded: they crowd together and do not move the boxes.
        // 67/68 (left/right acromion) are deliberately excluded:
        // they are not in SKELETON_EDGES, so their draggable dots
        // floated unconnected far from the shoulders whenever the
        // model placed the acromia wide. Shoulders 5/6 remain
        // draggable and drive the same box derivation.
        val CORE_JOINTS = intArrayOf(
            0, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 41, 62, 69
        )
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

    // Result state. bitmap is what is shown/exported (filter applied);
    // rawBitmap is the same orientation without the filter, so filter
    // changes and state saving always start from clean pixels.
    private var bitmap: Bitmap? = null
    private var rawBitmap: Bitmap? = null
    private var filterId = Filters.NONE
    private var gridMode = 0 // 0 off,1 thirds+head,2 thirds,3 golden,4 4x4,5 head,6 diagonal,7 safe
    private var spineOn = true
    private var centreOn = true
    private var centreDashed = true
    private var spineThickness = 1f
    private var spineAlpha = 0.9f
    private var flipParityH = false
    private var flipParityV = false
    private var editingSavedFile: File? = null
    private var pendingGalleryBitmap: Bitmap? = null
    private var pose: PoseResult? = null
    // Person selection (v2 accuracy): when multiple people are detected,
    // the user picks which one gets boxes. Stored here until the full
    // analysis runs.
    private var pendingPersonBox: DoubleArray? = null
    private val boxes = arrayOfNulls<EditableBox>(2) // rib, pelvis
    private val autoBoxes = arrayOfNulls<EditableBox>(2)
    private val partVisible = booleanArrayOf(true, true, true)
    private val partColor = intArrayOf(Color.parseColor("#E8E3D8"), BLUE, BLUE)
    private var selectedPart = 1
    // Editing handles only. Tap outside the selected box hides them
    // for an unobstructed view; tapping a box brings them back.
    private var handlesVisible = true
    private var lineWidth = 2.5f
    private var overlayAlpha = 1f
    private val partLineWidth = floatArrayOf(2.5f,2.5f,2.5f)
    private val partAlpha = floatArrayOf(1f,1f,1f)
    private var warningText: String? = null
    private val editedJoints = mutableSetOf<Int>()

    private val undoStack = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()

    private lateinit var stage: StageView
    private var controlsHost: LinearLayout? = null
    private var footerHost: LinearLayout? = null
    private var controlsScroll: ScrollView? = null
    // Toolbox starts closed: the image gets the height until a
    // footer icon is tapped. Tapping the same icon closes it.
    private var panelHidden = true
    private var footerPanel = ""
    private var currentScreen = "home"
    private val backStack = ArrayDeque<() -> Unit>()
    private fun pushBack(action: () -> Unit) { backStack.addLast(action) }
    private fun goBack() {
        generation++
        if (currentScreen == "saved" && selectMode) { selectMode=false; selectedSaved.clear(); renderSaved(); return }
        val prev = if (backStack.isEmpty()) null else backStack.removeLast()
        if (prev != null) prev() else if (fromShare) finish() else showHome()
    }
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
        // Projected 3D midpoints of the visible face's top and
        // bottom edges: the centre line down the middle of the box.
        // Stored as x1, y1, x2, y2 in image px, recomputed with the
        // corners so it follows yaw/pitch/lean in perspective.
        val centreLine = DoubleArray(4)
        // Back-face top/bottom midpoints (spine anchors) and the
        // projected anterior direction, image px.
        val spineTop = DoubleArray(2)
        val spineBottom = DoubleArray(2)
        val anteriorDir = DoubleArray(2)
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

        // Mirror this box with the image. Corner indices are remapped
        // so the frame keeps anterior = down x lateral, and the edit
        // angles take the sign pattern that reproduces the mirrored
        // projection exactly (verified numerically): horizontal flip
        // yaw/lean negate, pitch keeps; vertical flip yaw/pitch
        // negate, lean keeps.
        fun flipped(horizontal: Boolean): EditableBox {
            val remap = if (horizontal) intArrayOf(1, 0, 3, 2, 5, 4, 7, 6)
                else intArrayOf(2, 3, 0, 1, 6, 7, 4, 5)
            fun m(v: Vec3) = if (horizontal) Vec3(-v.x, v.y, v.z)
                else Vec3(v.x, -v.y, v.z)
            val corners = Array(8) { m(baseCornersCam[remap[it]]) }
            val axes = if (horizontal) Frame(
                Vec3(baseAxes.lateral.x, -baseAxes.lateral.y, -baseAxes.lateral.z),
                m(baseAxes.down), m(baseAxes.anterior)
            ) else Frame(
                m(baseAxes.lateral), m(baseAxes.down),
                Vec3(-baseAxes.anterior.x, baseAxes.anterior.y, -baseAxes.anterior.z)
            )
            val b = EditableBox(corners, axes, focal, cx, cy)
            if (horizontal) {
                b.yawDeg = -yawDeg; b.pitchDeg = pitchDeg; b.leanDeg = -leanDeg
                b.shiftPxX = -shiftPxX; b.shiftPxY = shiftPxY
            } else {
                b.yawDeg = -yawDeg; b.pitchDeg = -pitchDeg; b.leanDeg = leanDeg
                b.shiftPxX = shiftPxX; b.shiftPxY = -shiftPxY
            }
            b.widthScale = widthScale; b.lengthScale = lengthScale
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
            // One transform for corners and centre-line endpoints:
            // take a base camera-space point, express it in the
            // box frame, apply the edit rotations/scales/shift,
            // then project with the same focal length.
            fun project(basePoint: Vec3): Pair<Double, Double> {
                val rel = basePoint - center
                val local = Vec3(
                    rel.dot(baseAxes.lateral) * widthScale,
                    rel.dot(baseAxes.down) * lengthScale,
                    rel.dot(baseAxes.anterior)
                )
                val p = center + shift + lateral * local.x + down * local.y + anterior * local.z
                val z = max(p.z, 0.05)
                return Pair(focal * p.x / z + cx, focal * p.y / z + cy)
            }
            var farZ = Double.NEGATIVE_INFINITY
            for (i in 0 until 8) {
                val (px, py) = project(baseCornersCam[i])
                corners[i * 2] = px
                corners[i * 2 + 1] = py
                // Far-corner test needs camera depth, not pixels.
                val rel = baseCornersCam[i] - center
                val local = Vec3(
                    rel.dot(baseAxes.lateral) * widthScale,
                    rel.dot(baseAxes.down) * lengthScale,
                    rel.dot(baseAxes.anterior)
                )
                val p = center + shift + lateral * local.x + down * local.y + anterior * local.z
                if (p.z > farZ) { farZ = p.z; farCorner = i }
            }
            // Centre line on the FRONT face (0,1,5,4) always: it
            // rotates with the box. When the person turns away the
            // front face is hidden and the renderer dashes it.
            // Endpoints are true 3D edge midpoints projected, not
            // 2D midpoints, so perspective holds as the box turns.
            fun midpoint(a: Int, b: Int) =
                (baseCornersCam[a] + baseCornersCam[b]) * 0.5
            val topMid = project(midpoint(0, 1))
            val bottomMid = project(midpoint(4, 5))
            centreLine[0] = topMid.first; centreLine[1] = topMid.second
            centreLine[2] = bottomMid.first; centreLine[3] = bottomMid.second
            // Spine anchors: back-face (2,3,7,6) top/bottom mids.
            val sTop = project(midpoint(2, 3))
            val sBot = project(midpoint(6, 7))
            spineTop[0] = sTop.first; spineTop[1] = sTop.second
            spineBottom[0] = sBot.first; spineBottom[1] = sBot.second
            // Projected anterior (toward belly) direction: project
            // centre and centre+anterior in edited frame.
            val cProj = project(center)
            val aBase = center + baseAxes.anterior * 0.1
            val aProj = project(aBase)
            anteriorDir[0] = aProj.first - cProj.first
            anteriorDir[1] = aProj.second - cProj.second
        }
    }

    private class Snapshot(
        val boxes: Array<EditableBox?>,
        val autoBoxes: Array<EditableBox?>,
        val visible: BooleanArray,
        val colors: IntArray,
        val lineWidth: Float,
        val alpha: Float,
        val partWidths: FloatArray,
        val partAlphas: FloatArray,
        val joints2d: Array<DoubleArray>?,
        val joints3d: Array<Vec3>?
    )

    private fun snapshot() = Snapshot(
        arrayOf(boxes[0]?.copy(), boxes[1]?.copy()),
        arrayOf(autoBoxes[0]?.copy(), autoBoxes[1]?.copy()),
        partVisible.copyOf(), partColor.copyOf(), lineWidth, overlayAlpha,
        partLineWidth.copyOf(), partAlpha.copyOf(),
        pose?.joints2d?.map { it.copyOf() }?.toTypedArray(),
        pose?.joints3d?.copyOf()
    )

    private fun restore(s: Snapshot) {
        boxes[0] = s.boxes[0]?.copy(); boxes[1] = s.boxes[1]?.copy()
        autoBoxes[0] = s.autoBoxes[0]?.copy(); autoBoxes[1] = s.autoBoxes[1]?.copy()
        s.visible.copyInto(partVisible); s.colors.copyInto(partColor)
        lineWidth = s.lineWidth; overlayAlpha = s.alpha
        s.partWidths.copyInto(partLineWidth); s.partAlphas.copyInto(partAlpha)
        val p = pose
        if (p != null && s.joints2d != null && s.joints3d != null) {
            for (i in 0 until 70) {
                p.joints2d[i][0] = s.joints2d[i][0]
                p.joints2d[i][1] = s.joints2d[i][1]
                // joints3d is a val array of immutable Vec3: replace
                // entries through a fresh PoseResult would lose the
                // boxes, so mutate via reflection-free copy below.
            }
            pose = PoseResult(
                p.joints2d, p.rib, p.pelvis, p.personBox, p.score,
                p.runCount, p.stability, p.unstable, p.guardUsed,
                s.joints3d.copyOf(), p.vertices, p.camTrans,
                p.flipAgreement, p.flipMerged
            )
            // A filter that depends on the skeleton follows the joints.
            if (filterId == Filters.BLUR_BG) applyFilter()
        }
        stage.invalidate(); refreshControls()
    }

    private fun pushUndo() {
        undoStack.addLast(snapshot())
        while (undoStack.size > 60) undoStack.removeFirst()
        redoStack.clear()
    }

    // Shared by the Hoàn tác button and the two-finger tap gesture.
    private fun performUndo() {
        if (undoStack.isEmpty()) return
        redoStack.addLast(snapshot())
        restore(undoStack.removeLast())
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

    // Selectable chip for filters and toggles. 48dp tall so the tap
    // target stays thumb-sized even in a scrolling row.
    private fun chip(label: String, selected: Boolean, onClick: () -> Unit) =
        Button(this).apply {
            text = label; textSize = 13.5f; isAllCaps = false
            setTextColor(if (selected) TEXT else MUTED)
            if (selected) setTypeface(typeface, Typeface.BOLD)
            background = bg(if (selected) PANEL_PRESS else PANEL, 12,
                if (selected) TEXT else LINE)
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            contentDescription = label + if (selected) ", đang chọn" else ""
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
        currentScreen = "home"
        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(26), dp(18), dp(26))
        }
        root.addView(CoverView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(168)
            )
            contentDescription = "Hộp lồng ngực và hộp xương chậu vẽ trên lưới tỉ lệ"
        })
        root.addView(text("Hộp Dựng Hình", 27f, TEXT, true).apply {
            setPadding(0, dp(16), 0, dp(8))
        })
        root.addView(text(
            "Chọn một ảnh người, ứng dụng gắn khung xương cùng hộp lồng ngực và hộp xương chậu để bạn nhìn rõ cấu trúc thân.",
            14.5f, MUTED
        ).apply { setLineSpacing(0f, 1.55f) })
        root.addView(text(
            "Bản 2.6.0: xương sống hình trụ nối hai hộp, đường giữa mặt trước (nét đứt khi quay lưng), thêm lưới tỉ lệ và bộ lọc bóng/nếp gấp.",
            13f, MUTED
        ).apply {
            setLineSpacing(0f, 1.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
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
        row.addView(secondaryButton("Ảnh đã lưu (${savedFiles().size})") { pushBack { showHome() }; showSaved() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(10) }
        })
        root.addView(row)
        root.addView(secondaryButton("Cài đặt màu và nét mặc định") { pushBack { showHome() }; showSettings() }.apply {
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
        currentScreen = "settings"
        loadDefaults()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        root.addView(topBar("Cài đặt", { goBack() }))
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
        currentScreen = "error"
        root.addView(topBar("Không mở được ảnh", { goBack() }))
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

    private fun goBackHome() = goBack()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = goBack()

    // ---------- Processing + Result ----------
    private fun showProcessing(bmp: Bitmap?) {
        currentScreen = "processing"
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
        overlay.addView(text("Đang tìm khung xương và hộp, gồm lượt ảnh lật để đối chiếu…", 14.5f, TEXT).apply {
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
        if (currentScreen == "home") pushBack { showHome() }
        bitmap = bmp
        rawBitmap = bmp
        filterId = Filters.NONE
        gridMode = 0
        flipParityH = false; flipParityV = false
        editingSavedFile = null
        loadDefaults()
        pose = null; boxes[0] = null; boxes[1] = null; editedJoints.clear()
        undoStack.clear(); redoStack.clear()
        pendingPersonBox = null
        showProcessing(bmp)
        val gen = ++generation
        // Step 1: fast person detection only (RTMDet). Full InstantHMR
        // + mhr-body runs after the user picks a person (or automatically
        // when there is just one detection).
        executor.execute {
            try {
                val detections = Pipeline(this).detectAll(bmp)
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    if (detections.isEmpty()) {
                        showError("Không tìm thấy người trong ảnh. Hãy chọn ảnh thấy rõ thân người hơn.")
                    } else if (detections.size == 1) {
                        pendingPersonBox = detections[0].box
                        runFullAnalysis(bmp, detections[0].box, gen)
                    } else {
                        showPersonSelection(bmp, detections, gen)
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (gen == generation)
                        showError("Ảnh này không đọc được. Hãy chọn ảnh khác.")
                }
            }
        }
    }

    // Step 2: full InstantHMR + mhr-body + box derivation, with optional
    // iterative refinement (second pass guided by the first result's
    // boxes + joints to recover head/feet the detector may have cut off).
    private fun runFullAnalysis(bmp: Bitmap, hintBox: DoubleArray, gen: Int) {
        showProcessing(bmp)
        executor.execute {
            try {
                val result1 = Pipeline(this).analyzeEnsemble(bmp, hintBox)
                // Iterative refinement: expand the person box to include
                // head/hands/feet, then re-run for a better fit.
                val refinedBox = Pipeline(this).refinePersonBox(result1, bmp.width, bmp.height)
                val result2 = Pipeline(this).analyzeEnsemble(bmp, refinedBox)
                // Keep the result with lower uncertainty.
                val unc1 = max(result1.rib.uncertainty, result1.pelvis.uncertainty)
                val unc2 = max(result2.rib.uncertainty, result2.pelvis.uncertainty)
                val finalResult = if (unc2 < unc1) result2 else result1
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    pose = finalResult
                    boxes[0] = editable(finalResult.rib); boxes[1] = editable(finalResult.pelvis)
                    autoBoxes[0] = boxes[0]?.copy(); autoBoxes[1] = boxes[1]?.copy()
                    warningText = when {
                        finalResult.pelvis.uncertainty >= 0.35 ->
                            "Hộp xương chậu chưa chắc chắn. Phần hông có thể đang bị che, bạn nên kiểm tra lại hoặc tự kéo hộp."
                        finalResult.rib.uncertainty >= 0.35 ->
                            "Chưa chắc chắn về hộp lồng ngực. Vai có thể đang bị che, bạn nên kiểm tra lại hoặc tự kéo hộp."
                        else -> null
                    }
                    panelHidden = true; footerPanel = ""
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

    // Person selection UI (v2 accuracy): show each detected person as a
    // thumbnail crop with confidence score; user picks which one gets
    // boxes. Fixes the main multi-person failure mode.
    private fun showPersonSelection(bmp: Bitmap, detections: List<Pipeline.Det>, gen: Int) {
        currentScreen = "person_select"
        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(26), dp(18), dp(26))
        }
        root.addView(text("Chọn người", 20f, TEXT, true).apply {
            setPadding(0, 0, 0, dp(16))
        })
        root.addView(text(
            "Ảnh có ${detections.size} người được phát hiện. Chọn người bạn muốn vẽ hộp xương.",
            14f, MUTED
        ).apply { setLineSpacing(0f, 1.5f); setPadding(0, 0, 0, dp(20)) })
        for ((i, det) in detections.withIndex()) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = bg(PANEL, 12, LINE)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            // Thumbnail crop of the detected person.
            val thumbSize = dp(96)
            val personBmp = try {
                val x1 = (det.box[0] * bmp.width).toInt().coerceIn(0, bmp.width - 1)
                val y1 = (det.box[1] * bmp.height).toInt().coerceIn(0, bmp.height - 1)
                val x2 = (det.box[2] * bmp.width).toInt().coerceIn(x1 + 1, bmp.width)
                val y2 = (det.box[3] * bmp.height).toInt().coerceIn(y1 + 1, bmp.height)
                Bitmap.createBitmap(bmp, x1, y1, x2 - x1, y2 - y1)
            } catch (e: Throwable) {
                null
            }
            val thumb = ImageView(this).apply {
                if (personBmp != null) setImageBitmap(personBmp)
                else setImageResource(android.R.drawable.ic_menu_report_image)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize)
            }
            card.addView(thumb)
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { leftMargin = dp(12) }
            }
            info.addView(text("Người ${i + 1}", 15f, TEXT, true))
            info.addView(text("Độ tin cậy: ${(det.score * 100).toInt()}%", 13f, MUTED))
            card.addView(info)
            card.addView(primaryButton("Chọn", {
                pendingPersonBox = det.box
                runFullAnalysis(bmp, det.box, gen)
            }).apply {
                layoutParams = LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { leftMargin = dp(12) }
            })
            root.addView(card)
        }
        root.addView(secondaryButton("Dùng người lớn nhất (tự động)") {
            val best = detections.maxByOrNull { it.score }!!
            pendingPersonBox = best.box
            runFullAnalysis(bmp, best.box, gen)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        })
        scroll.addView(root)
        showContent(scroll)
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
        currentScreen = "result"
        val flipHBtn = iconButton("⇋", "Lật ảnh ngang") { flipImage(true) }
        val flipVBtn = iconButton("⇵", "Lật ảnh dọc") { flipImage(false) }
        val saveBtn = Button(this).apply {
            text = "Lưu"; textSize = 15f; setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD); isAllCaps = false
            background = bg(RED, 11)
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(48))
            setOnClickListener { saveResult() }
        }
        root.addView(topBar("Ảnh tham khảo", { goBack() }, listOf(flipHBtn, flipVBtn, saveBtn)))

        stage = StageView(this)
        // Weighted so hiding the panel (double-tap a footer icon)
        // gives the freed height to the image.
        stage.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.35f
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
            // Capped height: the panel is a toolbox strip, not half
            // the screen. Longer panels scroll inside it.
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(248)
            )
            visibility = if (panelHidden) View.GONE else View.VISIBLE
        }
        controlsScroll = scroll
        controlsHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
        }
        scroll.addView(controlsHost)
        root.addView(scroll)
        footerHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(3), dp(10), dp(5))
            setBackgroundColor(BG)
        }
        root.addView(footerHost)
        showContent(root)
        refreshControls()
    }

    private var lastPartTapAt = 0L
    private var lastPartTapIndex = -1

    private fun refreshControls() {
        val host = controlsHost ?: return
        host.removeAllViews()
        // Minimal icon footer: only the selected panel is shown above it.
        footerHost?.let { footer ->
            footer.removeAllViews()
            val tabs = listOf(
                Triple("parts", "◉", "Phần và hộp"),
                Triple("filters", "◐", "Bộ lọc vẽ"),
                Triple("view", "▦", "Lưới và lưu ảnh"),
                Triple("tools", "↩", "Hoàn tác và đặt lại")
            )
            for ((id, glyph, desc) in tabs) {
                footer.addView(Button(this).apply {
                    text = glyph; textSize = 16f; isAllCaps = false
                    minWidth = 0; minHeight = 0
                    setPadding(0, 0, 0, 0)
                    setTextColor(if (footerPanel == id && !panelHidden) TEXT else MUTED)
                    background = bg(if (footerPanel == id && !panelHidden) PANEL_PRESS else PANEL, 10,
                        if (footerPanel == id && !panelHidden) TEXT else LINE)
                    contentDescription = desc + ", chạm để mở, chạm lại để đóng"
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(40))
                        .apply { leftMargin = dp(4); rightMargin = dp(4) }
                    setOnClickListener {
                        // Tap opens that panel; tapping the same
                        // icon again closes the toolbox entirely.
                        if (!panelHidden && footerPanel == id) {
                            panelHidden = true
                            footerPanel = ""
                        } else {
                            footerPanel = id
                            panelHidden = false
                        }
                        controlsScroll?.visibility =
                            if (panelHidden) View.GONE else View.VISIBLE
                        refreshControls()
                    }
                })
            }
        }
        if (footerPanel == "parts") {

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
        val spineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        spineRow.addView(chip("Xương sống", spineOn) {
            spineOn = !spineOn; stage.invalidate(); refreshControls()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) } })
        spineRow.addView(chip("Đường giữa", centreOn) {
            centreOn = !centreOn; stage.invalidate(); refreshControls()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) } })
        spineRow.addView(chip("Đứt khi quay lưng", centreDashed) {
            centreDashed = !centreDashed; stage.invalidate(); refreshControls()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        host.addView(spineRow)
        if (spineOn) {
            host.addView(sliderRow("Dày xương sống", 0.4f, 2.5f, spineThickness,
                { String.format("%.1f", it) }) { v, _ ->
                spineThickness = v; stage.invalidate()
            })
            host.addView(sliderRow("Đậm xương sống", 20f, 100f, spineAlpha * 100,
                { "${it.roundToInt()}%" }) { v, _ ->
                spineAlpha = v / 100f; stage.invalidate()
            })
        }

        }
        if (footerPanel == "filters") {
        // v2: drawing filters. One scrolling row so five chips never
        // squeeze or overflow a narrow phone.
        host.addView(text("Bộ lọc vẽ", 13f, MUTED).apply {
            setPadding(0, dp(16), 0, dp(8))
        })
        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for ((id, label) in Filters.NAMES) {
            filterRow.addView(chip(label, filterId == id) {
                if (filterId != id) {
                    filterId = id
                    applyFilter()
                    stage.invalidate()
                    refreshControls()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
            })
        }
        filterScroll.addView(filterRow)
        host.addView(filterScroll)
        if (filterId == Filters.BLUR_BG) {
            host.addView(text(
                "Mờ nền giữ vùng quanh khung xương rõ nét. Tóc và quần áo rộng xa khung xương có thể mờ theo nền.",
                12.5f, MUTED
            ).apply { setPadding(0, dp(8), 0, 0); setLineSpacing(0f, 1.45f) })
        }

        }
        if (footerPanel == "view") {
        // Proportion grid + gallery save (flip lives in the top bar)
        val viewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        host.addView(text("Lưới tỉ lệ", 13f, MUTED).apply { setPadding(0, dp(4), 0, dp(8)) })
        val gridScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val gridRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val gridNames = listOf("Tắt lưới", "Chia ba + đầu", "Chia ba", "Tỉ lệ vàng",
            "Lưới 4×4", "Theo đầu", "Đường chéo", "Khung an toàn")
        for ((mode, label) in gridNames.withIndex()) {
            gridRow.addView(chip(label, gridMode == mode) {
                gridMode = mode; stage.invalidate(); refreshControls()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
            })
        }
        gridScroll.addView(gridRow)
        host.addView(gridScroll)
        if (editedJoints.isNotEmpty()) {
            host.addView(secondaryButton("Tạo lại hộp bằng mô hình (giữ khớp đã sửa)") {
                regenerateFromEditedJoints()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            })
            host.addView(text(
                "Mô hình không nhận khớp làm đầu vào trực tiếp. Khớp đã sửa sẽ dẫn vùng cắt người và được giữ cố định khi gộp kết quả mới.",
                12.5f, MUTED
            ).apply { setPadding(0, dp(8), 0, 0); setLineSpacing(0f, 1.45f) })
        }
        host.addView(secondaryButton("Lưu vào thư viện ảnh của máy") {
            renderResult()?.let { saveToGallery(it) }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        }
        if (footerPanel == "parts") {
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
                "Đang chọn: Khung xương. Kéo một khớp tròn để sửa vị trí, hai hộp sẽ tính lại theo khớp mới. Chọn hộp ngực hoặc hộp chậu để chỉnh kích cỡ và góc."
            else
                "Đang chỉnh: $selName: kéo hộp để di chuyển, kéo góc trắng trái/phải để đổi bề ngang, lên/xuống để đổi chiều dài, nút ↻ Xoay ở trên để xoay ngang, nút ↕ Ngửa ở bên phải để ngửa hộp, nút ⟲ Nghiêng ở bên trái kéo ngang để xoay nghiêng. Chạm ngoài hộp để ẩn các nút, chạm vào hộp để hiện lại. Chạm hai ngón để hoàn tác.",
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
                    box.pitchDeg = v.toDouble(); applyAnatomicalConstraints(box); box.recompute(); stage.invalidate()
                })
                host.addView(sliderRow("Độ nghiêng", -180f, 180f, box.leanDeg.toFloat(),
                    { "${it.roundToInt()}°" }) { v, done ->
                    if (done) pushUndoBeforeSlider()
                    box.leanDeg = v.toDouble(); applyAnatomicalConstraints(box); box.recompute(); stage.invalidate()
                })
            }
        }

        }
        if (footerPanel == "tools") {
        pose?.let { p ->
            val agreement = p.flipAgreement
            val info = when {
                p.flipMerged && agreement != null ->
                    "Đã đối chiếu với lượt ảnh lật và gộp hai kết quả. Hai lượt lệch nhau khoảng ${(agreement * 100).roundToInt()}% cạnh ngắn của ảnh."
                agreement != null ->
                    "Lượt ảnh lật lệch quá nhiều so với lượt gốc nên không gộp. Kết quả đang hiện là lượt gốc."
                else -> null
            }
            if (info != null) host.addView(text(info, 12.5f, MUTED).apply {
                setPadding(0, dp(14), 0, 0); setLineSpacing(0f, 1.45f)
            })
        }

        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        tools.addView(secondaryButton("↩ Hoàn tác") {
            performUndo()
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
        applyAnatomicalConstraints(box)
        box.recompute()
    }

    // Anatomical limits so a dragged box can't rotate into a physically
    // impossible orientation (ribcage upside-down, pelvis on its side).
    // Warnings are toasts; the change is still applied so artists can
    // exaggerate poses when they want to.
    private val PITCH_LIMIT = 85.0
    private val LEAN_LIMIT = 45.0

    private fun applyAnatomicalConstraints(box: EditableBox) {
        var violated = false
        if (box.pitchDeg > PITCH_LIMIT) { box.pitchDeg = PITCH_LIMIT; violated = true }
        if (box.pitchDeg < -PITCH_LIMIT) { box.pitchDeg = -PITCH_LIMIT; violated = true }
        if (box.leanDeg > LEAN_LIMIT) { box.leanDeg = LEAN_LIMIT; violated = true }
        if (box.leanDeg < -LEAN_LIMIT) { box.leanDeg = -LEAN_LIMIT; violated = true }
        if (violated) {
            toast("Góc vượt quá giới hạn giải phẫu — hộp vẫn được áp dụng nhưng có thể không khớp thân hình người thật.")
        }
    }

    private fun wrap360(deg: Double): Double {
        var d = deg % 360.0
        if (d > 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return d
    }

    // ---------- v2 filter / flip / joint editing ----------
    private fun applyFilter() {
        val raw = rawBitmap ?: return
        bitmap = Filters.apply(filterId, raw, pose?.joints2d, pose?.personBox)
    }

    // Flip the whole scene: pixels, joints (labels swap on horizontal
    // flip), 3D body, and both boxes with their manual edits. Undo
    // history is cleared because snapshots describe the old
    // orientation and restoring one would misalign every overlay.
    private fun flipImage(horizontal: Boolean) {
        val raw = rawBitmap ?: return
        val p = pose ?: return
        val w = raw.width; val h = raw.height
        val matrix = Matrix().apply {
            if (horizontal) postScale(-1f, 1f) else postScale(1f, -1f)
        }
        rawBitmap = Bitmap.createBitmap(raw, 0, 0, w, h, matrix, true)
        for (i in 0 until 70) {
            if (horizontal) p.joints2d[i][0] = w - p.joints2d[i][0]
            else p.joints2d[i][1] = h - p.joints2d[i][1]
        }
        val joints3d = Array(70) { i ->
            val j = p.joints3d[i]
            if (horizontal) Vec3(-j.x, j.y, j.z) else Vec3(j.x, -j.y, j.z)
        }
        if (horizontal) {
            for (pair in MIRROR_JOINT_PAIRS) {
                val a = pair[0]; val b = pair[1]
                val t2 = p.joints2d[a].copyOf()
                p.joints2d[a][0] = p.joints2d[b][0]
                p.joints2d[a][1] = p.joints2d[b][1]
                p.joints2d[b][0] = t2[0]; p.joints2d[b][1] = t2[1]
                val t3 = joints3d[a]; joints3d[a] = joints3d[b]; joints3d[b] = t3
            }
        }
        val vertices = p.vertices.copyOf()
        var vi = 0
        while (vi + 2 < vertices.size) {
            if (horizontal) vertices[vi] = -vertices[vi]
            else vertices[vi + 1] = -vertices[vi + 1]
            vi += 3
        }
        val personBox = if (horizontal) doubleArrayOf(
            1 - p.personBox[2], p.personBox[1], 1 - p.personBox[0], p.personBox[3]
        ) else doubleArrayOf(
            p.personBox[0], 1 - p.personBox[3], p.personBox[2], 1 - p.personBox[1]
        )
        val camTrans = if (horizontal) Vec3(-p.camTrans.x, p.camTrans.y, p.camTrans.z)
            else Vec3(p.camTrans.x, -p.camTrans.y, p.camTrans.z)
        pose = PoseResult(
            p.joints2d, p.rib, p.pelvis, personBox, p.score,
            p.runCount, p.stability, p.unstable, p.guardUsed,
            joints3d, vertices, camTrans, p.flipAgreement, p.flipMerged
        )
        for (i in 0..1) {
            boxes[i] = boxes[i]?.flipped(horizontal)
            autoBoxes[i] = autoBoxes[i]?.flipped(horizontal)
        }
        if (horizontal) flipParityH = !flipParityH else flipParityV = !flipParityV
        undoStack.clear(); redoStack.clear()
        applyFilter()
        stage.invalidate()
        refreshControls()
        toast(if (horizontal) "Đã lật ngang ảnh và hộp" else "Đã lật dọc ảnh và hộp")
    }

    // Recompute both boxes from the current (possibly hand-dragged)
    // joints. Manual box edits are carried over as relative
    // corrections on top of the new automatic boxes.
    private fun recomputeBoxesFromJoints() {
        val bmp = rawBitmap ?: return
        val p = pose ?: return
        if (p.vertices.isEmpty()) return
        val (rib, pelvis) = Boxes.derive(
            p.joints3d, p.vertices, p.camTrans, p.joints2d,
            p.personBox, bmp.width, bmp.height
        )
        Boxes.applyAutoImprove(rib, rib.uncertainty, bmp.width, bmp.height)
        Boxes.applyAutoImprove(pelvis, pelvis.uncertainty, bmp.width, bmp.height)
        val fresh = arrayOf(editable(rib), editable(pelvis))
        for (i in 0..1) {
            val old = boxes[i]
            if (old != null) {
                fresh[i].yawDeg = old.yawDeg
                fresh[i].pitchDeg = old.pitchDeg
                fresh[i].leanDeg = old.leanDeg
                fresh[i].widthScale = old.widthScale
                fresh[i].lengthScale = old.lengthScale
                fresh[i].shiftPxX = old.shiftPxX
                fresh[i].shiftPxY = old.shiftPxY
                fresh[i].recompute()
            }
            boxes[i] = fresh[i]
            // The reset target becomes the new automatic box without
            // the carried-over manual correction.
            val auto = editable(if (i == 0) rib else pelvis)
            autoBoxes[i] = auto
        }
    }

    // Move one joint to an image-space point: the 2D joint follows
    // the finger, the 3D joint slides in its own depth plane, then
    // the boxes are re-derived from the corrected skeleton.
    private fun moveJoint(index: Int, imgX: Float, imgY: Float) {
        editedJoints.add(index)
        val bmp = rawBitmap ?: return
        val p = pose ?: return
        p.joints2d[index][0] = imgX.toDouble()
        p.joints2d[index][1] = imgY.toDouble()
        val focal = 1.05 * hypot(bmp.width.toDouble(), bmp.height.toDouble())
        val camZ = max(p.joints3d[index].z + p.camTrans.z, 0.05)
        val camX = (imgX - bmp.width / 2.0) * camZ / focal
        val camY = (imgY - bmp.height / 2.0) * camZ / focal
        val updated = p.joints3d.copyOf()
        updated[index] = Vec3(
            camX - p.camTrans.x, camY - p.camTrans.y, p.joints3d[index].z
        )
        pose = PoseResult(
            p.joints2d, p.rib, p.pelvis, p.personBox, p.score,
            p.runCount, p.stability, p.unstable, p.guardUsed,
            updated, p.vertices, p.camTrans, p.flipAgreement, p.flipMerged
        )
        recomputeBoxesFromJoints()
    }


    // Rerun the model guided by hand-corrected joints. Honest
    // mechanism: InstantHMR inputs are image/cliff/crop/cam, there
    // is no joint prompt. So corrected joints (1) define the person
    // crop the model sees, replacing the detector box, and (2) are
    // held fixed afterwards: edited joints keep the user's exact
    // position, boxes are re-derived from the merged skeleton.
    private fun regenerateFromEditedJoints() {
        val bmp = rawBitmap ?: return
        val p = pose ?: return
        if (editedJoints.isEmpty()) return
        val edited = editedJoints.toSet()
        val fixed2d = edited.associateWith { p.joints2d[it].copyOf() }
        // Person crop from all corrected-skeleton joints, expanded.
        var x1 = Double.MAX_VALUE; var y1 = Double.MAX_VALUE
        var x2 = -Double.MAX_VALUE; var y2 = -Double.MAX_VALUE
        for (j in p.joints2d) {
            x1 = min(x1, j[0]); y1 = min(y1, j[1])
            x2 = max(x2, j[0]); y2 = max(y2, j[1])
        }
        val mx = (x2 - x1) * 0.14; val my = (y2 - y1) * 0.08
        val hint = doubleArrayOf(
            ((x1 - mx) / bmp.width).coerceIn(0.0, 0.95),
            ((y1 - my) / bmp.height).coerceIn(0.0, 0.95),
            ((x2 + mx) / bmp.width).coerceIn(0.05, 1.0),
            ((y2 + my) / bmp.height).coerceIn(0.05, 1.0)
        )
        pushUndo()
        showProcessing(bmp)
        val gen = ++generation
        executor.execute {
            try {
                val result = Pipeline(this).analyzeEnsemble(bmp, hint)
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    // Hold edited joints fixed, slide their 3D twins
                    // in-plane like moveJoint does, re-derive boxes.
                    for ((idx, xy) in fixed2d) {
                        result.joints2d[idx][0] = xy[0]
                        result.joints2d[idx][1] = xy[1]
                        val focal = 1.05 * hypot(bmp.width.toDouble(), bmp.height.toDouble())
                        val camZ = max(result.joints3d[idx].z + result.camTrans.z, 0.05)
                        val camX = (xy[0] - bmp.width / 2.0) * camZ / focal
                        val camY = (xy[1] - bmp.height / 2.0) * camZ / focal
                        result.joints3d[idx] = Vec3(
                            camX - result.camTrans.x,
                            camY - result.camTrans.y,
                            result.joints3d[idx].z
                        )
                    }
                    pose = result
                    val (rib, pelvis) = Boxes.derive(
                        result.joints3d, result.vertices, result.camTrans,
                        result.joints2d, result.personBox, bmp.width, bmp.height
                    )
                    Boxes.applyAutoImprove(rib, rib.uncertainty, bmp.width, bmp.height)
                    Boxes.applyAutoImprove(pelvis, pelvis.uncertainty, bmp.width, bmp.height)
                    boxes[0] = editable(rib); boxes[1] = editable(pelvis)
                    autoBoxes[0] = boxes[0]?.copy(); autoBoxes[1] = boxes[1]?.copy()
                    editedJoints.clear()
                    applyFilter()
                    showResult()
                    toast("Đã tạo lại hộp, khớp bạn sửa được giữ nguyên")
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (gen == generation) {
                        showResult()
                        toast("Tạo lại không thành công, giữ kết quả cũ")
                    }
                }
            }
        }
    }

    // ---------- Rendering / save / share ----------
    private fun drawOverlay(canvas: Canvas, scale: Float, ox: Float, oy: Float, forExport: Boolean) {
        val bmp = bitmap ?: return
        val p = pose ?: return
        val lw = max(1.5f, min(bmp.width, bmp.height) / 450f) * lineWidth / 2.5f * scale
        fun X(x: Double) = ox + x.toFloat() * scale
        fun Y(y: Double) = oy + y.toFloat() * scale
        val alphaMul = partAlpha[0]

        if (gridMode != 0) drawProportionGrid(canvas, scale, ox, oy, bmp.width, bmp.height, p)
        if (spineOn) drawSpine(canvas, scale, ox, oy, lw)

        if (partVisible[0]) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = partColor[0]
                alpha = (230 * alphaMul).roundToInt()
                strokeWidth = max(1f, lw * partLineWidth[0]/2.5f * 0.65f)
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
            }
            // Only joints that belong to a drawn bone get a dot.
            // Drawing all 70 also showed face/toe/hand-tip points
            // floating on feet and outside the frame as stray dots.
            val margin = min(bmp.width, bmp.height) * 0.02
            fun usable(j: DoubleArray) = j[0].isFinite() && j[1].isFinite() &&
                j[0] >= -margin && j[0] <= bmp.width + margin &&
                j[1] >= -margin && j[1] <= bmp.height + margin
            val maxBone = max(bmp.width, bmp.height) * 0.85
            val dotted = HashSet<Int>()
            for (e in Boxes.SKELETON_EDGES) {
                val a = p.joints2d[e[0]]; val b = p.joints2d[e[1]]
                if (!usable(a) || !usable(b)) continue
                if (hypot(a[0] - b[0], a[1] - b[1]) > maxBone) continue
                canvas.drawLine(X(a[0]), Y(a[1]), X(b[0]), Y(b[1]), paint)
                dotted.add(e[0]); dotted.add(e[1])
            }
            paint.style = Paint.Style.FILL
            val r = max(2f * scale, lw)
            val drawn = ArrayList<DoubleArray>()
            for (i in dotted) {
                val j = p.joints2d[i]
                // Skip near-duplicate dots (wrist/hand-base pairs
                // often land on the same pixel).
                if (drawn.any { hypot(it[0] - j[0], it[1] - j[1]) < 3.0 }) continue
                drawn.add(j)
                canvas.drawCircle(X(j[0]), Y(j[1]), r, paint)
            }
            if (!forExport && selectedPart == 0) {
                // Draggable core joints get a white ring so the touch
                // targets read clearly over the photo.
                val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE; style = Paint.Style.STROKE
                    strokeWidth = max(1.5f, lw * 0.7f)
                }
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = RED; style = Paint.Style.FILL
                }
                for (i in CORE_JOINTS) {
                    val j = p.joints2d[i]
                    if (!usable(j)) continue
                    canvas.drawCircle(X(j[0]), Y(j[1]), dp(7).toFloat(), fill)
                    canvas.drawCircle(X(j[0]), Y(j[1]), dp(7).toFloat(), ring)
                }
            }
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
            // Front-face centre line, rotating with the box. When
            // the front faces away it is hidden: dashed if that
            // toolbox option is on, otherwise not drawn.
            if (centreOn && (frontVisible || centreDashed)) {
                canvas.drawLine(
                    X(box.centreLine[0]), Y(box.centreLine[1]),
                    X(box.centreLine[2]), Y(box.centreLine[3]),
                    paintFor(0.90f, 0.85f, !frontVisible)
                )
            }

            if (!forExport && handlesVisible && selectedPart == bi + 1) {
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
                val lean = stage.leanHandlePos(box)
                canvas.drawCircle(resize.x, resize.y, hr, handleFill)
                canvas.drawCircle(resize.x, resize.y, hr, handleStroke)
                val c = stage.toScreen(box.center())
                canvas.drawLine(c.x, c.y, rotate.x, rotate.y, handleStroke)
                canvas.drawLine(c.x, c.y, tilt.x, tilt.y, handleStroke)
                canvas.drawLine(c.x, c.y, lean.x, lean.y, handleStroke)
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
                // Label flips below the icon near the stage top so
                // the anti-overlap clamp never clips it off-screen.
                val rotateLabelY = if (rotate.y < dp(56)) rotate.y + hr + dp(18)
                    else rotate.y - hr - dp(6)
                canvas.drawText("Xoay", rotate.x, rotateLabelY, labelPaint)
                canvas.drawCircle(tilt.x, tilt.y, hr + dp(3), handleFill)
                canvas.drawCircle(tilt.x, tilt.y, hr + dp(3), handleStroke)
                canvas.drawText("↕", tilt.x, tilt.y + dp(5), iconPaint)
                val tiltLabelY = if (tilt.y < dp(56)) tilt.y + hr + dp(18)
                    else tilt.y - hr - dp(6)
                canvas.drawText("Ngửa", tilt.x, tiltLabelY, labelPaint)
                canvas.drawCircle(lean.x, lean.y, hr + dp(3), handleFill)
                canvas.drawCircle(lean.x, lean.y, hr + dp(3), handleStroke)
                canvas.drawText("⟲", lean.x, lean.y + dp(5), iconPaint)
                val leanLabelY = if (lean.y < dp(56)) lean.y + hr + dp(18)
                    else lean.y - hr - dp(6)
                canvas.drawText("Nghiêng", lean.x, leanLabelY, labelPaint)
            }
        }
    }


    // Spine cylinder: back-face centre of rib box to back-face
    // centre of pelvis box, extended inside both boxes (fainter
    // there, solid in the gap). The gap segment bows toward the
    // belly (anterior), so the back reads concave like PoseMyArt.
    // Colour follows the rib box colour, never a separate yellow.
    private fun drawSpine(canvas: Canvas, scale: Float, ox: Float, oy: Float, lw: Float) {
        val rib = boxes[0] ?: return
        val pel = boxes[1] ?: return
        if (!partVisible[1] && !partVisible[2]) return
        fun X(x: Double) = ox + x.toFloat() * scale
        fun Y(y: Double) = oy + y.toFloat() * scale
        val color = partColor[1]
        val thick = max(2f, lw * 2.2f * spineThickness)
        fun paint(alphaMul: Float, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            alpha = (255 * spineAlpha * alphaMul).roundToInt().coerceIn(0, 255)
            strokeWidth = w
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        // Inside-box segments, fainter.
        canvas.drawLine(X(rib.spineTop[0]), Y(rib.spineTop[1]),
            X(rib.spineBottom[0]), Y(rib.spineBottom[1]), paint(0.45f, thick))
        canvas.drawLine(X(pel.spineTop[0]), Y(pel.spineTop[1]),
            X(pel.spineBottom[0]), Y(pel.spineBottom[1]), paint(0.45f, thick))
        // Gap segment: cubic bowed toward anterior (belly).
        val x1 = X(rib.spineBottom[0]); val y1 = Y(rib.spineBottom[1])
        val x2 = X(pel.spineTop[0]); val y2 = Y(pel.spineTop[1])
        val gap = hypot(x2 - x1, y2 - y1)
        var ax = ((rib.anteriorDir[0] + pel.anteriorDir[0]) / 2).toFloat() * scale
        var ay = ((rib.anteriorDir[1] + pel.anteriorDir[1]) / 2).toFloat() * scale
        val aLen = hypot(ax, ay)
        if (aLen > 0.01f) { ax /= aLen; ay /= aLen } else { ax = 0f; ay = 0f }
        val bow = gap * 0.28f
        val path = android.graphics.Path().apply {
            moveTo(x1, y1)
            cubicTo(x1 + (x2 - x1) * 0.25f + ax * bow, y1 + (y2 - y1) * 0.25f + ay * bow,
                x1 + (x2 - x1) * 0.75f + ax * bow, y1 + (y2 - y1) * 0.75f + ay * bow,
                x2, y2)
        }
        canvas.drawPath(path, paint(1f, thick))
        // Cylinder side shading: thinner lighter core line.
        canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            alpha = (110 * spineAlpha).roundToInt().coerceIn(0, 255)
            strokeWidth = max(1f, thick * 0.32f)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        })
        // Sparse vertebra rings across the gap segment.
        val ringPaint = paint(0.85f, max(1f, thick * 0.28f))
        val pm = android.graphics.PathMeasure(path, false)
        val pos = FloatArray(2); val tan = FloatArray(2)
        var d = pm.length * 0.22f
        while (d < pm.length * 0.85f) {
            if (pm.getPosTan(d, pos, tan)) {
                val tLen = max(hypot(tan[0], tan[1]), 0.01f)
                val nx = -tan[1] / tLen; val ny = tan[0] / tLen
                val r = thick * 0.62f
                canvas.drawLine(pos[0] - nx * r, pos[1] - ny * r,
                    pos[0] + nx * r, pos[1] + ny * r, ringPaint)
            }
            d += max(pm.length * 0.24f, thick * 2.2f)
        }
    }

    // Proportion grid for drawing: rule-of-thirds lines plus
    // head-unit rows counted down from the estimated crown. Head
    // height is estimated from nose-to-neck distance; it is a
    // measuring aid, not a claim about the person's proportions.
    private fun drawProportionGrid(
        canvas: Canvas, scale: Float, ox: Float, oy: Float,
        imgW: Int, imgH: Int, p: PoseResult
    ) {
        fun X(x: Double) = ox + x.toFloat() * scale
        fun Y(y: Double) = oy + y.toFloat() * scale
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; alpha = 120
            strokeWidth = max(1f, scale)
            style = Paint.Style.STROKE
        }
        val faint = Paint(line).apply { alpha = 55 }
        fun vline(fx: Double, paint: Paint = faint) =
            canvas.drawLine(X(imgW * fx), Y(0.0), X(imgW * fx), Y(imgH.toDouble()), paint)
        fun hline(fy: Double, paint: Paint = faint) =
            canvas.drawLine(X(0.0), Y(imgH * fy), X(imgW.toDouble()), Y(imgH * fy), paint)
        when (gridMode) {
            1, 2 -> { for (i in 1..2) { vline(i / 3.0); hline(i / 3.0) } }
            3 -> { vline(0.382); vline(0.618); hline(0.382); hline(0.618) }
            4 -> { for (i in 1..3) { vline(i / 4.0); hline(i / 4.0) } }
            6 -> {
                canvas.drawLine(X(0.0), Y(0.0), X(imgW.toDouble()), Y(imgH.toDouble()), faint)
                canvas.drawLine(X(imgW.toDouble()), Y(0.0), X(0.0), Y(imgH.toDouble()), faint)
                vline(0.5); hline(0.5)
            }
            7 -> {
                val m = 0.06
                canvas.drawRect(X(imgW * m).toFloat(), Y(imgH * m).toFloat(),
                    X(imgW * (1 - m)).toFloat(), Y(imgH * (1 - m)).toFloat(), faint)
                vline(0.5, line); hline(0.5, line)
            }
        }
        if (gridMode == 1 || gridMode == 2) vline(0.5, line)
        if (gridMode != 1 && gridMode != 5) return
        val nose = p.joints2d[0]; val neck = p.joints2d[69]
        val headH = max(hypot(nose[0] - neck[0], nose[1] - neck[1]) * 1.9, 12.0)
        val crownY = nose[1] - headH * 0.55
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; alpha = 200
            textSize = max(11f, 13f * scale)
            isFakeBoldText = true
            setShadowLayer(3f, 0f, 1f, Color.BLACK)
        }
        var unit = 0
        var y = crownY
        while (y < imgH && unit <= 12) {
            if (y >= 0) {
                canvas.drawLine(X(0.0), Y(y), X(imgW.toDouble()), Y(y), line)
                canvas.drawText("${unit + 1}", X(6.0), Y(y) - 4f, label)
            }
            unit++
            y = crownY + unit * headH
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
        savedDir().listFiles { f ->
            f.name.endsWith(".png") && !f.name.endsWith(".src.png")
        }?.sortedByDescending { it.lastModified() } ?: emptyList()

    // Sidecars for one saved result: <name>.json holds the full edit
    // state, <name>.src.png the clean source pixels. Together they
    // let a saved image reopen in the editor exactly as left.
    private fun stateFileFor(file: File) =
        File(file.parentFile, file.name.removeSuffix(".png") + ".json")
    private fun sourceFileFor(file: File) =
        File(file.parentFile, file.name.removeSuffix(".png") + ".src.png")

    private fun saveResult() {
        val rendered = renderResult() ?: return
        val raw = rawBitmap ?: return
        val stateJson = buildStateJson()
        val target = editingSavedFile
            ?: File(savedDir(), "ket-qua-${System.currentTimeMillis()}.png")
        executor.execute {
            FileOutputStream(target).use {
                rendered.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            FileOutputStream(sourceFileFor(target)).use {
                raw.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            if (stateJson != null) stateFileFor(target).writeText(stateJson)
            runOnUiThread {
                editingSavedFile = target
                toast("Đã lưu ảnh kết quả")
                // Go straight to the saved-images screen once the
                // files are written; Back returns to this editor.
                if (currentScreen == "result") {
                    pushBack { showResult() }
                    showSaved()
                }
            }
        }
    }

    // Full edit state as JSON. Vertices are rounded to 4 decimals;
    // they are only needed so joint dragging can re-derive boxes
    // after reopening, and 0.1mm precision is far beyond need.
    private fun buildStateJson(): String? {
        val p = pose ?: return null
        val raw = rawBitmap ?: return null
        fun vec(v: Vec3) = JSONArray().put(v.x).put(v.y).put(v.z)
        fun boxJson(box: EditableBox?): JSONObject? {
            if (box == null) return null
            val corners = JSONArray()
            for (c in box.baseCornersCam) corners.put(vec(c))
            return JSONObject()
                .put("cornersCam", corners)
                .put("lateral", vec(box.baseAxes.lateral))
                .put("down", vec(box.baseAxes.down))
                .put("anterior", vec(box.baseAxes.anterior))
                .put("yaw", box.yawDeg).put("pitch", box.pitchDeg)
                .put("lean", box.leanDeg)
                .put("widthScale", box.widthScale)
                .put("lengthScale", box.lengthScale)
                .put("shiftX", box.shiftPxX).put("shiftY", box.shiftPxY)
        }
        val joints2d = JSONArray()
        for (j in p.joints2d) joints2d.put(JSONArray().put(j[0]).put(j[1]))
        val joints3d = JSONArray()
        for (j in p.joints3d) joints3d.put(vec(j))
        val vertices = JSONArray()
        for (v in p.vertices) vertices.put((v * 10000).roundToInt() / 10000.0)
        return JSONObject()
            .put("version", 2)
            .put("imageW", raw.width).put("imageH", raw.height)
            .put("filter", filterId).put("grid", gridMode != 0).put("gridMode", gridMode)
            .put("spineOn", spineOn).put("centreOn", centreOn)
            .put("centreDashed", centreDashed)
            .put("spineThickness", spineThickness.toDouble())
            .put("spineAlpha", spineAlpha.toDouble())
            .put("flipH", flipParityH).put("flipV", flipParityV)
            .put("selectedPart", selectedPart)
            .put("visible", JSONArray(partVisible.toList()))
            .put("colors", JSONArray(partColor.toList()))
            .put("partWidths", JSONArray(partLineWidth.toList()))
            .put("partAlphas", JSONArray(partAlpha.toList()))
            .put("lineWidth", lineWidth.toDouble())
            .put("overlayAlpha", overlayAlpha.toDouble())
            .put("joints2d", joints2d).put("joints3d", joints3d)
            .put("vertices", vertices)
            .put("camTrans", vec(p.camTrans))
            .put("personBox", JSONArray(p.personBox.toList()))
            .put("score", p.score)
            .put("rib", boxJson(boxes[0])).put("pelvis", boxJson(boxes[1]))
            .put("autoRib", boxJson(autoBoxes[0]))
            .put("autoPelvis", boxJson(autoBoxes[1]))
            .put("warning", warningText ?: JSONObject.NULL)
            .toString()
    }

    // Save a rendered result into the phone gallery through
    // MediaStore. Android 10+ needs no permission for the app's own
    // Pictures collection entry; older versions ask once.
    private fun saveToGallery(bmp: Bitmap) {
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingGalleryBitmap = bmp
            requestPermissions(
                arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 77
            )
            return
        }
        executor.execute {
            val name = "hop-dung-hinh-${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/Hộp Dựng Hình"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = try {
                contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                )
            } catch (e: Throwable) { null }
            var ok = false
            if (uri != null) {
                try {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                    }
                } catch (e: Throwable) {
                    ok = false
                }
            }
            runOnUiThread {
                toast(
                    if (ok) "Đã lưu vào thư viện ảnh, thư mục Hộp Dựng Hình"
                    else "Không lưu được vào thư viện ảnh. Hãy thử nút Lưu trong ứng dụng."
                )
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 77) return
        val bmp = pendingGalleryBitmap
        pendingGalleryBitmap = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED &&
            bmp != null
        ) {
            saveToGallery(bmp)
        } else {
            toast("Chưa có quyền ghi thư viện ảnh nên chưa lưu được")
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
        currentScreen = "saved"
        val files = savedFiles()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        val title = if (selectMode) "Đã chọn ${selectedSaved.size} ảnh" else "Ảnh kết quả đã lưu"
        root.addView(topBar(title, { goBack() }))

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
                                pushBack { renderSaved() }
                                openSaved(file)
                            }
                        }
                        setOnLongClickListener {
                            if (!selectMode) showSavedMenu(file, files)
                            true
                        }
                        contentDescription = "Ảnh kết quả đã lưu. Nhấn để xem, nhấn giữ để sửa hoặc xóa."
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
        }
        bottom.addView(text(
            if (selectMode) "Chạm để chọn thêm ảnh. Xóa chỉ xóa ảnh kết quả trong ứng dụng, ảnh gốc vẫn nguyên."
            else "Nhấn giữ một ảnh để chỉnh sửa, chia sẻ, chọn nhiều hoặc xóa. Ảnh gốc trong thư viện của bạn không bị đụng tới.",
            12.5f, MUTED
        ).apply { setPadding(0, dp(10), 0, 0) })
        root.addView(bottom)
        showContent(root)
    }

    private fun showSavedMenu(file: File, all: List<File>) {
        val canEdit = stateFileFor(file).exists() && sourceFileFor(file).exists()
        val items = arrayOf(
            if (canEdit) "✎ Chỉnh sửa hộp và khung xương" else "✎ Chỉnh sửa (ảnh cũ chưa có dữ liệu hộp)",
            "Mở xem phóng to",
            "Lưu vào thư viện ảnh của máy",
            "Chia sẻ",
            "Chọn nhiều ảnh",
            "Xóa ảnh này",
            "Xóa tất cả (${all.size})"
        )
        AlertDialog.Builder(this)
            .setTitle("Ảnh kết quả đã lưu")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> if (canEdit) { pushBack { renderSaved() }; reopenSavedForEdit(file) }
                        else toast("Ảnh này lưu từ bản cũ nên chưa có dữ liệu hộp để sửa lại")
                    1 -> { pushBack { renderSaved() }; openSaved(file) }
                    2 -> BitmapFactory.decodeFile(file.absolutePath)?.let { saveToGallery(it) }
                    3 -> {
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
                    4 -> { selectMode = true; selectedSaved.add(file.name); renderSaved() }
                    5 -> confirmDelete(listOf(file))
                    6 -> confirmDelete(all)
                }
            }
            .show()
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
                files.forEach {
                    it.delete()
                    stateFileFor(it).delete()
                    sourceFileFor(it).delete()
                }
                selectedSaved.clear(); selectMode = false
                toast("Đã xóa ${files.size} ảnh kết quả. Ảnh gốc vẫn nguyên.")
                renderSaved()
            }
            .show()
    }

    private fun openSaved(file: File) {
        currentScreen = "savedDetail"
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        root.addView(topBar("Ảnh kết quả đã lưu", { goBack() }, listOf(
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
        root.addView(ZoomImageView(this, bmp).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            contentDescription = "Ảnh kết quả. Chụm hai ngón để phóng to, kéo để di chuyển, chạm hai lần để đặt lại."
        })
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(16))
            setBackgroundColor(BG)
        }
        bottom.addView(text(
            "Chụm hai ngón để phóng to, kéo để di chuyển, chạm hai lần để đặt lại.",
            12.5f, MUTED
        ))
        val canEdit = stateFileFor(file).exists() && sourceFileFor(file).exists()
        if (canEdit) {
            bottom.addView(primaryButton("✎ Sửa lại hộp và khung xương") {
                pushBack { openSaved(file) }
                reopenSavedForEdit(file)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            })
        } else {
            bottom.addView(text(
                "Ảnh này lưu từ bản cũ nên chưa có dữ liệu hộp để sửa lại. Ảnh lưu từ bản 2.0.0 trở đi sẽ sửa tiếp được.",
                13f, MUTED
            ).apply {
                setPadding(0, dp(12), 0, 0); setLineSpacing(0f, 1.45f)
            })
        }
        bottom.addView(secondaryButton("Lưu vào thư viện ảnh của máy") {
            saveToGallery(bmp)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        root.addView(bottom)
        showContent(root)
    }

    // Reopen a saved result in the editor with boxes, joints, filter
    // and style exactly as saved. Saving from here overwrites the
    // same saved entry instead of piling up copies.
    private fun reopenSavedForEdit(file: File) {
        try {
            val src = BitmapFactory.decodeFile(sourceFileFor(file).absolutePath)
                ?: throw IllegalArgumentException("missing source")
            val root = JSONObject(stateFileFor(file).readText())
            fun vecOf(arr: JSONArray) = Vec3(
                arr.getDouble(0), arr.getDouble(1), arr.getDouble(2)
            )
            fun boxOf(obj: JSONObject?): EditableBox? {
                if (obj == null) return null
                val cornersArr = obj.getJSONArray("cornersCam")
                val corners = Array(8) { vecOf(cornersArr.getJSONArray(it)) }
                val axes = Frame(
                    vecOf(obj.getJSONArray("lateral")),
                    vecOf(obj.getJSONArray("down")),
                    vecOf(obj.getJSONArray("anterior"))
                )
                val focal = 1.05 * hypot(src.width.toDouble(), src.height.toDouble())
                val box = EditableBox(
                    corners, axes, focal, src.width / 2.0, src.height / 2.0
                )
                box.yawDeg = obj.optDouble("yaw", 0.0)
                box.pitchDeg = obj.optDouble("pitch", 0.0)
                box.leanDeg = obj.optDouble("lean", 0.0)
                box.widthScale = obj.optDouble("widthScale", 1.0)
                box.lengthScale = obj.optDouble("lengthScale", 1.0)
                box.shiftPxX = obj.optDouble("shiftX", 0.0)
                box.shiftPxY = obj.optDouble("shiftY", 0.0)
                box.recompute()
                return box
            }
            val joints2dArr = root.getJSONArray("joints2d")
            val joints2d = Array(70) { i ->
                val a = joints2dArr.getJSONArray(i)
                doubleArrayOf(a.getDouble(0), a.getDouble(1))
            }
            val joints3dArr = root.getJSONArray("joints3d")
            val joints3d = Array(70) { vecOf(joints3dArr.getJSONArray(it)) }
            val verticesArr = root.optJSONArray("vertices")
            val vertices = if (verticesArr != null) {
                FloatArray(verticesArr.length()) { verticesArr.getDouble(it).toFloat() }
            } else FloatArray(0)
            val personBoxArr = root.getJSONArray("personBox")
            val personBox = DoubleArray(4) { personBoxArr.getDouble(it) }
            val rib = boxOf(root.optJSONObject("rib"))
            val pelvis = boxOf(root.optJSONObject("pelvis"))
            // PoseResult boxes are only read for uncertainty display;
            // rebuild light stand-ins from the editable corners.
            fun standIn(name: String, box: EditableBox?): Box3D {
                val cornersCam = box?.baseCornersCam
                    ?: Array(8) { Vec3(0.0, 0.0, 1.0) }
                val axes = box?.baseAxes ?: Frame(
                    Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, -1.0)
                )
                val corners2d = Array(8) { i ->
                    doubleArrayOf(
                        box?.corners?.get(i * 2) ?: 0.0,
                        box?.corners?.get(i * 2 + 1) ?: 0.0
                    )
                }
                var centre = Vec3(0.0, 0.0, 0.0)
                for (c in cornersCam) centre += c
                return Box3D(
                    name, cornersCam, corners2d, axes, centre * 0.125,
                    0.0, 0.0, 0.0, 0.0
                )
            }
            rawBitmap = src
            filterId = root.optString("filter", Filters.NONE)
gridMode = root.optInt("gridMode", if (root.optBoolean("grid", false)) 1 else 0)
            spineOn = root.optBoolean("spineOn", true)
            centreOn = root.optBoolean("centreOn", true)
            centreDashed = root.optBoolean("centreDashed", true)
            spineThickness = root.optDouble("spineThickness", 1.0).toFloat()
            spineAlpha = root.optDouble("spineAlpha", 0.9).toFloat()
            flipParityH = root.optBoolean("flipH", false)
            flipParityV = root.optBoolean("flipV", false)
            selectedPart = root.optInt("selectedPart", 1).coerceIn(0, 2)
            val visible = root.optJSONArray("visible")
            if (visible != null) for (i in 0..2) {
                partVisible[i] = visible.optBoolean(i, true)
            }
            val colors = root.optJSONArray("colors")
            if (colors != null) for (i in 0..2) {
                val savedColor = colors.optInt(i, partColor[i])
                partColor[i] = if (savedColor == Color.parseColor("#E8B34B")) BLUE else savedColor
            }
            val widths = root.optJSONArray("partWidths")
            if (widths != null) for (i in 0..2) {
                partLineWidth[i] = widths.optDouble(i, 2.5).toFloat()
            }
            val alphas = root.optJSONArray("partAlphas")
            if (alphas != null) for (i in 0..2) {
                partAlpha[i] = alphas.optDouble(i, 1.0).toFloat()
            }
            lineWidth = root.optDouble("lineWidth", 2.5).toFloat()
            overlayAlpha = root.optDouble("overlayAlpha", 1.0).toFloat()
            warningText = if (root.isNull("warning")) null
                else root.optString("warning").ifEmpty { null }
            pose = PoseResult(
                joints2d, standIn("rib", rib), standIn("pelvis", pelvis),
                personBox, root.optDouble("score", 0.0),
                joints3d = joints3d, vertices = vertices,
                camTrans = vecOf(root.getJSONArray("camTrans"))
            )
            boxes[0] = rib; boxes[1] = pelvis
            autoBoxes[0] = boxOf(root.optJSONObject("autoRib")) ?: rib?.copy()
            autoBoxes[1] = boxOf(root.optJSONObject("autoPelvis")) ?: pelvis?.copy()
            undoStack.clear(); redoStack.clear()
            editingSavedFile = file
            fromShare = false
            applyFilter()
            panelHidden = true; footerPanel = ""
            showResult()
            toast("Đã mở lại ảnh đã lưu để sửa tiếp")
        } catch (e: Throwable) {
            toast("Không mở lại được dữ liệu sửa của ảnh này")
        }
    }

    // ---------- Views ----------
    // Home cover: the product in one drawing. Blue rib box and red
    // dashed pelvis box over a faint proportion grid, with the spine
    // dots running through both. Same motif as the app icon.
    inner class CoverView(ctx: android.content.Context) : View(ctx) {
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PANEL }
            canvas.drawRoundRect(RectF(0f, 0f, w, h), dp(18).toFloat(), dp(18).toFloat(), panel)
            val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; alpha = 26; strokeWidth = 1.5f
                style = Paint.Style.STROKE
            }
            for (i in 1..3) {
                canvas.drawLine(w * i / 4, dp(10).toFloat(), w * i / 4, h - dp(10), grid)
                canvas.drawLine(dp(10).toFloat(), h * i / 4, w - dp(10), h * i / 4, grid)
            }
            // Figure centre, slightly right so the boxes read as the subject.
            val cx = w * 0.52f
            val headR = h * 0.085f
            val headCy = h * 0.17f
            val bone = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#E8E3D8"); style = Paint.Style.STROKE
                strokeWidth = h * 0.018f; strokeCap = Paint.Cap.ROUND
            }
            canvas.drawCircle(cx, headCy, headR, bone)
            // Spine through both boxes, then simple limb lines.
            canvas.drawLine(cx, headCy + headR, cx - w * 0.015f, h * 0.80f, bone)
            canvas.drawLine(cx - w * 0.10f, h * 0.34f, cx + w * 0.10f, h * 0.34f, bone)
            canvas.drawLine(cx - w * 0.10f, h * 0.34f, cx - w * 0.16f, h * 0.58f, bone)
            canvas.drawLine(cx + w * 0.10f, h * 0.34f, cx + w * 0.17f, h * 0.52f, bone)
            canvas.drawLine(cx - w * 0.055f, h * 0.80f, cx - w * 0.09f, h * 0.97f, bone)
            canvas.drawLine(cx + w * 0.045f, h * 0.80f, cx + w * 0.11f, h * 0.95f, bone)

            fun box3d(
                left: Float, top: Float, right: Float, bottom: Float,
                dx: Float, dy: Float, color: Int, dashed: Boolean
            ) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = color; style = Paint.Style.STROKE
                    strokeWidth = h * 0.022f; strokeJoin = Paint.Join.ROUND
                    if (dashed) pathEffect = DashPathEffect(
                        floatArrayOf(h * 0.045f, h * 0.035f), 0f
                    )
                }
                val back = Paint(paint).apply { alpha = 130 }
                canvas.drawRect(left + dx, top + dy, right + dx, bottom + dy, back)
                canvas.drawLine(left, top, left + dx, top + dy, back)
                canvas.drawLine(right, top, right + dx, top + dy, back)
                canvas.drawLine(right, bottom, right + dx, bottom + dy, back)
                canvas.drawLine(left, bottom, left + dx, bottom + dy, back)
                canvas.drawRect(left, top, right, bottom, paint)
            }
            box3d(
                cx - w * 0.135f, h * 0.285f, cx + w * 0.135f, h * 0.585f,
                w * 0.055f, -h * 0.055f, BLUE, false
            )
            box3d(
                cx - w * 0.115f, h * 0.645f, cx + w * 0.115f, h * 0.845f,
                w * 0.05f, -h * 0.045f, Color.parseColor("#E04A3A"), true
            )
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; style = Paint.Style.FILL
            }
            for (fy in listOf(0.34f, 0.50f, 0.68f, 0.80f)) {
                canvas.drawCircle(cx - w * 0.008f, h * fy, h * 0.016f, dot)
            }
        }
    }

    // Pinch-zoom viewer for saved results: two-finger scale, drag to
    // pan while zoomed, double tap to reset.
    inner class ZoomImageView(
        ctx: android.content.Context, private val bmp: Bitmap
    ) : View(ctx) {
        private var zoom = 1f
        private var panX = 0f
        private var panY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var lastTapAt = 0L

        private val scaleDetector = ScaleGestureDetector(ctx,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoom = (zoom * detector.scaleFactor).coerceIn(1f, 8f)
                    if (zoom == 1f) { panX = 0f; panY = 0f }
                    invalidate()
                    return true
                }
            })

        init { setBackgroundColor(STAGE_BG) }

        override fun onDraw(canvas: Canvas) {
            val fit = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            val s = fit * zoom
            val ox = (width - bmp.width * s) / 2 + panX
            val oy = (height - bmp.height * s) / 2 + panY
            canvas.drawBitmap(
                bmp, null,
                RectF(ox, oy, ox + bmp.width * s, oy + bmp.height * s),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val now = System.currentTimeMillis()
                    if (now - lastTapAt < 300) {
                        zoom = 1f; panX = 0f; panY = 0f
                        invalidate()
                    }
                    lastTapAt = now
                    lastX = event.x; lastY = event.y
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1 && zoom > 1f) {
                        panX += event.x - lastX
                        panY += event.y - lastY
                        invalidate()
                    }
                    lastX = event.x; lastY = event.y
                    return true
                }
            }
            return true
        }
    }

    inner class StageView(ctx: android.content.Context) : View(ctx) {
        private var zoom = 1f
        private var panX = 0f
        private var panY = 0f
        private var dragMode = 0 // 0 none, 1 move, 2 resize, 3 rotate, 4 pan, 5 tilt, 6 joint, 7 lean
        private var dragJoint = -1
        private var lastX = 0f; private var lastY = 0f
        private var lastAngle = 0.0
        private var dragSnapshot: Snapshot? = null
        // Tap tracking for hide/show handles: a short touch that
        // starts outside every box hides the icons; a touch that
        // starts on a box shows them again. Drags (pan/move) do
        // not toggle, so zooming around never hides them by accident.
        private var downX = 0f; private var downY = 0f
        private var downOutsideBox = false
        // Two-finger tap = undo. Candidate only when both fingers
        // land near-simultaneously, lift quickly, and neither the
        // centroid nor the finger span moves much, so pinch zoom
        // and two-finger pan never trigger it.
        private var firstDownAt = 0L
        private var twoFingerCandidate = false
        private var twoFingerStartX = 0f; private var twoFingerStartY = 0f
        private var twoFingerStartSpan = 0f
        private var twoFingerStartZoom = 1f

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

        // Handle layout in screen space. The old anchors followed
        // the box's own top/right edges, so a strong yaw swung
        // Xoay and Ngửa onto each other and taps hit the wrong
        // icon. Anchors are now fixed screen sides of the box's
        // screen bounds (Xoay above, Ngửa right, resize at the
        // bottom-right corner), then a separation pass pushes any
        // pair closer than 72dp apart and clamps all three inside
        // the stage. Icons still travel with the box, but their
        // relative layout never collapses when it rotates.
        fun handlePositions(box: EditableBox): Array<PointF> {
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (i in 0 until 8) {
                val sp = toScreen(PointF(
                    box.corners[i * 2].toFloat(), box.corners[i * 2 + 1].toFloat()
                ))
                minX = min(minX, sp.x); maxX = max(maxX, sp.x)
                minY = min(minY, sp.y); maxY = max(maxY, sp.y)
            }
            val midX = (minX + maxX) / 2
            val midY = (minY + maxY) / 2
            // Order: resize, rotate, tilt, lean. Lean sits on the
            // left side, opposite Ngửa, so the four anchors start
            // on four different sides before separation runs.
            val pts = arrayOf(
                PointF(maxX + dp(16), maxY + dp(16)),
                PointF(midX, minY - dp(42)),
                PointF(maxX + dp(42), midY),
                PointF(minX - dp(42), midY)
            )
            val minSep = dp(72).toFloat()
            val marginX = dp(30).toFloat()
            val marginTop = dp(30).toFloat()
            val marginBottom = dp(30).toFloat()
            fun clampAll() {
                for (p in pts) {
                    p.x = p.x.coerceIn(marginX, max(marginX, width - marginX))
                    p.y = p.y.coerceIn(marginTop, max(marginTop, height - marginBottom))
                }
            }
            // Separation pass for all four handles, lean included.
            // Boundary-aware: when clamping at a stage edge eats
            // half the push, the other handle takes the full
            // remaining distance, so edge boxes keep minSep too.
            repeat(32) {
                clampAll()
                for (a in pts.indices) {
                    for (b in a + 1 until pts.size) {
                        var dx = pts[b].x - pts[a].x
                        var dy = pts[b].y - pts[a].y
                        var dist = hypot(dx, dy)
                        if (dist < 0.01f) { dx = 1f; dy = 0f; dist = 1f }
                        if (dist < minSep) {
                            val push = (minSep - dist) / 2
                            val ux = dx / dist; val uy = dy / dist
                            pts[a].x -= ux * push; pts[a].y -= uy * push
                            pts[b].x += ux * push; pts[b].y += uy * push
                            clampAll()
                            if (hypot(pts[b].x - pts[a].x, pts[b].y - pts[a].y) < minSep) {
                                pts[b].x = pts[a].x + ux * minSep
                                pts[b].y = pts[a].y + uy * minSep
                                clampAll()
                            }
                            if (hypot(pts[b].x - pts[a].x, pts[b].y - pts[a].y) < minSep) {
                                pts[a].x = pts[b].x - ux * minSep
                                pts[a].y = pts[b].y - uy * minSep
                                clampAll()
                            }
                        }
                    }
                }
            }
            clampAll()
            return pts
        }

        fun resizeHandlePos(box: EditableBox): PointF = handlePositions(box)[0]
        fun rotateHandlePos(box: EditableBox): PointF = handlePositions(box)[1]
        fun tiltHandlePos(box: EditableBox): PointF = handlePositions(box)[2]
        fun leanHandlePos(box: EditableBox): PointF = handlePositions(box)[3]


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

        // Generous box hit area in screen px: inside either face,
        // near any corner/edge, or inside the screen bbox padded
        // by 30dp. Thin tilted boxes were nearly impossible to
        // grab while zoomed, so the image panned instead.
        private fun boxHit(box: EditableBox, img: PointF, sx: Float, sy: Float): Boolean {
            if (pointInBox(box, img)) return true
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (i in 0 until 8) {
                val sp = toScreen(PointF(box.corners[i * 2].toFloat(), box.corners[i * 2 + 1].toFloat()))
                if (hypot(sx - sp.x, sy - sp.y) < dp(36)) return true
                minX = min(minX, sp.x); maxX = max(maxX, sp.x)
                minY = min(minY, sp.y); maxY = max(maxY, sp.y)
            }
            val pad = dp(30).toFloat()
            return sx in (minX - pad)..(maxX + pad) && sy in (minY - pad)..(maxY + pad)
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
            // Two-finger tap tracking runs before the pinch/pan
            // branch below, which would otherwise swallow it.
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount == 2 &&
                        System.currentTimeMillis() - firstDownAt < 400
                    ) {
                        twoFingerCandidate = true
                        twoFingerStartX = (event.getX(0) + event.getX(1)) / 2
                        twoFingerStartY = (event.getY(0) + event.getY(1)) / 2
                        twoFingerStartSpan = hypot(
                            event.getX(0) - event.getX(1),
                            event.getY(0) - event.getY(1)
                        )
                        twoFingerStartZoom = zoom
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (twoFingerCandidate && event.pointerCount == 2) {
                        val cx = (event.getX(0) + event.getX(1)) / 2
                        val cy = (event.getY(0) + event.getY(1)) / 2
                        val span = hypot(
                            event.getX(0) - event.getX(1),
                            event.getY(0) - event.getY(1)
                        )
                        // Any pinch movement cancels undo: centroid
                        // drift, finger-span change, or an actual
                        // zoom change from the scale detector.
                        if (hypot(cx - twoFingerStartX, cy - twoFingerStartY) > dp(24) ||
                            abs(span - twoFingerStartSpan) > dp(24) ||
                            abs(zoom - twoFingerStartZoom) > 0.01f
                        ) twoFingerCandidate = false
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (twoFingerCandidate &&
                        System.currentTimeMillis() - firstDownAt < 500
                    ) {
                        twoFingerCandidate = false
                        dragMode = 0; dragSnapshot = null
                        performUndo()
                        return true
                    }
                    twoFingerCandidate = false
                }
                MotionEvent.ACTION_CANCEL -> twoFingerCandidate = false
            }
            if (event.pointerCount > 1) {
                dragMode = 4
                lastX = event.getX(0); lastY = event.getY(0)
                return true
            }
            val img = toImage(event.x, event.y)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    lastX = event.x; lastY = event.y
                    downX = event.x; downY = event.y
                    downOutsideBox = false
                    firstDownAt = System.currentTimeMillis()
                    twoFingerCandidate = false
                    dragSnapshot = snapshot()
                    val sel = if (selectedPart > 0) boxes[selectedPart - 1] else null
                    dragJoint = -1
                    if (selectedPart == 0 && partVisible[0]) {
                        val p = pose
                        if (p != null) {
                            var bestDist = dp(44).toFloat()
                            for (i in CORE_JOINTS) {
                                val sp = toScreen(PointF(
                                    p.joints2d[i][0].toFloat(),
                                    p.joints2d[i][1].toFloat()
                                ))
                                val d = hypot(event.x - sp.x, event.y - sp.y)
                                if (d < bestDist) { bestDist = d; dragJoint = i }
                            }
                        }
                    }
                    // Nearest visible handle wins. Hit circles are
                    // generous, so priority order alone could pick
                    // the wrong icon where circles overlap; distance
                    // to the icon centre decides. Hidden handles are
                    // not touchable at all.
                    var handleMode = 0
                    if (handlesVisible && sel != null && partVisible[selectedPart]) {
                        val pts = handlePositions(sel)
                        val modes = intArrayOf(2, 3, 5, 7) // resize, rotate, tilt, lean
                        var best = dp(46).toFloat()
                        for (i in pts.indices) {
                            val d = hypot(event.x - pts[i].x, event.y - pts[i].y)
                            if (d < best) { best = d; handleMode = modes[i] }
                        }
                    }
                    dragMode = when {
                        dragJoint >= 0 -> 6
                        handleMode != 0 -> handleMode
                        else -> {
                            // Selected box first, then the other;
                            // image pan only when both miss.
                            var hit = -1
                            val order = if (selectedPart > 0)
                                listOf(selectedPart - 1, 1 - (selectedPart - 1))
                            else listOf(0, 1)
                            for (bi in order) {
                                val b = boxes[bi]
                                if (hit < 0 && b != null && partVisible[bi + 1] &&
                                    boxHit(b, img, event.x, event.y)) hit = bi
                            }
                            if (hit >= 0) {
                                // Tapping a box brings the icons back.
                                if (!handlesVisible) {
                                    handlesVisible = true
                                    invalidate()
                                }
                                if (selectedPart != hit + 1) {
                                    selectedPart = hit + 1
                                    refreshControls()
                                }
                                1
                            } else {
                                downOutsideBox = true
                                4
                            }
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
                        // Resize by drag direction: left/right only
                        // changes width, up/down only changes length.
                        // Exponential factors keep the feel even at
                        // any current size; about 180dp of drag
                        // doubles or halves that one dimension.
                        2 -> if (box != null) {
                            val unit = dp(180).toFloat()
                            scaleBox(
                                box,
                                exp(dxScreen / unit),
                                exp(dyScreen / unit)
                            )
                        }
                        // Rotate handle = 3D orbit, like HTML Space+drag:
                        // horizontal drag yaws, vertical drag pitches.
                        // A full screen-width drag is about one full turn.
                        3 -> if (box != null) orbitBox(box, dxScreen.toDouble() / max(width, 1) * 360.0, 0.0)
                        5 -> if (box != null) orbitBox(box, 0.0, -dyScreen.toDouble() / max(height, 1) * 360.0)
                        // Lean/roll around the box anterior axis:
                        // horizontal drag rolls it, full width drag
                        // is about one full turn, same feel as Xoay.
                        7 -> if (box != null) {
                            box.leanDeg = wrap360(
                                box.leanDeg + dxScreen.toDouble() / max(width, 1) * 360.0
                            )
                            box.recompute()
                        }
                        4 -> if (zoom > 1f) {
                            panX += dxScreen; panY += dyScreen
                        }
                        6 -> if (dragJoint >= 0) {
                            moveJoint(dragJoint, img.x, img.y)
                        }
                    }
                    lastX = event.x; lastY = event.y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // Tap outside every box: hide the icons so the
                    // box can be seen clean. A real drag (pan) is
                    // longer than tap slop and does not hide them.
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        downOutsideBox &&
                        hypot(event.x - downX, event.y - downY) < dp(12)
                    ) {
                        handlesVisible = false
                        invalidate()
                    }
                    downOutsideBox = false
                    if (dragMode in 1..3 || dragMode == 5 || dragMode == 6 || dragMode == 7) {
                        if (dragMode == 6 && filterId == Filters.BLUR_BG) {
                            applyFilter()
                        }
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
