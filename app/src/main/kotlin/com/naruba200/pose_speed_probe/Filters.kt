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
    const val GRAY_DEEP = "den-trang-dam-bong"
    const val GRAY_LIGHT = "den-trang-nhat"
    const val VALUE3 = "3-muc-sang-toi"
    const val VALUE5 = "5-muc-sang-toi"
    const val PENCIL = "phac-chi"
    const val PENCIL_BOLD = "phac-chi-net-dam"
    const val PENCIL_LIGHT = "phac-chi-net-nhe"
    const val OUTLINE = "chi-net-vien"
    const val CHARCOAL = "phac-chi-than-dam"
    const val CONTRAST = "tuong-phan"
    const val BLUR_BG = "mo-nen"
    const val SHADE_DEEP = "bong-dam"
    const val VALUE_EDGE = "3-muc-net"
    const val FOLDS = "nep-gap"
    const val FOLDS_COLOR = "nep-gap-mau"
    const val SHADE_COLOR = "bong-sau-mau"

    // Grouped in reading order: plain, grayscale family, pencil
    // family, then colour filters. Labels name the visible effect
    // so a chip is understandable without trying it first.
    val NAMES = listOf(
        NONE to "Ảnh gốc",
        GRAY to "Đen trắng",
        GRAY_DEEP to "Đậm bóng",
        GRAY_LIGHT to "Đen trắng nhạt",
        VALUE3 to "3 mức sáng tối",
        VALUE5 to "5 mức sáng tối",
        PENCIL to "Phác chì",
        PENCIL_BOLD to "Chì nét đậm",
        PENCIL_LIGHT to "Chì nét nhẹ",
        OUTLINE to "Chỉ nét viền",
        CHARCOAL to "Chì than đậm",
        CONTRAST to "Tương phản",
        SHADE_DEEP to "Bóng đậm",
        VALUE_EDGE to "3 mức + nét",
        FOLDS to "Nếp gấp",
        FOLDS_COLOR to "Nếp gấp màu",
        SHADE_COLOR to "Bóng sâu màu",
        BLUR_BG to "Mờ nền"
    )

    fun apply(
        id: String, src: Bitmap,
        joints2d: Array<DoubleArray>?, personBox: DoubleArray?
    ): Bitmap = when (id) {
        GRAY -> colorMatrix(src, ColorMatrix().apply { setSaturation(0f) })
        GRAY_DEEP -> grayDeep(src)
        GRAY_LIGHT -> grayLight(src)
        VALUE3 -> valueLevels(src, 3)
        VALUE5 -> valueLevels(src, 5)
        CONTRAST -> contrast(src)
        PENCIL -> pencil(src)
        PENCIL_BOLD -> pencil(src, edgeStrength = 0.88f, tone = 1.58f, gamma = 1.32f)
        PENCIL_LIGHT -> pencil(
            src, edgeStrength = 0.34f, tone = 0.62f, gamma = 0.92f,
            claheBlend = 0.3f, floor = 90f
        )
        OUTLINE -> outline(src)
        CHARCOAL -> pencil(
            src, edgeStrength = 0.72f, tone = 1.95f, gamma = 1.48f,
            claheBlend = 0.65f, floor = 8f, charcoal = true
        )
        SHADE_DEEP -> shadeFolds(src, color = false, foldGain = 0.35f, deep = 1f)
        VALUE_EDGE -> valueEdge(src)
        FOLDS -> shadeFolds(src, color = false, foldGain = 1f, deep = 0.4f)
        FOLDS_COLOR -> shadeFolds(src, color = true, foldGain = 1f, deep = 0.3f)
        SHADE_COLOR -> shadeFolds(src, color = true, foldGain = 0.35f, deep = 1f)
        BLUR_BG -> blurBackground(src, joints2d, personBox)
        else -> src
    }

    private fun grayBitmap(src: Bitmap, map: (Float) -> Float): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = grayOf(px)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val g = map(gray[i]).roundToInt().coerceIn(0, 255)
            outPx[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    // Deep shadows, light highlights: local contrast first, then a
    // strong S-curve pushes darks down and brights up.
    private fun grayDeep(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = clahe(grayOf(px), w, h, clip = 2.0f, blend = 0.45f)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val x = (gray[i] / 255f).coerceIn(0f, 1f)
            val s = x * x * (3f - 2f * x)
            val v = (x + (s - x) * 0.9f).coerceIn(0f, 1f).pow(1.08f) * 255f
            val g = v.roundToInt().coerceIn(0, 255)
            outPx[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    // Light overall: values compressed into the bright range so
    // pencil lines drawn over it stay readable.
    private fun grayLight(src: Bitmap): Bitmap =
        grayBitmap(src) { v -> 255f - (255f - v) * 0.42f }

    // Value study: posterize to 3 or 5 flat levels. Mild local
    // contrast first so shadow shapes separate before flattening.
    private fun valueLevels(src: Bitmap, levels: Int): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = clahe(grayOf(px), w, h, clip = 1.8f, blend = 0.35f)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val step = (gray[i] / 255f * levels).toInt().coerceIn(0, levels - 1)
            val g = (step * 255f / (levels - 1) * 0.86f + 18f).roundToInt()
            outPx[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    // Outline only: Sobel edges on white paper, no shading. Edge
    // map is lightly blurred so lines read at phone size, then
    // soft-thresholded to drop photo noise.
    private fun outline(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = clahe(grayOf(px), w, h, clip = 1.8f, blend = 0.4f)
        val edge = boxBlur(sobel(gray, w, h), w, h, 1)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val e = ((edge[i] - 14f) / 120f).coerceIn(0f, 1f)
            val g = (252f - e.pow(0.7f) * 225f).roundToInt().coerceIn(0, 255)
            outPx[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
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

    // Pencil sketch v2.1: the v2 dodge alone washed out on bright
    // cosplay photos (near-white everywhere, faint lines). Now:
    // CLAHE-lite local contrast on gray first, dodge-blur for tone,
    // Sobel edges multiplied back as graphite, gamma to deepen
    // lines, warm paper tint. Lines stay dark, flat areas paper.
    // One pencil engine, four strengths: default (v2.1 values),
    // bold lines, light lines, and charcoal (extra shadow crush
    // plus neutral-cool tint instead of warm paper).
    private fun pencil(
        src: Bitmap,
        edgeStrength: Float = 0.58f,
        tone: Float = 1.28f,
        gamma: Float = 1.16f,
        claheBlend: Float = 0.5f,
        floor: Float = 18f,
        charcoal: Boolean = false
    ): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = clahe(grayOf(px), w, h, clip = 1.8f, blend = claheBlend)
        val inverted = FloatArray(px.size) { 255f - gray[it] }
        val radius = max(3, min(w, h) / 140)
        var blurred = boxBlur(inverted, w, h, radius)
        blurred = boxBlur(blurred, w, h, radius)
        val edge = sobel(gray, w, h)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val denom = 255f - blurred[i]
            var v = if (denom <= 1f) 255f else gray[i] * 255f / denom
            // Tone from dodge, capped so mid-tones keep shading.
            v = 255f - (255f - v.coerceIn(0f, 255f)) * tone
            // Graphite edges.
            v *= (1f - (edge[i] / 255f).coerceIn(0f, 1f) * edgeStrength)
            if (charcoal) {
                // Crush shadows harder than highlights, charcoal-style.
                val shadow = (1f - gray[i] / 255f).coerceIn(0f, 1f)
                v *= (1f - shadow * shadow * 0.38f)
            }
            // Gamma deepen + paper floor/ceiling.
            v = 255f * (v.coerceIn(0f, 255f) / 255f).pow(gamma)
            v = v.coerceIn(floor, 248f)
            val g = v.roundToInt()
            val r = if (charcoal) g else min(255, (g * 1.03f).roundToInt())
            val b = if (charcoal) min(255, (g * 1.02f).roundToInt())
                else (g * 0.94f).roundToInt()
            outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun sobel(gray: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(gray.size)
        fun at(x: Int, y: Int) = gray[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
        for (y in 0 until h) for (x in 0 until w) {
            val gx = -at(x-1,y-1) - 2*at(x-1,y) - at(x-1,y+1) +
                at(x+1,y-1) + 2*at(x+1,y) + at(x+1,y+1)
            val gy = -at(x-1,y-1) - 2*at(x,y-1) - at(x+1,y-1) +
                at(x-1,y+1) + 2*at(x,y+1) + at(x+1,y+1)
            out[y * w + x] = (hypot(gx, gy) * 0.55f).coerceIn(0f, 255f)
        }
        return out
    }

    // CLAHE-lite: 8x8 tiles, clipped histogram equalization,
    // bilinear blend between tile LUTs, mixed with original.
    private fun clahe(gray: FloatArray, w: Int, h: Int, clip: Float, blend: Float): FloatArray {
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
            val limit = clip * n / 256f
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
            val eq = (luts[ty*tiles+tx][v] * (1-ax) + luts[ty*tiles+tx1][v] * ax) * (1-ay) +
                (luts[ty1*tiles+tx][v] * (1-ax) + luts[ty1*tiles+tx1][v] * ax) * ay
            out[y * w + x] = gray[y * w + x] * (1 - blend) + eq * blend
        }
        return out
    }

    // Strong contrast v2.1: CLAHE on luma (local detail), strong
    // S-curve (deep shadows, bright highlights), saturation lift.
    // v2 was a mild 1.38 linear scale that mostly darkened.
    private fun contrast(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val luma = clahe(grayOf(px), w, h, clip = 2.0f, blend = 0.55f)
        fun scurve(v: Float): Float {
            val x = (v / 255f).coerceIn(0f, 1f)
            val s = x * x * (3f - 2f * x)          // smoothstep
            val strong = x + (s - x) * 0.85f        // overshoot S
            return (strong.coerceIn(0f, 1f)).pow(0.94f) * 255f
        }
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            val r0 = ((c shr 16) and 0xFF).toFloat()
            val g0 = ((c shr 8) and 0xFF).toFloat()
            val b0 = (c and 0xFF).toFloat()
            val oldL = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
            val newL = scurve(luma[i])
            // Scale colour by luma ratio (keeps hue), then saturate.
            val ratio = if (oldL > 1f) newL / oldL else 1f
            var r = r0 * ratio; var g = g0 * ratio; var b = b0 * ratio
            val avg = (r + g + b) / 3f
            r = avg + (r - avg) * 1.26f
            g = avg + (g - avg) * 1.26f
            b = avg + (b - avg) * 1.26f
            outPx[i] = (0xFF shl 24) or
                (r.roundToInt().coerceIn(0,255) shl 16) or
                (g.roundToInt().coerceIn(0,255) shl 8) or
                b.roundToInt().coerceIn(0,255)
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }


    // Shading/fold emphasis: CLAHE local contrast separates shadow
    // shapes; high-frequency detail (gray minus blurred gray) is
    // amplified so clothing folds and body shading read clearly.
    // deep crushes shadows; color keeps hue by luma ratio.
    private fun shadeFolds(src: Bitmap, color: Boolean, foldGain: Float, deep: Float): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val base = clahe(grayOf(px), w, h, clip = 2.2f, blend = 0.6f)
        val radius = max(2, min(w, h) / 90)
        val blurred = boxBlur(boxBlur(base, w, h, radius), w, h, radius)
        val edge = sobel(base, w, h)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            var v = base[i] + (base[i] - blurred[i]) * (1.6f * foldGain)
            v *= (1f - (edge[i] / 255f).coerceIn(0f, 1f) * 0.38f * foldGain)
            val x = (v / 255f).coerceIn(0f, 1f)
            val sCurve = x * x * (3f - 2f * x)
            v = (x + (sCurve - x) * (0.35f + 0.55f * deep)).coerceIn(0f, 1f)
                .pow(1f + 0.14f * deep) * 255f
            if (!color) {
                val g = v.roundToInt().coerceIn(0, 255)
                outPx[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            } else {
                val c = px[i]
                val r0 = ((c shr 16) and 0xFF).toFloat()
                val g0 = ((c shr 8) and 0xFF).toFloat()
                val b0 = (c and 0xFF).toFloat()
                val oldL = max(0.299f * r0 + 0.587f * g0 + 0.114f * b0, 1f)
                val ratio = v / oldL
                var r = r0 * ratio; var g = g0 * ratio; var b = b0 * ratio
                val avg = (r + g + b) / 3f
                val sat = 1f + 0.18f * deep
                r = avg + (r - avg) * sat; g = avg + (g - avg) * sat; b = avg + (b - avg) * sat
                outPx[i] = (0xFF shl 24) or
                    (r.roundToInt().coerceIn(0, 255) shl 16) or
                    (g.roundToInt().coerceIn(0, 255) shl 8) or
                    b.roundToInt().coerceIn(0, 255)
            }
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    // Three value levels with fold edges drawn back in.
    private fun valueEdge(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = clahe(grayOf(px), w, h, clip = 2.0f, blend = 0.5f)
        val edge = boxBlur(sobel(gray, w, h), w, h, 1)
        val outPx = IntArray(px.size)
        for (i in px.indices) {
            val step = (gray[i] / 255f * 3).toInt().coerceIn(0, 2)
            var v = step * 110f + 28f
            v *= (1f - ((edge[i] - 12f) / 140f).coerceIn(0f, 1f) * 0.75f)
            val g = v.roundToInt().coerceIn(0, 255)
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
