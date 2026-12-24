package com.naruba200.pose_speed_probe

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import kotlin.math.*

// v2 drawing-reference filters. All operate on the analysis bitmap
// (long edge capped at 1280) and return a same-size bitmap, so joint
// and box coordinates never move when a filter changes. Pixel loops
// are O(w*h) with sliding-window blur; no RenderScript, no GPU EP.
object Filters {
    const val NONE = "goc"
    const val GRAY = "den-trang"
    const val PENCIL = "phac-chi"
    const val CONTRAST = "tuong-phan"
    const val BLUR_BG = "mo-nen"

    val NAMES = listOf(
        NONE to "Ảnh gốc",
        GRAY to "Đen trắng",
        PENCIL to "Phác chì",
        CONTRAST to "Tương phản",
        BLUR_BG to "Mờ nền"
    )

    fun apply(
        id: String, src: Bitmap,
        joints2d: Array<DoubleArray>?, personBox: DoubleArray?
    ): Bitmap = when (id) {
        GRAY -> colorMatrix(src, ColorMatrix().apply { setSaturation(0f) })
        CONTRAST -> {
            val c = 1.38f
            val t = (1f - c) * 127.5f
            colorMatrix(src, ColorMatrix(floatArrayOf(
                c, 0f, 0f, 0f, t,
                0f, c, 0f, 0f, t,
                0f, 0f, c, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )))
        }
        PENCIL -> pencil(src)
        BLUR_BG -> blurBackground(src, joints2d, personBox)
        else -> src
    }

    private fun colorMatrix(src: Bitmap, matrix: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun grayOf(px: IntArray): FloatArray {
        val gray = FloatArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            gray[i] = 0.299f * ((c shr 16) and 0xFF) +
                0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
        return gray
    }

    // Separable sliding-window box blur, edge-clamped.
    private fun boxBlur(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val win = radius * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (x in -radius..radius) sum += src[row + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum / win
                val leave = src[row + (x - radius).coerceIn(0, w - 1)]
                val enter = src[row + (x + radius + 1).coerceIn(0, w - 1)]
                sum += enter - leave
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in -radius..radius) sum += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / win
                val leave = tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                val enter = tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                sum += enter - leave
            }
        }
        return out
    }

    // Classic pencil sketch: dodge the grayscale against a blurred
    // inverted copy. Flat areas go white, edges stay as graphite.
    private fun pencil(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = grayOf(px)
        val inverted = FloatArray(px.size) { 255f - gray[it] }
        val radius = max(4, min(w, h) / 90)
        var blurred = boxBlur(inverted, w, h, radius)
        blurred = boxBlur(blurred, w, h, radius)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val denom = 255f - blurred[i]
            var v = if (denom <= 1f) 255f else gray[i] * 255f / denom
            // Slight paper tone and graphite floor so the sketch does
            // not blow out to pure white on bright photos.
            v = (v * 0.96f + 6f).coerceIn(24f, 250f)
            val g = v.roundToInt()
            outPx[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    // Background blur without a segmentation model: the sharp region
    // is the distance field around the skeleton (torso quad plus limb
    // segments plus a head disc), feathered outward. It is an
    // approximation: loose clothing and hair far from the skeleton
    // will soften, which is acceptable for a drawing reference and
    // is stated in the UI hint.
    private fun blurBackground(
        src: Bitmap, joints2d: Array<DoubleArray>?, personBox: DoubleArray?
    ): Bitmap {
        val w = src.width; val h = src.height
        // Strong blur by downscale + upscale, then one box pass to
        // hide the bilinear facets.
        val smallW = max(8, w / 10); val smallH = max(8, h / 10)
        val small = Bitmap.createScaledBitmap(src, smallW, smallH, true)
        val blurredBmp = Bitmap.createScaledBitmap(small, w, h, true)
        if (small !== blurredBmp) small.recycle()

        val sharpPx = IntArray(w * h)
        src.getPixels(sharpPx, 0, w, 0, 0, w, h)
        val blurPx = IntArray(w * h)
        blurredBmp.getPixels(blurPx, 0, w, 0, 0, w, h)
        blurredBmp.recycle()

        // Mask on a coarse grid, bilinearly sampled per pixel.
        val step = 4
        val gw = w / step + 2; val gh = h / step + 2
        val mask = FloatArray(gw * gh)
        val segments = mutableListOf<DoubleArray>()
        var torsoPx = min(w, h) * 0.3
        if (joints2d != null && joints2d.size >= 70) {
            for (e in Boxes.SKELETON_EDGES) {
                val a = joints2d[e[0]]; val b = joints2d[e[1]]
                segments.add(doubleArrayOf(a[0], a[1], b[0], b[1]))
            }
            val sm = doubleArrayOf(
                (joints2d[5][0] + joints2d[6][0]) / 2,
                (joints2d[5][1] + joints2d[6][1]) / 2
            )
            val hm = doubleArrayOf(
                (joints2d[9][0] + joints2d[10][0]) / 2,
                (joints2d[9][1] + joints2d[10][1]) / 2
            )
            torsoPx = max(hypot(sm[0] - hm[0], sm[1] - hm[1]), 20.0)
            // Spine segment keeps the torso core sharp.
            segments.add(doubleArrayOf(sm[0], sm[1], hm[0], hm[1]))
        }
        val keepR = torsoPx * 0.34
        val featherR = torsoPx * 0.62
        // Fallback region when there is no pose: the person box.
        val bx1 = (personBox?.get(0) ?: 0.15) * w
        val by1 = (personBox?.get(1) ?: 0.05) * h
        val bx2 = (personBox?.get(2) ?: 0.85) * w
        val by2 = (personBox?.get(3) ?: 0.95) * h

        fun segDist(px: Double, py: Double, s: DoubleArray): Double {
            val dx = s[2] - s[0]; val dy = s[3] - s[1]
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq <= 0) 0.0 else
                (((px - s[0]) * dx + (py - s[1]) * dy) / lenSq).coerceIn(0.0, 1.0)
            return hypot(px - (s[0] + t * dx), py - (s[1] + t * dy))
        }

        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val px = gx * step.toDouble(); val py = gy * step.toDouble()
                var d = Double.MAX_VALUE
                if (segments.isNotEmpty()) {
                    for (s in segments) {
                        val sd = segDist(px, py, s)
                        if (sd < d) d = sd
                    }
                    // Head disc around the nose joint.
                    val nose = joints2d!![0]
                    val headD = hypot(px - nose[0], py - nose[1]) - torsoPx * 0.16
                    if (headD < d) d = headD
                } else {
                    val dx = max(max(bx1 - px, px - bx2), 0.0)
                    val dy = max(max(by1 - py, py - by2), 0.0)
                    d = hypot(dx, dy)
                }
                mask[gy * gw + gx] =
                    (1.0 - smoothstep(d, keepR, featherR)).toFloat()
            }
        }

        val outPx = IntArray(w * h)
        for (y in 0 until h) {
            val gyf = y.toFloat() / step
            val gy0 = gyf.toInt().coerceIn(0, gh - 2)
            val fy = (gyf - gy0).coerceIn(0f, 1f)
            for (x in 0 until w) {
                val gxf = x.toFloat() / step
                val gx0 = gxf.toInt().coerceIn(0, gw - 2)
                val fx = (gxf - gx0).coerceIn(0f, 1f)
                val m00 = mask[gy0 * gw + gx0]; val m10 = mask[gy0 * gw + gx0 + 1]
                val m01 = mask[(gy0 + 1) * gw + gx0]; val m11 = mask[(gy0 + 1) * gw + gx0 + 1]
                val m = (m00 * (1 - fx) + m10 * fx) * (1 - fy) +
                    (m01 * (1 - fx) + m11 * fx) * fy
                val i = y * w + x
                val s = sharpPx[i]; val b = blurPx[i]
                val r = (((s shr 16) and 0xFF) * m + ((b shr 16) and 0xFF) * (1 - m)).roundToInt()
                val g = (((s shr 8) and 0xFF) * m + ((b shr 8) and 0xFF) * (1 - m)).roundToInt()
                val bl = ((s and 0xFF) * m + (b and 0xFF) * (1 - m)).roundToInt()
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }
}
