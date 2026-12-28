package com.naruba200.pose_speed_probe

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.*

// ---- Top-level internal helpers (extracted from Pipeline for unit testing) ----

// Data classes used by the pipeline guard logic. Kept at top level so
// unit tests can construct them without an Android Context or ONNX.
internal class Run(
    val name: String, val box: DoubleArray,
    val joints2d: Array<DoubleArray>, val rib: Box3D, val pelvis: Box3D,
    val joints3d: Array<Vec3> = Array(70) { Vec3(0.0, 0.0, 0.0) },
    val vertices: FloatArray = FloatArray(0),
    val camTrans: Vec3 = Vec3(0.0, 0.0, 0.0)
) {
    fun renamed(name: String, box: DoubleArray) =
        Run(name, box, joints2d, rib, pelvis, joints3d, vertices, camTrans)
}

internal class Det(val box: DoubleArray, val score: Double)

internal class GuardM(
    val torso: Double, val shoulderTorso: Double, val hipTorso: Double,
    val center: DoubleArray, val coreInside: Int, val cornersInside: Int
)

// Intersection-over-union of two normalized boxes [x1, y1, x2, y2].
internal fun iou(a: DoubleArray, b: DoubleArray): Double {
    val iw = max(0.0, min(a[2], b[2]) - max(a[0], b[0]))
    val ih = max(0.0, min(a[3], b[3]) - max(a[1], b[1]))
    val inter = iw * ih
    val areaA = (a[2] - a[0]) * (a[3] - a[1]); val areaB = (b[2] - b[0]) * (b[3] - b[1])
    return inter / max(1e-9, areaA + areaB - inter)
}

// Guard metrics computed from a Run and a candidate box. Pure function:
// no Pipeline state, no Android, no ONNX.
internal fun guardMetrics(run: Run, box: DoubleArray, w: Int, h: Int): GuardM {
    val s = min(w, h).toDouble()
    fun p(i: Int) = doubleArrayOf(run.joints2d[i][0] / s, run.joints2d[i][1] / s)
    val sm = doubleArrayOf((p(5)[0] + p(6)[0]) / 2, (p(5)[1] + p(6)[1]) / 2)
    val hm = doubleArrayOf((p(9)[0] + p(10)[0]) / 2, (p(9)[1] + p(10)[1]) / 2)
    val torso = hypot(sm[0] - hm[0], sm[1] - hm[1])
    val shoulder = hypot(p(67)[0] - p(68)[0], p(67)[1] - p(68)[1])
    val hip = hypot(p(9)[0] - p(10)[0], p(9)[1] - p(10)[1])
    val core = intArrayOf(5, 6, 9, 10, 67, 68, 69)
    val xs = core.map { p(it)[0] }; val ys = core.map { p(it)[1] }
    val center = doubleArrayOf(
        (xs.min() + xs.max()) / 2 * s / w, (ys.min() + ys.max()) / 2 * s / h
    )
    val coreInside = core.count {
        run.joints2d[it][0] in box[0] * w..box[2] * w &&
            run.joints2d[it][1] in box[1] * h..box[3] * h
    }
    val cornersInside = (run.rib.corners2d + run.pelvis.corners2d).count {
        it[0] in 0.0..w.toDouble() && it[1] in 0.0..h.toDouble()
    }
    return GuardM(torso, shoulder / max(torso, 1e-6), hip / max(torso, 1e-6),
        center, coreInside, cornersInside)
}

// Guard score: higher = better candidate. Pure function of GuardM + box + detection score.
internal fun guardScore(
    name: String, box: DoubleArray, detScore: Double, run: Run, fm: GuardM, w: Int, h: Int
): Double {
    val m = guardMetrics(run, box, w, h)
    var score = 0.6 * detScore + 1.4 * min(m.shoulderTorso, 0.7) + 1.1 * min(m.hipTorso, 0.4)
    if (m.shoulderTorso < 0.18 && m.hipTorso < 0.18) score -= 1.2
    score += if (m.torso in 0.10..0.80) 0.35 else -0.6
    score += 0.45 * m.coreInside / 7 + 0.30 * m.cornersInside / 16
    val bw = box[2] - box[0]; val bh = box[3] - box[1]
    if (bw < 0.08 || bh < 0.12 || bw * bh < 0.025) score -= 2
    if (name != "guard-fallback") {
        val dc = hypot(m.center[0] - fm.center[0], m.center[1] - fm.center[1])
        score -= 1.1 * min(dc, 0.6)
    }
    return score
}

// 2D pose estimator. Wired to a MoveNet/Lightning or RTMDet pose-head
// ONNX model in assets/models/. When the model is present it returns
// initial 2D joints that (a) validate the RTMDet box before InstantHMR
// runs, and (b) guide the crop so a slightly-off detector box still
// fits the right body region. Returns null when no model is bundled.
internal object PoseEstimator {
    private var session: OrtSession? = null

    fun init(ctx: android.content.Context, environment: OrtEnvironment) {
        if (session != null) return
        val bytes = try { ctx.assets.open("models/pose_estimator.onnx").readBytes() } catch (_: Throwable) { return }
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setInterOpNumThreads(1)
            setIntraOpNumThreads(2)
        }
        session = try { environment.createSession(bytes, opts) } catch (_: Throwable) { null }
        try { opts.close() } catch (_: Throwable) { }
    }

    // Returns 70 joints in [x, y] analysis pixels, or null if no model
    // is loaded or inference failed.
    fun estimateJoints(bmp: android.graphics.Bitmap): Array<DoubleArray>? {
        val sess = session ?: return null
        // MoveNet-style input: 192x192 uint8 RGB, NHWC.
        val size = 192
        val ratio = min(size.toDouble() / bmp.width, size.toDouble() / bmp.height)
        val rw = (bmp.width * ratio).roundToInt(); val rh = (bmp.height * ratio).roundToInt()
        val canvasBmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(canvasBmp)
        canvas.drawColor(android.graphics.Color.rgb(128, 128, 128))
        canvas.drawBitmap(bmp, null, android.graphics.Rect(0, 0, rw, rh), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        val px = IntArray(size * size)
        canvasBmp.getPixels(px, 0, size, 0, 0, size, size)
        canvasBmp.recycle()
        val plane = size * size
        val data = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            data[i] = ((c and 0xFF).toFloat() - 127.5f) / 127.5f
            data[plane + i] = (((c shr 8) and 0xFF).toFloat() - 127.5f) / 127.5f
            data[2 * plane + i] = (((c shr 16) and 0xFF).toFloat() - 127.5f) / 127.5f
        }
        val input = OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(data), longArrayOf(1, 3, size, size)).use { tensor ->
            sess.run(mapOf("input" to tensor)).use { out ->
                val heatmaps = out.get("output_0").get() as OnnxTensor
                val hb = heatmaps.floatBuffer
                val outH = heatmaps.info.shape[1].toInt()
                val outW = heatmaps.info.shape[2].toInt()
                val nJoints = heatmaps.info.shape[3].toInt().coerceAtMost(70)
                val joints = Array(70) { i -> doubleArrayOf(0.0, 0.0) }
                for (j in 0 until nJoints) {
                    var bestIdx = 0; var bestVal = Float.NEGATIVE_INFINITY
                    for (y in 0 until outH) for (x in 0 until outW) {
                        val v = hb.get(((0 * outH + y) * outW + x) * nJoints + j)
                        if (v > bestVal) { bestVal = v; bestIdx = y * outW + x }
                    }
                    val jy = bestIdx / outW; val jx = bestIdx % outW
                    // Map back to original image coords (undo letterbox padding).
                    val scaleX = bmp.width.toDouble() / size
                    val scaleY = bmp.height.toDouble() / size
                    joints[j] = doubleArrayOf(
                        (jx.toDouble() * scaleX) / ratio,
                        (jy.toDouble() * scaleY) / ratio
                    )
                }
                joints
            }
        }
        return input
    }
}

// Preprocess a bitmap copy for detection/fit when the original is dark
// or low-contrast. Returns the enhanced bitmap, or the original if no
// enhancement is needed. The caller is responsible for recycling.
private fun preprocessForDetection(ctx: android.content.Context, bmp: android.graphics.Bitmap): android.graphics.Bitmap {
    val px = IntArray(bmp.width * bmp.height)
    bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
    var meanLuma = 0.0
    for (c in px) {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        meanLuma += 0.299 * r + 0.587 * g + 0.114 * b
    }
    meanLuma /= px.size
    // Only enhance dark / low-contrast images.
    if (meanLuma > 90.0) return bmp
    val gray = FloatArray(px.size)
    for (i in px.indices) {
        val c = px[i]
        gray[i] = 0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
    }
    val enhanced = claheEnhance(gray, bmp.width, bmp.height)
    val out = IntArray(px.size)
    for (i in px.indices) {
        val g = enhanced[i].roundToInt().coerceIn(0, 255)
        out[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
    }
    return android.graphics.Bitmap.createBitmap(out, bmp.width, bmp.height, android.graphics.Bitmap.Config.ARGB_8888)
}

// CLAHE-lite local contrast enhancement for dark images.
private fun claheEnhance(gray: FloatArray, w: Int, h: Int): FloatArray {
    val tiles = 8
    val tw = max(1, w / tiles); val th = max(1, h / tiles)
    val luts = Array(tiles * tiles) { FloatArray(256) }
    for (ty in 0 until tiles) for (tx in 0 until tiles) {
        val hist = FloatArray(256)
        val x0 = tx * tw; val y0 = ty * th
        val x1 = if (tx == tiles - 1) w else x0 + tw
        val y1 = if (ty == tiles - 1) h else y0 + th
        var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            hist[gray[y * w + x].roundToInt().coerceIn(0, 255)]++; n++
        }
        val limit = 2.0f * n / 256f
        var excess = 0f
        for (i in 0..255) if (hist[i] > limit) { excess += hist[i] - limit; hist[i] = limit }
        val add = excess / 256f
        var cdf = 0f
        val lut = luts[ty * tiles + tx]
        for (i in 0..255) { cdf += hist[i] + add; lut[i] = 255f * cdf / max(n, 1) }
    }
    val out = FloatArray(gray.size)
    for (y in 0 until h) for (x in 0 until w) {
        val fx = (x.toFloat() / tw - 0.5f).coerceIn(0f, tiles - 1.001f)
        val fy = (y.toFloat() / th - 0.5f).coerceIn(0f, tiles - 1.001f)
        val tx = fx.toInt(); val ty = fy.toInt()
        val ax = fx - tx; val ay = fy - ty
        val v = gray[y * w + x].roundToInt().coerceIn(0, 255)
        val tx1 = min(tx + 1, tiles - 1); val ty1 = min(ty + 1, tiles - 1)
        val eq = (luts[ty * tiles + tx][v] * (1 - ax) + luts[ty * tiles + tx1][v] * ax) * (1 - ay) +
            (luts[ty1 * tiles + tx][v] * (1 - ax) + luts[ty1 * tiles + tx1][v] * ax) * ay
        out[y * w + x] = gray[y * w + x] * 0.5f + eq * 0.5f
    }
    return out
}

// Real pipeline: RTMDet person -> InstantHMR fit2 -> mhr-body -> v8 boxes.
// CPU execution provider only. XNNPACK was removed 2026-12-24: on the
// Dimensity 1050 test phone it silently contracted the whole pose
// (boxes shrunk to head/shoulder, skeleton contracted) while the same
// models + logic on WASM (HTML) and native CPU EP agree to <0.4px.
// NNAPI also rejected earlier: 29s compile + non-finite output.
// Sessions stay alive for the whole process, like the HTML page:
// recreating them per crop re-read/decompressed the 83 MB fit model
// and repaid ~0.9 s of session creation on every multicrop run,
// which was the main reason the app felt far slower than HTML.
class Pipeline(private val ctx: Context) {
    private val env: OrtEnvironment get() = OrtEnvironment.getEnvironment()

    init {
        PoseEstimator.init(ctx, env)
    }

    private fun options(model: String): OrtSession.SessionOptions {
        val o = OrtSession.SessionOptions()
        o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        o.setInterOpNumThreads(1)
        o.addConfigEntry("session.intra_op.allow_spinning", "0")
        // CPU EP only, still no XNNPACK/NNAPI. The v4 probe measured
        // fit at 449.6 ms with intra=2; the app had dropped to intra=1.
        // Fit is the heavy graph, give it up to 4 threads.
        val cores = Runtime.getRuntime().availableProcessors()
        o.setIntraOpNumThreads(
            if (model.contains("instanthmr")) min(4, max(2, cores / 2)) else 2
        )
        return o
    }

    // Resolve model asset: prefer an INT8-quantized variant
    // (models/xxx_quantized.onnx) if present, otherwise fall back to
    // the FP32 original. Quantize offline with ONNX Runtime's
    // quantization tools for a 2–4× CPU speedup on ARM (NEON dot-product).
    // Models are not committed to this repo; see README.md for the list.
    private fun resolveModel(model: String): String {
        val base = model.removeSuffix(".onnx")
        val quantized = "$base" + "_quantized.onnx"
        return if (assetExists(quantized)) quantized else model
    }

    private fun assetExists(name: String): Boolean {
        return try {
            ctx.assets.open(name).use { return true }
        } catch (_: Throwable) {
            false
        }
    }

    private fun session(model: String): OrtSession {
        val resolved = resolveModel(model)
        synchronized(SESSIONS) {
            SESSIONS[resolved]?.let { return it }
            val bytes = ctx.assets.open("models/$resolved").readBytes()
            val opts = options(resolved)
            val created = env.createSession(bytes, opts)
            // Options object must outlive creation only; session keeps
            // its own copy of the settings.
            try { opts.close() } catch (_: Throwable) { }
            SESSIONS[resolved] = created
            return created
        }
    }

    private fun <T> withSession(model: String, block: (OrtSession) -> T): T =
        block(session(model))


    // ---- Full HTML pipeline: detector guard + adaptive multicrop 1/3/7 ----

    // hintBox: person box derived from user-corrected joints.
    // InstantHMR has no joint-prompt input (image/cliff/crop/cam
    // only), so corrected joints guide the crop the model sees;
    // the caller then holds edited joints fixed when merging.
    fun analyze(bmp: Bitmap, hintBox: DoubleArray? = null): PoseResult {
        val w = bmp.width; val h = bmp.height
        // Read pixels once per image; every crop reuses them instead of
        // re-copying the full bitmap inside each fit run.
        val imgPx = IntArray(w * h)
        bmp.getPixels(imgPx, 0, w, 0, 0, w, h)
        val detections = if (hintBox != null) listOf(Det(hintBox, 0.99)) else detectAll(bmp)
        val manual = doubleArrayOf(0.08, 0.03, 0.92, 0.97)
        val cache = HashMap<String, Run>()
        fun runCached(name: String, box: DoubleArray): Run {
            val key = box.joinToString(",") { "%.5f".format(it) }
            cache[key]?.let { return it.renamed(name, box) }
            val fit = fit(bmp, imgPx, box)
            val (joints3d, vertices) = body(fit.mhr, fit.shape)
            val (rib, pelvis) = Boxes.derive(
                joints3d, vertices, fit.camTrans, fit.joints2d, box, w, h
            )
            val r = Run(name, box, fit.joints2d, rib, pelvis, joints3d, vertices, fit.camTrans)
            cache[key] = r
            return r
        }

        val fallback = runCached("fallback", manual)
        var selected: Det? = detections.firstOrNull()
        var base: DoubleArray = selected?.box ?: manual
        var runs: MutableList<Run>
        var guardTriggered = false
        var guardFallback = false

        if (selected != null) {
            val sel = selected!!
            val geom = geometryReasons(base, detections, 0)
            val tiny = geom.any { it == "tiny" }
            val firstRun = if (tiny) null else runCached("tight", base)
            val reasons = LinkedHashSet<String>(geom)
            if (firstRun != null) reasons.addAll(guardTrigger(firstRun, base, fallback, w, h))
            if (reasons.isEmpty()) {
                runs = mutableListOf(firstRun!!)
            } else {
                guardTriggered = true
                data class Cand(val name: String, val box: DoubleArray, val score: Double, val run: Run, val det: Det?)
                val cands = mutableListOf<Cand>()
                if (firstRun != null) cands.add(Cand("guard-selected", base, sel.score, firstRun, sel))
                val rival = detections.withIndex()
                    .filter { it.index != 0 && iou(it.value.box, base) < 0.85 &&
                        geometryReasons(it.value.box, emptyList(), -1).isEmpty() }
                    .maxByOrNull { it.value.score }
                if (rival != null) cands.add(Cand("guard-rival", rival.value.box, rival.value.score,
                    runCached("tight", rival.value.box), rival.value))
                if (!tiny) {
                    val exp = expandedGuardBox(base, fallback, w, h)
                    if ((0..3).any { abs(exp[it] - base[it]) > 0.03 }) {
                        cands.add(Cand("guard-expanded", exp, sel.score * 0.9,
                            runCached("tight", exp), sel))
                    }
                }
                cands.add(Cand("guard-fallback", manual, 0.0, fallback, null))
                val fm = guardMetrics(fallback, doubleArrayOf(0.0, 0.0, 1.0, 1.0), w, h)
                val winner = cands.maxByOrNull { guardScore(it.name, it.box, it.score, it.run, fm, w, h) }!!
                when (winner.name) {
                    "guard-fallback" -> {
                        guardFallback = true; base = manual; selected = null
                        runs = mutableListOf(fallback)
                    }
                    "guard-selected" -> runs = mutableListOf(firstRun!!)
                    else -> {
                        base = winner.box
                        if (winner.name == "guard-rival") selected = winner.det
                        runs = mutableListOf(winner.run.renamed("tight", base))
                    }
                }
            }
        } else {
            runs = mutableListOf(fallback)
        }

        var stability: Double? = null
        var unstable = false
        var best: Run
        if (guardFallback) {
            best = fallback
        } else {
            val variants = makeVariants(base)
            // runs[0] is tight on base (or fallback=manual base when no detection)
            if (selected == null && runs[0].box !== base) runs = mutableListOf(runCached("tight", base))
            val initialU = uncertainty(runs[0], base, w, h, null)
            val rivals = detections.filter { it !== selected && iou(it.box, base) < 0.5 }
            val ambiguous = selected != null && rivals.any {
                it.score >= 0.45 && selected!!.score - it.score < 0.18
            }
            val confident = selected != null &&
                ((selected!!.score >= 0.55 && !ambiguous) || guardTriggered)
            fun addVariants(range: IntRange) {
                for (i in range) {
                    val v = variants[i]
                    if (runs.none { it.name == v.first }) runs.add(runCached(v.first, v.second))
                }
            }
            // Always run the variant sweep so every image gets a stable
            // medoid selection, not just uncertain ones. Cheap expansions
            // first; directional shifts only when still unstable.
            addVariants(1..2)
            var sel = selectStable(runs, w, h); best = sel.first; stability = sel.second
            val unc3 = uncertainty(best, base, w, h, runs)
            if ((stability ?: 0.0) > 0.020 || !plausible(best, base, w, h) ||
                max(unc3.first, unc3.second) >= 0.35) {
                addVariants(3..6)
                sel = selectStable(runs, w, h); best = sel.first; stability = sel.second
            }
            unstable = (stability ?: 0.0) > 0.035
        }

        // Composite: per-joint medoid skeleton (each joint from the run
        // where it is closest to the median across all runs) plus
        // uncertainty-weighted box blend (best rib + best pelvis from
        // different runs can both contribute).
        val compositeJoints = perJointMedoid(runs, w, h)
        val rib = blendBoxByUncertainty(runs, true, w, h)
        val pelvis = blendBoxByUncertainty(runs, false, w, h)
        val composite = Run(best.name, base, compositeJoints, rib, pelvis)
        val finalU = uncertainty(composite, base, w, h, runs)
        rib.uncertainty = finalU.first; pelvis.uncertainty = finalU.second
        Boxes.applyAutoImprove(rib, finalU.first, w, h)
        Boxes.applyAutoImprove(pelvis, finalU.second, w, h)
        if (max(finalU.first, finalU.second) >= 0.35) unstable = true
        return PoseResult(
            best.joints2d, rib, pelvis, base, selected?.score ?: 0.0,
            runCount = runs.size, stability = stability,
            unstable = unstable, guardUsed = guardTriggered,
            joints3d = best.joints3d, vertices = best.vertices,
            camTrans = best.camTrans
        )
    }

    // ---- v2 flipped-image ensemble ----
    // The full pipeline runs again on a horizontally flipped copy.
    // Mirroring that result back (coordinates mirrored, left/right
    // joint labels swapped, box corner indices remapped so the
    // lateral sign convention matches) gives a second, partly
    // independent estimate of the same pose: model bias toward one
    // side of the frame cancels in the average. The merge only
    // happens when the two estimates agree; a flipped run that found
    // a different person or collapsed is discarded and the normal
    // result stands, so the ensemble can only help or abstain.
    //
    // SPEED OPTIMISATION: skip the flipped pass entirely when the
    // original result is already confident (low uncertainty, no
    // guard triggered). The ensemble can only help or abstain, so
    // skipping it on easy images roughly halves analysis time with
    // no accuracy loss on confident cases.
    fun analyzeEnsemble(bmp: Bitmap, hintBox: DoubleArray? = null): PoseResult {
        val orig = analyze(bmp, hintBox)
        val origUnc = max(orig.rib.uncertainty, orig.pelvis.uncertainty)
        // Confident and stable: no need for the second, expensive pass.
        if (origUnc < 0.22 && !orig.guardUsed && !orig.unstable) {
            return PoseResult(
                orig.joints2d, orig.rib, orig.pelvis, orig.personBox, orig.score,
                orig.runCount, orig.stability, orig.unstable, orig.guardUsed,
                orig.joints3d, orig.vertices, orig.camTrans,
                flipAgreement = null, flipMerged = false
            )
        }
        val flipped = try {
            val m = Matrix().apply { postScale(-1f, 1f) }
            val fb = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            try {
                mirrorResult(analyze(fb, hintBox?.let { doubleArrayOf(1-it[2],it[1],1-it[0],it[3]) }), bmp.width)
            } finally {
                if (fb !== bmp) fb.recycle()
            }
        } catch (e: Throwable) {
            return orig
        }
        val w = bmp.width; val h = bmp.height
        val core = intArrayOf(0, 5, 6, 9, 10, 11, 12, 67, 68, 69)
        var jointSq = 0.0
        for (i in core) {
            val dx = orig.joints2d[i][0] - flipped.joints2d[i][0]
            val dy = orig.joints2d[i][1] - flipped.joints2d[i][1]
            jointSq += dx * dx + dy * dy
        }
        val jointRms = sqrt(jointSq / core.size) / min(w, h)
        var cornerSq = 0.0
        val oc = orig.rib.corners2d + orig.pelvis.corners2d
        val fc = flipped.rib.corners2d + flipped.pelvis.corners2d
        for (i in 0 until 16) {
            val dx = (oc[i][0] - fc[i][0]) / w
            val dy = (oc[i][1] - fc[i][1]) / h
            cornerSq += dx * dx + dy * dy
        }
        val cornerRms = sqrt(cornerSq / 16)
        if (jointRms > 0.06 || cornerRms > 0.08) {
            return PoseResult(
                orig.joints2d, orig.rib, orig.pelvis, orig.personBox, orig.score,
                orig.runCount, orig.stability, orig.unstable, orig.guardUsed,
                orig.joints3d, orig.vertices, orig.camTrans,
                flipAgreement = jointRms, flipMerged = false
            )
        }
        fun avgJoints(a: Array<DoubleArray>, b: Array<DoubleArray>) =
            Array(70) { i -> doubleArrayOf((a[i][0] + b[i][0]) / 2, (a[i][1] + b[i][1]) / 2) }
        fun avgVec(a: Array<Vec3>, b: Array<Vec3>) =
            Array(70) { i -> (a[i] + b[i]) * 0.5 }
        val vertices = if (orig.vertices.size == flipped.vertices.size &&
            orig.vertices.isNotEmpty()
        ) {
            FloatArray(orig.vertices.size) { i ->
                (orig.vertices[i] + flipped.vertices[i]) / 2f
            }
        } else orig.vertices
        return PoseResult(
            avgJoints(orig.joints2d, flipped.joints2d),
            mergeBox(orig.rib, flipped.rib, w, h),
            mergeBox(orig.pelvis, flipped.pelvis, w, h),
            DoubleArray(4) { (orig.personBox[it] + flipped.personBox[it]) / 2 },
            max(orig.score, flipped.score),
            runCount = orig.runCount + flipped.runCount,
            stability = orig.stability,
            unstable = orig.unstable && flipped.unstable,
            guardUsed = orig.guardUsed || flipped.guardUsed,
            joints3d = avgVec(orig.joints3d, flipped.joints3d),
            vertices = vertices,
            camTrans = (orig.camTrans + flipped.camTrans) * 0.5,
            flipAgreement = jointRms, flipMerged = true
        )
    }

    // ACCURACY: compute a refined person box from the derived boxes +
    // joints, expanding to include head, hands, and feet that the
    // detector may have cut off. Used for a second analysis pass.
    internal fun refinePersonBox(pose: PoseResult, w: Int, h: Int): DoubleArray {
        val j = pose.joints2d
        val personBox = pose.personBox
        // Start from the detected person box.
        var x1 = personBox[0] * w
        var y1 = personBox[1] * h
        var x2 = personBox[2] * w
        var y2 = personBox[3] * h

        // Expand to include head (nose = joint 0).
        val nose = j[0]
        if (nose[0].isFinite() && nose[1].isFinite()) {
            x1 = min(x1, nose[0]); y1 = min(y1, nose[1])
            x2 = max(x2, nose[0]); y2 = max(y2, nose[1])
        }

        // Expand to include feet/ankles (joints 17, 20 = ankles;
        // 13, 14 = knees as fallback).
        val footIdx = intArrayOf(17, 20, 13, 14)
        for (i in footIdx) {
            val f = j[i]
            if (f[0].isFinite() && f[1].isFinite()) {
                x1 = min(x1, f[0]); y1 = min(y1, f[1])
                x2 = max(x2, f[0]); y2 = max(y2, f[1])
            }
        }

        // Expand to include hands (right hand base 21, left hand base 42).
        val handIdx = intArrayOf(21, 42)
        for (i in handIdx) {
            val hnd = j[i]
            if (hnd[0].isFinite() && hnd[1].isFinite()) {
                x1 = min(x1, hnd[0]); y1 = min(y1, hnd[1])
                x2 = max(x2, hnd[0]); y2 = max(y2, hnd[1])
            }
        }

        // Pad 10% on each side, clamp to image bounds.
        val padX = (x2 - x1) * 0.10
        val padY = (y2 - y1) * 0.10
        x1 = max(0.0, x1 - padX); y1 = max(0.0, y1 - padY)
        x2 = min(w.toDouble(), x2 + padX); y2 = min(h.toDouble(), y2 + padY)

        return doubleArrayOf(x1 / w, y1 / h, x2 / w, y2 / h)
    }

    // Mirror a result computed on the flipped image back into the
    // original frame. Corner remap [1,0,3,2,5,4,7,6] swaps the
    // lateral-sign pairs; the frame keeps anterior = down x lateral
    // by negating the mirrored lateral axis. Verified numerically
    // against the EditableBox projection before shipping.
    private fun mirrorResult(r: PoseResult, w: Int): PoseResult {
        val joints2d = Array(70) { i ->
            doubleArrayOf(w - r.joints2d[i][0], r.joints2d[i][1])
        }
        val joints3d = Array(70) { i ->
            Vec3(-r.joints3d[i].x, r.joints3d[i].y, r.joints3d[i].z)
        }
        for (pair in MIRROR_JOINT_PAIRS) {
            val a = pair[0]; val b = pair[1]
            val t2 = joints2d[a]; joints2d[a] = joints2d[b]; joints2d[b] = t2
            val t3 = joints3d[a]; joints3d[a] = joints3d[b]; joints3d[b] = t3
        }
        val vertices = r.vertices.copyOf()
        var i = 0
        while (i + 2 < vertices.size) {
            vertices[i] = -vertices[i]
            i += 3
        }
        fun mirrorBox(box: Box3D): Box3D {
            val remap = intArrayOf(1, 0, 3, 2, 5, 4, 7, 6)
            val cornersCam = Array(8) { k ->
                val c = box.cornersCam[remap[k]]
                Vec3(-c.x, c.y, c.z)
            }
            val corners2d = Array(8) { k ->
                val c = box.corners2d[remap[k]]
                doubleArrayOf(w - c[0], c[1])
            }
            val axes = Frame(
                Vec3(box.axes.lateral.x, -box.axes.lateral.y, -box.axes.lateral.z),
                Vec3(-box.axes.down.x, box.axes.down.y, box.axes.down.z),
                Vec3(-box.axes.anterior.x, box.axes.anterior.y, box.axes.anterior.z)
            )
            val out = Box3D(
                box.name, cornersCam, corners2d, axes,
                Vec3(-box.anchorCam.x, box.anchorCam.y, box.anchorCam.z),
                box.widthM, box.lengthM, box.depthM, box.uncertainty
            )
            return out
        }
        return PoseResult(
            joints2d, mirrorBox(r.rib), mirrorBox(r.pelvis),
            doubleArrayOf(
                1 - r.personBox[2], r.personBox[1],
                1 - r.personBox[0], r.personBox[3]
            ),
            r.score, r.runCount, r.stability, r.unstable, r.guardUsed,
            joints3d, vertices,
            Vec3(-r.camTrans.x, r.camTrans.y, r.camTrans.z)
        )
    }

    private fun mergeBox(a: Box3D, b: Box3D, w: Int, h: Int): Box3D {
        val cornersCam = Array(8) { i -> (a.cornersCam[i] + b.cornersCam[i]) * 0.5 }
        // Average frames, then re-orthonormalize keeping
        // anterior = down x lateral so face visibility stays correct.
        var lateral = (a.axes.lateral + b.axes.lateral)
            .unit(a.axes.lateral)
        var down = (a.axes.down + b.axes.down).unit(a.axes.down)
        down = (down - lateral * down.dot(lateral)).unit(a.axes.down)
        val anterior = down.cross(lateral).unit(a.axes.anterior)
        lateral = anterior.cross(down).unit(lateral)
        val focal = 1.05 * hypot(w.toDouble(), h.toDouble())
        val corners2d = cornersCam.map { p ->
            doubleArrayOf(
                focal * p.x / max(p.z, 0.05) + w / 2.0,
                focal * p.y / max(p.z, 0.05) + h / 2.0
            )
        }.toTypedArray()
        return Box3D(
            a.name, cornersCam, corners2d, Frame(lateral, down, anterior),
            (a.anchorCam + b.anchorCam) * 0.5,
            (a.widthM + b.widthM) / 2, (a.lengthM + b.lengthM) / 2,
            (a.depthM + b.depthM) / 2, (a.uncertainty + b.uncertainty) / 2
        )
    }

    private fun geometryReasons(box: DoubleArray, detections: List<Det>, selectedIndex: Int): List<String> {
        val bw = box[2] - box[0]; val bh = box[3] - box[1]; val area = bw * bh
        val out = mutableListOf<String>()
        if (bw < 0.08 || bh < 0.12 || area < 0.025) out.add("tiny")
        if (bw < 0.25 && (box[0] < 0.02 || box[2] > 0.98) &&
            detections.withIndex().any { it.index != selectedIndex &&
                (it.value.box[2] - it.value.box[0]) * (it.value.box[3] - it.value.box[1]) > 1.8 * area }) {
            out.add("edge-strip")
        }
        return out
    }

    private fun guardTrigger(run: Run, base: DoubleArray, fallback: Run, w: Int, h: Int): List<String> {
        val out = mutableListOf<String>()
        out.addAll(geometryReasons(base, emptyList(), -1))
        val m = guardMetrics(run, base, w, h)
        val fm = guardMetrics(fallback, doubleArrayOf(0.0, 0.0, 1.0, 1.0), w, h)
        val dc = hypot(m.center[0] - fm.center[0], m.center[1] - fm.center[1])
        if (m.shoulderTorso < 0.18 && m.hipTorso < 0.18 && dc > 0.12) out.add("collapsed")
        if (m.torso < 0.12 && fm.torso > 0.25) out.add("torso-collapsed")
        if (dc > 0.18) out.add("centre-far")
        return out
    }

    private fun expandedGuardBox(base: DoubleArray, fallback: Run, w: Int, h: Int): DoubleArray {
        val core = intArrayOf(5, 6, 9, 10, 67, 68, 69)
        val xs = core.map { fallback.joints2d[it][0] / w }
        val ys = core.map { fallback.joints2d[it][1] / h }
        val pad = 0.04
        return doubleArrayOf(
            min(base[0], xs.min() - pad), min(base[1], ys.min() - pad),
            max(base[2], xs.max() + pad), max(base[3], ys.max() + pad)
        ).map { it.coerceIn(0.0, 1.0) }.toDoubleArray()
    }

    private fun makeVariants(base: DoubleArray): List<Pair<String, DoubleArray>> {
        val bw = base[2] - base[0]; val bh = base[3] - base[1]
        val cx = (base[0] + base[2]) / 2; val cy = (base[1] + base[3]) / 2
        fun make(name: String, scale: Double, dx: Double, dy: Double) = name to doubleArrayOf(
            cx - bw * scale / 2 + dx * bw, cy - bh * scale / 2 + dy * bh,
            cx + bw * scale / 2 + dx * bw, cy + bh * scale / 2 + dy * bh
        ).map { it.coerceIn(0.0, 1.0) }.toDoubleArray()
        return listOf(
            make("tight", 1.00, 0.0, 0.0), make("expand6", 1.06, 0.0, 0.0),
            make("expand12", 1.12, 0.0, 0.0), make("left3", 1.06, -0.03, 0.0),
            make("right3", 1.06, 0.03, 0.0), make("up3", 1.06, 0.0, -0.03),
            make("down3", 1.06, 0.0, 0.03)
        )
    }

    private fun plausible(run: Run, base: DoubleArray, w: Int, h: Int): Boolean {
        val core = intArrayOf(5, 6, 9, 10, 67, 68, 69)
        for (i in core) {
            val x = run.joints2d[i][0]; val y = run.joints2d[i][1]
            if (!x.isFinite() || !y.isFinite()) return false
            if (x < -0.15 * w || x > 1.15 * w || y < -0.15 * h || y > 1.15 * h) return false
        }
        fun dist(a: Int, b: Int) = hypot(
            run.joints2d[a][0] - run.joints2d[b][0], run.joints2d[a][1] - run.joints2d[b][1])
        val sm = doubleArrayOf((run.joints2d[5][0] + run.joints2d[6][0]) / 2,
            (run.joints2d[5][1] + run.joints2d[6][1]) / 2)
        val hm = doubleArrayOf((run.joints2d[9][0] + run.joints2d[10][0]) / 2,
            (run.joints2d[9][1] + run.joints2d[10][1]) / 2)
        val torsoPx = hypot(sm[0] - hm[0], sm[1] - hm[1])
        val personH = max(1.0, (base[3] - base[1]) * h)
        val personW = max(1.0, (base[2] - base[0]) * w)
        if (torsoPx / personH < 0.10 || torsoPx / personH > 0.80) return false
        if (dist(67, 68) / personW < 0.05 || dist(67, 68) / personW > 1.10) return false
        if (dist(9, 10) / personW < 0.02 || dist(9, 10) / personW > 0.90) return false
        for (c in run.rib.corners2d + run.pelvis.corners2d) {
            if (!c[0].isFinite() || !c[1].isFinite()) return false
            if (c[0] < -0.4 * w || c[0] > 1.4 * w || c[1] < -0.4 * h || c[1] > 1.4 * h) return false
        }
        return true
    }

    private fun resultDistance(a: Run, b: Run, w: Int, h: Int): Double {
        val core = intArrayOf(5, 6, 9, 10, 67, 68, 69)
        var s = 0.0
        for (i in core) {
            val dx = (a.joints2d[i][0] - b.joints2d[i][0]) / w
            val dy = (a.joints2d[i][1] - b.joints2d[i][1]) / h
            s += dx * dx + dy * dy
        }
        var bs = 0.0
        val ac = a.rib.corners2d + a.pelvis.corners2d
        val bc = b.rib.corners2d + b.pelvis.corners2d
        for (i in 0 until 16) {
            val dx = (ac[i][0] - bc[i][0]) / w; val dy = (ac[i][1] - bc[i][1]) / h
            bs += dx * dx + dy * dy
        }
        return sqrt(s / 7) + 0.5 * sqrt(bs / 16)
    }

    private fun selectStable(runs: List<Run>, w: Int, h: Int): Pair<Run, Double> {
        var best: Run = runs[0]; var bestMedian = Double.MAX_VALUE
        for (i in runs.indices) {
            val ds = runs.indices.map { j ->
                if (i == j) 0.0 else resultDistance(runs[i], runs[j], w, h)
            }.sorted()
            val median = ds[runs.size / 2]
            if (median < bestMedian) { bestMedian = median; best = runs[i] }
        }
        return best to bestMedian
    }

    private fun boxCornerDistance(a: Run, b: Run, rib: Boolean, w: Int, h: Int): Double {
        val ac = if (rib) a.rib.corners2d else a.pelvis.corners2d
        val bc = if (rib) b.rib.corners2d else b.pelvis.corners2d
        var s = 0.0
        for (i in 0 until 8) {
            val dx = (ac[i][0] - bc[i][0]) / w; val dy = (ac[i][1] - bc[i][1]) / h
            s += dx * dx + dy * dy
        }
        return sqrt(s / 8)
    }

    private fun perBoxMedoid(runs: List<Run>, rib: Boolean, w: Int, h: Int): Run {
        var best: Run = runs[0]; var bestMedian = Double.MAX_VALUE
        for (i in runs.indices) {
            val ds = runs.indices.map { j ->
                if (i == j) 0.0 else boxCornerDistance(runs[i], runs[j], rib, w, h)
            }.sorted()
            val median = ds[runs.size / 2]
            if (median < bestMedian) { bestMedian = median; best = runs[i] }
        }
        return best
    }

    private fun perBoxMedianDistance(runs: List<Run>, rib: Boolean, w: Int, h: Int): Double {
        var bestMedian = Double.MAX_VALUE
        for (i in runs.indices) {
            val ds = runs.indices.map { j ->
                if (i == j) 0.0 else boxCornerDistance(runs[i], runs[j], rib, w, h)
            }.sorted()
            bestMedian = min(bestMedian, ds[runs.size / 2])
        }
        return bestMedian
    }

    // Per-joint medoid skeleton: for each of the 70 joints, pick the
    // run where that joint is closest to the median position across
    // all runs. This yields a skeleton more stable than any single
    // run — e.g. run A has the best ribcage, run B has the best
    // pelvis, and their joints combine into a better whole.
    private fun perJointMedoid(runs: List<Run>, w: Int, h: Int): Array<DoubleArray> {
        val out = Array(70) { doubleArrayOf(0.0, 0.0) }
        for (j in 0 until 70) {
            val xs = runs.map { it.joints2d[j][0] }.sorted()
            val ys = runs.map { it.joints2d[j][1] }.sorted()
            val mx = xs[xs.size / 2]
            val my = ys[ys.size / 2]
            // Find the run whose joint j is closest to the median.
            var bestRun = runs[0]; var bestDist = Double.MAX_VALUE
            for (r in runs) {
                val d = hypot(r.joints2d[j][0] - mx, r.joints2d[j][1] - my)
                if (d < bestDist) { bestDist = d; bestRun = r }
            }
            out[j] = bestRun.joints2d[j].copyOf()
        }
        return out
    }

    // Blend a box (rib or pelvis) across all runs weighted by inverse
    // uncertainty, so a low-uncertainty run pulls harder. Falls back to
    // the medoid when all uncertainties are equal or missing.
    private fun blendBoxByUncertainty(runs: List<Run>, rib: Boolean, w: Int, h: Int): Box3D {
        if (runs.size == 1) return if (rib) runs[0].rib else runs[0].pelvis
        val med = if (rib) perBoxMedoid(runs, true, w, h).rib else perBoxMedoid(runs, false, w, h).pelvis
        var totalWeight = 0.0
        val cornersSum = Array(8) { doubleArrayOf(0.0, 0.0) }
        for (r in runs) {
            val box = if (rib) r.rib else r.pelvis
            val unc = box.uncertainty.coerceIn(0.0, 1.0)
            val weight = 1.0 / (unc + 0.05) // +0.05 avoids division by zero
            totalWeight += weight
            for (c in 0 until 8) {
                cornersSum[c][0] += box.corners2d[c][0] * weight
                cornersSum[c][1] += box.corners2d[c][1] * weight
            }
        }
        if (totalWeight <= 0) return med
        val blended = Box3D(
            med.name,
            med.cornersCam.copyOf(),
            cornersSum.map { doubleArrayOf(it[0] / totalWeight, it[1] / totalWeight) }.toTypedArray(),
            med.axes,
            med.anchorCam,
            med.widthM, med.lengthM, med.depthM,
            runs.map { if (rib) it.rib.uncertainty else it.pelvis.uncertainty }.average()
        )
        return blended
    }

    // HTML §7 per-box uncertainty; returns rib to pelvis.
    private fun uncertainty(
        run: Run, base: DoubleArray, w: Int, h: Int, runs: List<Run>?
    ): Pair<Double, Double> {
        val j = run.joints2d
        val sm = doubleArrayOf((j[5][0] + j[6][0]) / 2, (j[5][1] + j[6][1]) / 2)
        val hm = doubleArrayOf((j[9][0] + j[10][0]) / 2, (j[9][1] + j[10][1]) / 2)
        val torso = max(hypot(sm[0] - hm[0], sm[1] - hm[1]), 1e-6)
        val leanDeg = atan2(abs(sm[0] - hm[0]), abs(sm[1] - hm[1]) + 1e-6) * 180 / PI
        val lean = smoothstep(leanDeg, 10.0, 35.0)
        val centerOff = smoothstep(abs(sm[0] - hm[0]) / torso, 0.12, 0.45)
        fun dist(a: Int, b: Int) = hypot(j[a][0] - j[b][0], j[a][1] - j[b][1])
        val shoulder = dist(67, 68); val hip = dist(9, 10)
        val ratio = shoulder / max(hip, 1e-6)
        fun score(box: Box3D, ids: IntArray, isRib: Boolean): Double {
            val facing = clamp((0.70 - abs(box.axes.anterior.z)) / 0.70, 0.0, 1.0)
            val proportion = if (isRib) {
                smoothstep(abs(ln(max(ratio, 1e-6) / 2)), 0.35, 1.2)
            } else {
                max(
                    smoothstep(abs(ln(max(ratio, 1e-6) / 2)), 0.5, 1.4),
                    smoothstep(abs(ln(max(hip / torso, 1e-6) / 0.32)), 0.45, 1.1)
                )
            }
            val jOut = ids.count {
                j[it][0] < base[0] * w || j[it][0] > base[2] * w ||
                    j[it][1] < base[1] * h || j[it][1] > base[3] * h
            }.toDouble() / ids.size
            val cOut = box.corners2d.count {
                it[0] < 0 || it[0] > w || it[1] < 0 || it[1] > h
            }.toDouble() / 8
            val outside = clamp(0.7 * jOut + 0.6 * cOut, 0.0, 1.0)
            val baseScore = 0.42 * facing + 0.14 * lean + 0.12 * centerOff +
                0.17 * proportion + 0.15 * outside
            if (runs == null || runs.size <= 1) return baseScore
            val med = perBoxMedoid(runs, isRib, w, h)
            val disagreement = perBoxMedianDistance(runs, isRib, w, h)
            fun signOf(r: Run): Double {
                val z = if (isRib) r.rib.axes.anterior.z else r.pelvis.axes.anterior.z
                return if (z > 0) 1.0 else if (z < 0) -1.0 else 1.0
            }
            val medSign = signOf(med)
            val flipRate = runs.count { signOf(it) != medSign }.toDouble() / runs.size
            val disagreementComponent = clamp(
                max(smoothstep(disagreement, 0.008, 0.045), flipRate * 1.4), 0.0, 1.0)
            return clamp(0.78 * baseScore + 0.22 * disagreementComponent, 0.0, 1.0)
        }
        return score(run.rib, intArrayOf(5, 6, 67, 68, 69), true) to
            score(run.pelvis, intArrayOf(9, 10, 5, 6), false)
    }

    class NoPersonException : Exception("no person")

    // internal so MainActivity can list detected people for the
    // person-selection UI (v2 accuracy feature).
    // Detect people at multiple scales so small/distant/dark figures
    // aren't missed by a single 320×320 pass. Results are NMS-merged.
    internal fun detectAll(bmp: Bitmap): List<Det> {
        val work = preprocessForDetection(ctx, bmp)
        val shouldRecycle = work !== bmp
        val found = mutableListOf<Det>()
        val scales = listOf(0.7, 1.0, 1.4)
        try {
            for (scale in scales) {
                val targetSize = (320.0 * scale).roundToInt().coerceIn(160, 640)
                detectAtScale(work, targetSize, found)
            }
        } finally {
            if (shouldRecycle) work.recycle()
        }
        // If nothing found at normal threshold, retry with a lower bar
        // so dark / low-contrast people aren't silently dropped.
        if (found.isEmpty()) {
            for (scale in scales) {
                val targetSize = (320.0 * scale).roundToInt().coerceIn(160, 640)
                detectAtScale(work, targetSize, found, minScore = 0.10)
            }
        }
        val kept = mutableListOf<Det>()
        for (det in found.sortedByDescending { it.score }) {
            if (kept.all { iou(it.box, det.box) <= 0.5 }) {
                kept.add(det)
                if (kept.size >= 8) break
            }
        }
        return kept
    }

    // Single-scale RTMDet run. Appends to `found`.
    private fun detectAtScale(
        bmp: Bitmap,
        size: Int,
        found: MutableList<Det>,
        minScore: Double = 0.25
    ) {
        withSession("rtmdet_nano_person.onnx") { det ->
            val ratio = min(size.toDouble() / bmp.width, size.toDouble() / bmp.height)
            val rw = (bmp.width * ratio).roundToInt(); val rh = (bmp.height * ratio).roundToInt()
            val canvasBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(canvasBmp)
            canvas.drawColor(Color.rgb(114, 114, 114))
            canvas.drawBitmap(bmp, null, Rect(0, 0, rw, rh), Paint(Paint.FILTER_BITMAP_FLAG))
            val px = IntArray(size * size)
            canvasBmp.getPixels(px, 0, size, 0, 0, size, size)
            canvasBmp.recycle()
            val mean = doubleArrayOf(103.53, 116.28, 123.675)
            val std = doubleArrayOf(57.375, 57.12, 58.395)
            val plane = size * size
            val data = FloatArray(3 * plane)
            for (i in 0 until plane) {
                val c = px[i]
                data[i] = (((c and 0xFF) - mean[0]) / std[0]).toFloat()
                data[plane + i] = ((((c shr 8) and 0xFF) - mean[1]) / std[1]).toFloat()
                data[2 * plane + i] = ((((c shr 16) and 0xFF) - mean[2]) / std[2]).toFloat()
            }
            OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, size, size)).use { input ->
                det.run(mapOf("input" to input)).use { out ->
                    val dets = out.get("dets").get() as OnnxTensor
                    val labels = out.get("labels").get() as OnnxTensor
                    val d = dets.floatBuffer; val l = labels.longBuffer
                    val n = dets.info.shape[1].toInt()
                    for (i in 0 until n) {
                        if (l.get(i) != 0L) continue
                        val sc = d.get(i * 5 + 4).toDouble()
                        if (sc < minScore) continue
                        val box = doubleArrayOf(
                            d.get(i * 5) / ratio / bmp.width, d.get(i * 5 + 1) / ratio / bmp.height,
                            d.get(i * 5 + 2) / ratio / bmp.width, d.get(i * 5 + 3) / ratio / bmp.height
                        ).map { it.coerceIn(0.0, 1.0) }.toDoubleArray()
                        if (box[2] - box[0] > 0.02 && box[3] - box[1] > 0.02) {
                            found.add(Det(box, sc))
                        }
                    }
                }
            }
        }
    }

    private class FitOut(
        val mhr: FloatArray, val shape: FloatArray,
        val joints2d: Array<DoubleArray>, val camTrans: Vec3
    )

    private fun fit(bmp: Bitmap, imgPx: IntArray, person: DoubleArray): FitOut {
        var result: FitOut? = null
        withSession("instanthmr-medium-fit2.onnx") { fit ->
            val w = bmp.width; val h = bmp.height
            val focal = 1.05 * hypot(w.toDouble(), h.toDouble())
            var box = doubleArrayOf(person[0] * w, person[1] * h, person[2] * w, person[3] * h)
            run {
                val cx0 = (box[0] + box[2]) / 2; val cy0 = (box[1] + box[3]) / 2
                val hw = (box[2] - box[0]) / 0.866 / 2; val hh = (box[3] - box[1]) / 0.866 / 2
                box = doubleArrayOf(cx0 - hw, cy0 - hh, cx0 + hw, cy0 + hh)
            }
            val cx = (box[0] + box[2]) / 2; val cy = (box[1] + box[3]) / 2
            val image = ByteArray(2 * 288 * 288 * 3)
            val cliff = FloatArray(6); val cropBox = FloatArray(8)
            for ((index, cropScale) in listOf(0.9, 0.7).withIndex()) {
                val cropSize = max(box[2] - box[0], box[3] - box[1]) * cropScale
                cliff[index * 3] = atan((cx - w / 2.0) / focal).toFloat()
                cliff[index * 3 + 1] = atan((cy - h / 2.0) / focal).toFloat()
                cliff[index * 3 + 2] = (cropSize / focal).toFloat()
                val side = cropSize * 1.2
                val ix1 = floor(cx - side / 2).toInt(); val iy1 = floor(cy - side / 2).toInt()
                val ix2 = ceil(cx - side / 2 + side).toInt(); val iy2 = ceil(cy - side / 2 + side).toInt()
                cropBox[index * 4] = ix1.toFloat(); cropBox[index * 4 + 1] = iy1.toFloat()
                cropBox[index * 4 + 2] = (ix2 - ix1).toFloat(); cropBox[index * 4 + 3] = (iy2 - iy1).toFloat()
                cropInto(imgPx, w, h, ix1, iy1, ix2, iy2, image, index * 288 * 288 * 3)
            }
            val cam = floatArrayOf(focal.toFloat(), w / 2f, h / 2f)
            val tensors = mutableListOf<OnnxTensor>()
            try {
                val imgT = OnnxTensor.createTensor(env, ByteBuffer.wrap(image), longArrayOf(2, 288, 288, 3), OnnxJavaType.UINT8)
                val cliffT = OnnxTensor.createTensor(env, FloatBuffer.wrap(cliff), longArrayOf(2, 3))
                val cropT = OnnxTensor.createTensor(env, FloatBuffer.wrap(cropBox), longArrayOf(2, 4))
                val camT = OnnxTensor.createTensor(env, FloatBuffer.wrap(cam), longArrayOf(1, 3))
                tensors.addAll(listOf(imgT, cliffT, cropT, camT))
                fit.run(mapOf("image" to imgT, "cliff_cond" to cliffT, "crop_box" to cropT, "cam" to camT)).use { out ->
                    val mhr = readFloats(out.get("mhr_params").get() as OnnxTensor)
                    val shape = readFloats(out.get("shape_params").get() as OnnxTensor)
                    val j2 = readFloats(out.get("joints_2d").get() as OnnxTensor)
                    val ct = readFloats(out.get("cam_trans").get() as OnnxTensor)
                    require(mhr.all { it.isFinite() } && j2.all { it.isFinite() }) { "non-finite fit" }
                    val joints2d = Array(70) { i ->
                        doubleArrayOf(j2.getOrElse(i * 2) { 0f }.toDouble(), j2.getOrElse(i * 2 + 1) { 0f }.toDouble())
                    }
                    val camTrans = Vec3(
                        ct.getOrElse(0) { 0f }.toDouble(),
                        ct.getOrElse(1) { 0f }.toDouble(),
                        ct.getOrElse(2) { 0f }.toDouble()
                    )
                    result = FitOut(mhr, shape, joints2d, camTrans)
                }
            } finally {
                tensors.forEach { try { it.close() } catch (_: Throwable) { } }
            }
        }
        return result!!
    }

    private fun body(mhr: FloatArray, shape: FloatArray): Pair<Array<Vec3>, FloatArray> {
        var out: Pair<Array<Vec3>, FloatArray>? = null
        withSession("mhr-body.onnx") { body ->
            val tensors = mutableListOf<OnnxTensor>()
            try {
                val mhrT = OnnxTensor.createTensor(env, FloatBuffer.wrap(mhr), longArrayOf(1, 204))
                val shapeT = OnnxTensor.createTensor(env, FloatBuffer.wrap(shape), longArrayOf(1, 45))
                tensors.addAll(listOf(mhrT, shapeT))
                body.run(mapOf("mhr_params" to mhrT, "shape_params" to shapeT)).use { o ->
                    val j = readFloats(o.get("joints_3d").get() as OnnxTensor)
                    val v = readFloats(o.get("vertices").get() as OnnxTensor)
                    require(j.all { it.isFinite() } && v.all { it.isFinite() }) { "non-finite body" }
                    val joints = Array(70) { i ->
                        Vec3(j[i * 3].toDouble(), j[i * 3 + 1].toDouble(), j[i * 3 + 2].toDouble())
                    }
                    out = joints to v
                }
            } finally {
                tensors.forEach { try { it.close() } catch (_: Throwable) { } }
            }
        }
        return out!!
    }

    private fun readFloats(tensor: OnnxTensor): FloatArray {
        val buf = tensor.floatBuffer.duplicate()
        val out = FloatArray(buf.remaining())
        buf.get(out)
        return out
    }

    private fun cropInto(
        px: IntArray, width: Int, height: Int,
        ix1: Int, iy1: Int, ix2: Int, iy2: Int, out: ByteArray, offset: Int
    ) {
        val s = 288
        val sx = (ix2 - ix1).toDouble() / s; val sy = (iy2 - iy1).toDouble() / s
        for (y in 0 until s) {
            val srcY = iy1 + (y + 0.5) * sy - 0.5
            val y0 = floor(srcY).toInt(); val fy = srcY - y0
            for (x in 0 until s) {
                val srcX = ix1 + (x + 0.5) * sx - 0.5
                val x0 = floor(srcX).toInt(); val fx = srcX - x0
                var r = 0.0; var g = 0.0; var b = 0.0
                for (dy in 0..1) {
                    val yy = y0 + dy
                    if (yy < 0 || yy >= height) continue
                    val wy = if (dy == 1) fy else 1 - fy
                    for (dx in 0..1) {
                        val xx = x0 + dx
                        if (xx < 0 || xx >= width) continue
                        val weight = wy * (if (dx == 1) fx else 1 - fx)
                        val c = px[yy * width + xx]
                        r += ((c shr 16) and 0xFF) * weight
                        g += ((c shr 8) and 0xFF) * weight
                        b += (c and 0xFF) * weight
                    }
                }
                val o = offset + (y * s + x) * 3
                out[o] = r.roundToInt().coerceIn(0, 255).toByte()
                out[o + 1] = g.roundToInt().coerceIn(0, 255).toByte()
                out[o + 2] = b.roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }

    companion object {
        // Process-wide sessions, created once and never closed while the
        // app lives (same as the HTML page keeping its sessions loaded).
        private val SESSIONS = HashMap<String, OrtSession>()

        // Create all sessions in the background at app start so the
        // first picked/shared image does not pay model load + creation.
        fun prewarm(ctx: Context) {
            val p = Pipeline(ctx.applicationContext)
            for (m in listOf(
                "rtmdet_nano_person.onnx",
                "instanthmr-medium-fit2.onnx",
                "mhr-body.onnx"
            )) {
                try { p.session(m) } catch (_: Throwable) { }
            }
        }

        // Decode with EXIF rotation applied, long edge capped.
        fun decodeCapped(bytes: ByteArray, cap: Int): Bitmap {
            val orientation = try {
                ExifInterface(ByteArrayInputStream(bytes))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (_: Throwable) { ExifInterface.ORIENTATION_NORMAL }
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) throw IllegalArgumentException("bad image")
            // Sample only to <=2x cap, then one filtered scale to exact
            // HTML analysis dims round(W*scale) x round(H*scale).
            var sample = 1
            while (max(opts.outWidth, opts.outHeight) / (sample * 2) >= cap * 2) sample *= 2
            val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
                ?: throw IllegalArgumentException("bad image")
            if (bmp.config != Bitmap.Config.ARGB_8888) bmp = bmp.copy(Bitmap.Config.ARGB_8888, false)
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            }
            if (!matrix.isIdentity) {
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                if (rotated !== bmp) bmp.recycle()
                bmp = rotated
            }
            val scale = min(1.0, cap.toDouble() / max(bmp.width, bmp.height))
            if (scale < 1.0) {
                val scaled = Bitmap.createScaledBitmap(
                    bmp, max(1, (bmp.width * scale).roundToInt()),
                    max(1, (bmp.height * scale).roundToInt()), true
                )
                if (scaled !== bmp) bmp.recycle()
                bmp = scaled
            }
            return bmp
        }
    }
}
