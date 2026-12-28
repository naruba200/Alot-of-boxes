package com.naruba200.pose_speed_probe

import kotlin.math.*

// Anatomy-v8 boxes ported from test-v8-detector-multicrop.html via
// V8_PORT_SPEC.md: frames from acromion/hip lines, no z-dampening,
// pitch correction + uncertainty-blended auto-improve (page defaults).
data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun len() = sqrt(dot(this))
    fun unit(fallback: Vec3): Vec3 {
        val l = len()
        return if (l <= 1e-9 || !l.isFinite()) fallback else Vec3(x / l, y / l, z / l)
    }
}

fun mid(a: Vec3, b: Vec3) = Vec3((a.x + b.x) / 2, (a.y + b.y) / 2, (a.z + b.z) / 2)
fun clamp(v: Double, lo: Double, hi: Double) = v.coerceIn(lo, hi)
fun smoothstep(x: Double, lo: Double, hi: Double): Double {
    val t = clamp((x - lo) / (hi - lo), 0.0, 1.0)
    return t * t * (3 - 2 * t)
}
fun percentile(values: List<Double>, q: Double): Double {
    if (values.isEmpty()) return 0.0
    val s = values.sorted()
    val at = (s.size - 1) * q
    val lo = floor(at).toInt(); val hi = ceil(at).toInt()
    return if (lo == hi) s[lo] else s[lo] + (s[hi] - s[lo]) * (at - lo)
}

class Frame(val lateral: Vec3, val down: Vec3, val anterior: Vec3)

class Box3D(
    val name: String,
    var cornersCam: Array<Vec3>,       // 8 corners, camera space (m)
    var corners2d: Array<DoubleArray>, // 8 x [x,y] analysis px
    var axes: Frame,
    val anchorCam: Vec3,
    var widthM: Double, var lengthM: Double, var depthM: Double,
    var uncertainty: Double
) {
    // Auto-improve candidate (HTML §9a), applied later with final uncertainty.
    var priorW = Double.NaN; var priorL = Double.NaN; var priorD = Double.NaN
    var extraRawDeg = 0.0; var candidateValid = false
    fun cloneBox(): Box3D {
        val b = Box3D(name, cornersCam.copyOf(), corners2d.map { it.copyOf() }.toTypedArray(),
            axes, anchorCam, widthM, lengthM, depthM, uncertainty)
        b.priorW = priorW; b.priorL = priorL; b.priorD = priorD
        b.extraRawDeg = extraRawDeg; b.candidateValid = candidateValid
        return b
    }
}

class PoseResult(
    val joints2d: Array<DoubleArray>, // 70 x [x,y] analysis px
    val rib: Box3D,
    val pelvis: Box3D,
    val personBox: DoubleArray,       // normalized x1,y1,x2,y2
    val score: Double,
    val runCount: Int = 1,
    val stability: Double? = null,
    val unstable: Boolean = false,
    val guardUsed: Boolean = false,
    // Retained so a dragged joint can recompute the boxes in v2:
    // body-local joints/vertices plus camera translation, all from the
    // same run that produced the skeleton (or the ensemble average).
    val joints3d: Array<Vec3> = Array(70) { Vec3(0.0, 0.0, 0.0) },
    val vertices: FloatArray = FloatArray(0),
    val camTrans: Vec3 = Vec3(0.0, 0.0, 0.0),
    // Flipped-image ensemble (v2): RMS core-joint disagreement between
    // the normal and mirrored runs, as a fraction of the short side.
    // Null when the flipped run was not attempted or failed outright.
    val flipAgreement: Double? = null,
    val flipMerged: Boolean = false
)

// MHR70 left/right joint pairs (HTML_PIPELINE_SPEC section 3). A
// horizontally flipped image swaps anatomical sides, so mirroring a
// result back must swap these labels as well as mirror coordinates.
// Right hand is 21..41, left hand 42..62, same finger order.
val MIRROR_JOINT_PAIRS: Array<IntArray> = run {
    val pairs = mutableListOf(
        intArrayOf(1, 2), intArrayOf(3, 4), intArrayOf(5, 6),
        intArrayOf(7, 8), intArrayOf(9, 10), intArrayOf(11, 12),
        intArrayOf(13, 14), intArrayOf(15, 18), intArrayOf(16, 19),
        intArrayOf(17, 20), intArrayOf(63, 64), intArrayOf(65, 66),
        intArrayOf(67, 68)
    )
    for (i in 21..41) pairs.add(intArrayOf(i, i + 21))
    pairs.toTypedArray()
}

object Boxes {
    val SKELETON_EDGES = arrayOf(
        intArrayOf(0,69),intArrayOf(69,5),intArrayOf(69,6),intArrayOf(5,9),intArrayOf(6,10),intArrayOf(9,10),
        intArrayOf(5,7),intArrayOf(7,62),intArrayOf(6,8),intArrayOf(8,41),
        intArrayOf(9,11),intArrayOf(11,13),intArrayOf(13,17),intArrayOf(10,12),intArrayOf(12,14),intArrayOf(14,20),
        intArrayOf(62,42),intArrayOf(62,46),intArrayOf(62,50),intArrayOf(62,54),intArrayOf(62,58),
        intArrayOf(41,21),intArrayOf(41,25),intArrayOf(41,29),intArrayOf(41,33),intArrayOf(41,37)
    )

    fun derive(
        joints3d: Array<Vec3>, vertices: FloatArray, camTrans: Vec3,
        joints2d: Array<DoubleArray>, personBox: DoubleArray,
        imgW: Int, imgH: Int
    ): Pair<Box3D, Box3D> {
        val focal = 1.05 * hypot(imgW.toDouble(), imgH.toDouble())
        val cx = imgW / 2.0; val cy = imgH / 2.0
        fun project(p: Vec3) = doubleArrayOf(
            focal * p.x / max(p.z, 0.05) + cx,
            focal * p.y / max(p.z, 0.05) + cy
        )

        val shoulderMid = mid(joints3d[5], joints3d[6])
        val hipMid = mid(joints3d[9], joints3d[10])
        val torso = max((hipMid - shoulderMid).len(), 0.05)
        val rawDown = hipMid - shoulderMid

        // Top-down detection: head appears disproportionately large
        // relative to the shoulders (close to camera, looking down).
        // In this view the neck joint is pulled upward toward the crown,
        // so the ribcage must anchor from the acromions instead.
        val head2dW = hypot(joints2d[1][0] - joints2d[3][0], joints2d[1][1] - joints2d[3][1])
        val shoulder2dW = hypot(joints2d[5][0] - joints2d[6][0], joints2d[5][1] - joints2d[6][1])
        val topDown = shoulder2dW > 0 && head2dW / shoulder2dW > 0.75

        fun frameFor(left: Int, right: Int): Frame {
            val lateral = (joints3d[left] - joints3d[right]).unit(Vec3(1.0, 0.0, 0.0))
            var d = rawDown - lateral * rawDown.dot(lateral)
            if (d.len() < 1e-9) {
                val seed = if (abs(lateral.y) >= 0.9) Vec3(0.0, 0.0, 1.0) else Vec3(0.0, 1.0, 0.0)
                d = seed - lateral * seed.dot(lateral)
            }
            val down = d.unit(Vec3(0.0, 1.0, 0.0))
            val anterior = down.cross(lateral).unit(Vec3(0.0, 0.0, -1.0))
            return Frame(lateral, down, anterior)
        }

        // Same as frameFor but takes explicit left/right 3D points instead
        // of joint indices, used for hip fallback when real hips are occluded.
        fun frameForFromPoints(left: Vec3, right: Vec3, downRef: Vec3): Frame {
            val lateral = (left - right).unit(Vec3(1.0, 0.0, 0.0))
            var d = downRef - lateral * downRef.dot(lateral)
            if (d.len() < 1e-9) {
                val seed = if (abs(lateral.y) >= 0.9) Vec3(0.0, 0.0, 1.0) else Vec3(0.0, 1.0, 0.0)
                d = seed - lateral * seed.dot(lateral)
            }
            val down = d.unit(Vec3(0.0, 1.0, 0.0))
            val anterior = down.cross(lateral).unit(Vec3(0.0, 0.0, -1.0))
            return Frame(lateral, down, anterior)
        }

        val spine = rawDown.unit(Vec3(0.0, 1.0, 0.0))
        val thigh = mid(
            (joints3d[11] - joints3d[9]).unit(Vec3(0.0, 1.0, 0.0)),
            (joints3d[12] - joints3d[10]).unit(Vec3(0.0, 1.0, 0.0))
        ).unit(Vec3(0.0, 1.0, 0.0))
        val hipFlexionDeg = acos(clamp(spine.dot(thigh), -1.0, 1.0)) * 180 / PI
        // Lying or sitting: torso is near-horizontal or hips are sharply
        // flexed. Box depth and taper assumptions change for these poses.
        val lyingOrSitting = hipFlexionDeg > 60.0 || abs(spine.y) < 0.35

        fun pitchCorrect(frame: Frame): Pair<Frame, Double> {
            val existingDeg = asin(clamp(-frame.down.z, -1.0, 1.0)) * 180 / PI
            // Primary gate: front-facing poses where 2D projection is reliable.
            val frontGate = smoothstep(-frame.anterior.z, 0.72, 0.92) *
                smoothstep(0.38 - abs(frame.anterior.y), 0.0, 0.18) *
                smoothstep(hipFlexionDeg, 33.0, 50.0) *
                smoothstep(-thigh.z, 0.32, 0.58) *
                smoothstep(spine.z + 0.38, 0.0, 0.20)
            // Alternative gate for back-facing or strongly twisted poses:
            // use 3D depth ordering (hips deeper than shoulders) and thigh
            // direction to estimate pitch even when 2D projection collapses.
            val backGate = if (!facesCamera || directionAmbiguous) {
                val hipDeeper = hipZ > shoulderZ
                val thighDownward = if (hipDeeper) 1.0 else 0.0
                smoothstep(thighDownward, 0.0, 1.0) *
                    smoothstep(hipFlexionDeg, 30.0, 60.0)
            } else 0.0
            val gate = frontGate + backGate
            val descent = smoothstep(thigh.y, 0.38, 0.55)
            val correction = clamp((17 + 6 * descent) - existingDeg, 0.0, 12 + 9 * descent) * gate
            if (correction <= 0.0) return frame to 0.0
            val a = correction * PI / 180
            val down = (frame.down * cos(a) + frame.anterior * sin(a)).unit(frame.down)
            val anterior = (frame.anterior * cos(a) - frame.down * sin(a)).unit(frame.anterior)
            return Frame(frame.lateral, down, anterior) to correction
        }

        fun meshExtents(ranges: Array<IntArray>, anchor: Vec3, frame: Frame): DoubleArray {
            val ant = ArrayList<Double>(); val lat = ArrayList<Double>(); val dwn = ArrayList<Double>()
            for (r in ranges) {
                var i = r[0]
                while (i <= r[1]) {
                    val o = i * 3
                    if (o + 2 < vertices.size) {
                        val p = Vec3(vertices[o].toDouble(), vertices[o + 1].toDouble(), vertices[o + 2].toDouble())
                        if (p.x.isFinite() && p.y.isFinite() && p.z.isFinite()) {
                            val rel = p - anchor
                            ant.add(rel.dot(frame.anterior)); lat.add(rel.dot(frame.lateral)); dwn.add(rel.dot(frame.down))
                        }
                    }
                    i++
                }
            }
            fun spread(v: List<Double>) = percentile(v, 0.95) - percentile(v, 0.05)
            return doubleArrayOf(spread(lat), spread(dwn), spread(ant))
        }

        fun buildBox(
            name: String, frame0: Frame, anchor: Vec3, width: Double,
            top: Double, bottom: Double, ranges: Array<IntArray>,
            ratioLo: Double, ratioHi: Double, taperTop: Double, taperBottom: Double
        ): Triple<Box3D, DoubleArray, Double> {
            val (frame, pitchDeg) = pitchCorrect(frame0)
            val ext = meshExtents(ranges, anchor, frame)
            val depth = clamp(ext[2] * 0.62, ratioLo * width, ratioHi * width)
            val corners = ArrayList<Vec3>()
            val specs = listOf(top to taperTop, bottom to taperBottom)
            for ((d, taper) in specs) {
                val w = width * taper; val dep = depth * taper
                for (a in listOf(dep / 2, -dep / 2)) {
                    for (l in listOf(-w / 2, w / 2)) {
                        corners.add(anchor + frame.lateral * l + frame.down * d + frame.anterior * a + camTrans)
                    }
                }
            }
            val box = Box3D(
                name, corners.toTypedArray(),
                corners.map { project(it) }.toTypedArray(),
                frame, anchor + camTrans, width, bottom - top, depth, 0.0
            )
            return Triple(box, ext, pitchDeg)
        }

        val acromionMid = mid(joints3d[67], joints3d[68])
        val ribFrame0 = frameFor(67, 68)

        // Hip fallback: when hips are hidden by clothing, hair, tail,
        // arms, or legs, the model must guess hip position. Estimate
        // from shoulderMid + torso * down direction so the pelvis box
        // doesn't sink onto the thighs.
        val hip2dValid = joints2d[9][0].isFinite() && joints2d[9][1].isFinite() &&
            joints2d[10][0].isFinite() && joints2d[10][1].isFinite()
        val hipInBox = hip2dValid &&
            joints2d[9][0] in personBox[0] * imgW..personBox[2] * imgW &&
            joints2d[9][1] in personBox[1] * imgH..personBox[3] * imgH &&
            joints2d[10][0] in personBox[0] * imgW..personBox[2] * imgW &&
            joints2d[10][1] in personBox[1] * imgH..personBox[3] * imgH
        val hipDistance = (joints3d[9] - joints3d[10]).len()
        val hipPlausible = hip2dValid && hipInBox && hipDistance in 0.15 * torso..0.9 * torso

        val effHipLeft = if (hipPlausible) joints3d[9]
            else shoulderMid + rawDown * 0.92
        val effHipRight = if (hipPlausible) joints3d[10]
            else shoulderMid + rawDown * 0.92 + (joints3d[10] - joints3d[9]) * 0.5

        val pelvisFrame0 = frameForFromPoints(effHipLeft, effHipRight, rawDown)
        val hipsOccluded = !hipPlausible
        val ribWidth = clamp((joints3d[67] - joints3d[68]).len(), 0.48 * torso, 0.66 * torso)
        // When top-down, anchor ribcage at the acromion (shoulder line)
        // instead of the neck, which is pulled upward toward the crown.
        val neckDown = if (topDown) 0.0 else (joints3d[69] - acromionMid).dot(ribFrame0.down)
        val ribTop = clamp(neckDown, -0.02 * torso, 0.04 * torso) + (if (topDown) 0.0 else 0.015) * torso
        val pelvisWidth = clamp(1.70 * (effHipLeft - effHipRight).len(), 0.48 * torso, 0.60 * torso)

        // 3D depth-based facing: use joint z-depth to determine front/back
        // direction, which is far more stable than 2D projection when the
        // person faces away or twists strongly.
        val shoulderZ = (joints3d[5].z + joints3d[6].z) / 2
        val hipZ = (joints3d[9].z + joints3d[10].z) / 2
        val facesCamera = shoulderZ < hipZ // shoulders closer to camera
        val twistDeg = acos(clamp(
            (joints3d[6] - joints3d[5]).unit(Vec3(1.0, 0.0, 0.0)).dot(
                (joints3d[10] - joints3d[9]).unit(Vec3(1.0, 0.0, 0.0))
            ), -1.0, 1.0)) * 180 / PI
        val directionAmbiguous = twistDeg < 15.0 || twistDeg > 165.0

        val (rib, ribExt, _) = buildBox(
            "rib", ribFrame0, acromionMid, ribWidth, ribTop, ribTop + 0.56 * torso,
            RIBCAGE_VERTEX_RANGES, 0.42, 0.58, 0.96, 1.04
        )
        val (pelvis, pelvisExt, pelvisPitch) = buildBox(
            "pelvis", pelvisFrame0, hipMid, pelvisWidth, -0.20 * torso, 0.12 * torso,
            PELVIS_VERTEX_RANGES, 0.45, 0.62, 1.04, 0.96
        )

        // Collapsed-torso guard: when legs point at the camera and
        // the torso is occluded, shoulder joints can land down by
        // the pelvis, dragging the ribcage box onto the pelvis/tail
        // (user screenshot 2026-12-25). If the rib centre sits
        // closer to the hips than to the neck/shoulder anchor,
        // shift the whole box so its centre lies 30% of the way
        // from that anchor toward the hips. Normal poses, where
        // the rib centre is already near the shoulders, are
        // untouched.
        //
        // ACCURACY IMPROVEMENT: also refuse the shift when the
        // measured torso is implausibly short (shoulders nearly on
        // top of hips) — that usually means the detector locked onto
        // the wrong person or a partial body, and moving the ribcage
        // would only make it worse.
        run {
            fun c2d(box: Box3D) = doubleArrayOf(
                box.corners2d.map { it[0] }.average(),
                box.corners2d.map { it[1] }.average()
            )
            val hip2 = doubleArrayOf(
                (joints2d[9][0] + joints2d[10][0]) / 2,
                (joints2d[9][1] + joints2d[10][1]) / 2
            )
            val sho2 = doubleArrayOf(
                (joints2d[5][0] + joints2d[6][0]) / 2,
                (joints2d[5][1] + joints2d[6][1]) / 2
            )
            val neck2 = joints2d[69]
            fun d2(a: DoubleArray, b: DoubleArray) = hypot(a[0] - b[0], a[1] - b[1])
            val anchor = if (d2(neck2, hip2) > d2(sho2, hip2)) neck2 else sho2
            val torsoPx = d2(sho2, hip2)
            val ribC = c2d(rib)
            val anchorHip = d2(anchor, hip2)
            val minTorso = 0.10 * min(imgW, imgH)
            if (torsoPx > minTorso &&
                anchorHip > 0.08 * min(imgW, imgH) &&
                d2(ribC, hip2) < 0.9 * d2(ribC, anchor)
            ) {
                val target = doubleArrayOf(
                    anchor[0] + 0.30 * (hip2[0] - anchor[0]),
                    anchor[1] + 0.30 * (hip2[1] - anchor[1])
                )
                val dxPx = target[0] - ribC[0]; val dyPx = target[1] - ribC[1]
                val z = rib.cornersCam.map { it.z }.average().coerceAtLeast(0.05)
                val shift = Vec3(dxPx * z / focal, dyPx * z / focal, 0.0)
                rib.cornersCam = rib.cornersCam.map { it + shift }.toTypedArray()
                rib.corners2d = rib.cornersCam.map { project(it) }.toTypedArray()
            }
        }

        // Uncertainty (single-run base score, spec 7.3)
        fun dist2d(a: Int, b: Int) = hypot(joints2d[a][0] - joints2d[b][0], joints2d[a][1] - joints2d[b][1])
        val sm = doubleArrayOf((joints2d[5][0] + joints2d[6][0]) / 2, (joints2d[5][1] + joints2d[6][1]) / 2)
        val hm = doubleArrayOf((joints2d[9][0] + joints2d[10][0]) / 2, (joints2d[9][1] + joints2d[10][1]) / 2)
        val torsoPx = max(hypot(sm[0] - hm[0], sm[1] - hm[1]), 1.0)
        val leanDeg = atan2(abs(sm[0] - hm[0]), abs(sm[1] - hm[1])) * 180 / PI
        val lean = smoothstep(leanDeg, 10.0, 35.0)
        val centerOff = smoothstep(abs(sm[0] - hm[0]) / torsoPx, 0.12, 0.45)
        val acromionPx = dist2d(67, 68); val hipPx = max(dist2d(9, 10), 1.0)
        val ratio = acromionPx / hipPx

        fun uncertainty(box: Box3D, jointIdx: IntArray, isRib: Boolean): Double {
            val facing = clamp((0.70 - abs(box.axes.anterior.z)) / 0.70, 0.0, 1.0)
            val proportion = if (isRib) {
                smoothstep(abs(ln(ratio / 2)), 0.35, 1.2)
            } else {
                max(
                    smoothstep(abs(ln(ratio / 2)), 0.5, 1.4),
                    smoothstep(abs(ln((hipPx / torsoPx) / 0.32)), 0.45, 1.1)
                )
            }
            val px1 = personBox[0] * imgW; val py1 = personBox[1] * imgH
            val px2 = personBox[2] * imgW; val py2 = personBox[3] * imgH
            val jOut = jointIdx.count {
                joints2d[it][0] < px1 || joints2d[it][0] > px2 || joints2d[it][1] < py1 || joints2d[it][1] > py2
            }.toDouble() / jointIdx.size
            val cOut = box.corners2d.count {
                it[0] < 0 || it[0] > imgW || it[1] < 0 || it[1] > imgH
            }.toDouble() / 8
            val outside = clamp(0.7 * jOut + 0.6 * cOut, 0.0, 1.0)
            // Pelvis uncertainty rises when hips are occluded; all
            // uncertainty rises when front/back direction is ambiguous.
            val occlusionPenalty = if (!isRib && hipsOccluded) 0.25 else 0.0
            val twistPenalty = if (directionAmbiguous) 0.20 else 0.0
            val posePenalty = if (!isRib && lyingOrSitting) 0.15 else 0.0
            return clamp(
                0.42 * facing + 0.14 * lean + 0.12 * centerOff + 0.17 * proportion + 0.15 * outside +
                    occlusionPenalty + twistPenalty + posePenalty,
                0.0, 1.0
            )
        }

        val ribU = uncertainty(rib, intArrayOf(5, 6, 67, 68, 69), true)
        val pelvisU = uncertainty(pelvis, intArrayOf(9, 10, 5, 6), false)

        // Auto-improve (spec 6): physical-prior candidate, uncertainty blend.
        fun seg(a: Int, b: Int) = (joints3d[a] - joints3d[b]).len()
        val acromion = seg(67, 68); val shoulder = seg(5, 6); val hip = seg(9, 10)
        val thighLen = (seg(9, 11) + seg(10, 12)) / 2
        val shinLen = (seg(11, 13) + seg(12, 14)) / 2
        val candidates = listOf(torso, acromion / 0.62, shoulder / 0.64, thighLen / 0.83, shinLen / 0.75)
            .filter { it.isFinite() && it > 0.05 }
        val torsoPhysical = if (candidates.isEmpty()) torso
            else torso * clamp(percentile(candidates, 0.5) / torso, 0.85, 1.18)
        val zRef = mid(shoulderMid, hipMid).z + camTrans.z

        fun blend(terms: List<Pair<Double, Double>>): Double {
            val present = terms.filter { it.first.isFinite() && it.first > 0 }
            if (present.isEmpty()) return Double.NaN
            val wSum = present.sumOf { it.second }
            return present.sumOf { it.first * it.second } / wSum
        }

        fun computeCandidate(box: Box3D, ext: DoubleArray, isRib: Boolean, extraRawDeg: Double) {
            if (torso !in 0.15..1.2 || zRef < 0.2) return
            val centreZ = box.cornersCam.map { it.z }.average()
            if (centreZ < 0.05) return
            val depthRatio = clamp(centreZ / zRef, 0.72, 1.38)
            val meshLat = if (ext[0] > 0.02) ext[0] else Double.NaN
            val meshDown = if (ext[1] > 0.02) ext[1] else Double.NaN
            val meshAnt = if (ext[2] > 0.02) ext[2] else Double.NaN
            var priorW: Double; var priorL: Double; var priorD: Double
            if (isRib) {
                priorW = blend(listOf(acromion to 0.40, 0.62 * torsoPhysical to 0.30, 0.97 * shoulder to 0.15, meshLat / 0.85 to 0.15))
                priorL = blend(listOf(0.56 * torsoPhysical to 0.70, meshDown to 0.30))
                priorD = blend(listOf(0.62 * meshAnt to 0.55, 0.46 * priorW to 0.45))
            } else {
                priorW = blend(listOf(1.70 * hip to 0.35, 0.535 * torsoPhysical to 0.45, meshLat / 1.25 to 0.20))
                priorL = blend(listOf(0.32 * torsoPhysical to 0.70, meshDown / 1.05 to 0.30))
                priorD = blend(listOf(0.62 * meshAnt to 0.55, 0.56 * priorW to 0.45))
            }
            priorW *= depthRatio.pow(0.45); priorL *= depthRatio.pow(0.30)
            val priors = doubleArrayOf(priorW, priorL, priorD)
            val currents = doubleArrayOf(box.widthM, box.lengthM, box.depthM)
            for (k in 0..2) {
                if (!priors[k].isFinite() || priors[k] <= 0) return
                val r = priors[k] / currents[k]
                if (r <= 0.55 || r >= 1.8) return
            }
            box.priorW = priorW; box.priorL = priorL; box.priorD = priorD
            box.extraRawDeg = if (isRib) 0.0 else extraRawDeg
            box.candidateValid = true
        }

        // Pelvis extra-pitch candidate (spec 6.1)
        val shin = mid(
            (joints3d[13] - joints3d[11]).unit(Vec3(0.0, 1.0, 0.0)),
            (joints3d[14] - joints3d[12]).unit(Vec3(0.0, 1.0, 0.0))
        ).unit(Vec3(0.0, 1.0, 0.0))
        // HTML: knee-drop from projected 3D joints, not fit joints_2d.
        val hipPx3 = project(hipMid + camTrans)
        val shoulderPx = project(shoulderMid + camTrans)
        val torsoPx3d = hypot(hipPx3[0] - shoulderPx[0], hipPx3[1] - shoulderPx[1])
        val kneePx = project(mid(joints3d[11], joints3d[12]) + camTrans)
        val kneeDropRatio = if (torsoPx3d > 1) (kneePx[1] - hipPx3[1]) / torsoPx3d else 0.0
        val pa = pelvisPitch * PI / 180
        val anterior0 = (pelvis.axes.anterior * cos(pa) + pelvis.axes.down * sin(pa)).unit(pelvis.axes.anterior)
        val frontal = smoothstep(-anterior0.z, 0.65, 0.90) * smoothstep(0.45 - abs(anterior0.y), 0.0, 0.20)
        val toward = smoothstep(-thigh.z, 0.30, 0.65)
        val flexion = smoothstep(hipFlexionDeg, 28.0, 55.0)
        val descent = smoothstep(thigh.y, 0.34, 0.58)
        val support = smoothstep(shin.y, 0.60, 0.90) * (0.5 + 0.5 * smoothstep(shin.z, -0.10, 0.35))
        val centreZ = pelvis.cornersCam.map { it.z }.average()
        val depthRatio = if (zRef > 0.2) clamp(centreZ / zRef, 0.72, 1.38) else 1.0
        val lift = clamp(
            smoothstep(-spine.z, 0.04, 0.20) + 0.25 * smoothstep(1 - depthRatio, 0.01, 0.07), 0.0, 1.0
        )
        val kneeDrop = smoothstep(kneeDropRatio, 0.38, 0.62)
        val extraRaw = min(16.0, frontal * toward * descent *
            (3.5 + 4.5 * flexion + 9 * lift * support + 2.5 * kneeDrop))

        computeCandidate(rib, ribExt, true, 0.0)
        computeCandidate(pelvis, pelvisExt, false, extraRaw)

        rib.uncertainty = ribU; pelvis.uncertainty = pelvisU
        return rib to pelvis
    }

    // HTML §9b applyAutoImprove: blend candidate by final uncertainty.
    fun applyAutoImprove(box: Box3D, scoreIn: Double, imgW: Int, imgH: Int) {
        if (!box.candidateValid) return
        val score = if (scoreIn.isFinite()) clamp(scoreIn, 0.0, 1.0) else 0.25
        val priors = doubleArrayOf(box.priorW, box.priorL, box.priorD)
        val currents = doubleArrayOf(box.widthM, box.lengthM, box.depthM)
        // ACCURACY TUNE: blend more aggressively toward the physical
        // prior as uncertainty grows, and start blending at lower
        // uncertainty so borderline boxes get corrected sooner.
        val blendW = 0.15 + 0.85 * smoothstep(score, 0.03, 0.45)
        val scales = DoubleArray(3)
        for (k in 0..2) {
            var sc = clamp(exp(blendW * ln(priors[k] / currents[k])), 0.82, 1.18)
            if (abs(ln(sc)) < 0.015) sc = 1.0
            scales[k] = sc
        }
        var extraDeg = 0.0
        if (box.extraRawDeg > 0) {
            val uncT = smoothstep(score, 0.18, 0.55)
            extraDeg = min(box.extraRawDeg * (1 - 0.65 * uncT), 16 - 8 * uncT)
            if (extraDeg < 0.05) extraDeg = 0.0
        }
        if (extraDeg == 0.0 && scales.all { it == 1.0 }) return
        val focal = 1.05 * hypot(imgW.toDouble(), imgH.toDouble())
        val cx = imgW / 2.0; val cy = imgH / 2.0
        val old = box.axes
        val a = extraDeg * PI / 180
        val newDown = (old.down * cos(a) + old.anterior * sin(a)).unit(old.down)
        val newAnt = (old.anterior * cos(a) - old.down * sin(a)).unit(old.anterior)
        val newAxes = Frame(old.lateral, newDown, newAnt)
        box.cornersCam = box.cornersCam.map { c ->
            val rel = c - box.anchorCam
            val lx = rel.dot(old.lateral) * scales[0]
            val ly = rel.dot(old.down) * scales[1]
            val lz = rel.dot(old.anterior) * scales[2]
            box.anchorCam + newAxes.lateral * lx + newAxes.down * ly + newAxes.anterior * lz
        }.toTypedArray()
        box.axes = newAxes
        box.corners2d = box.cornersCam.map {
            doubleArrayOf(focal * it.x / max(it.z, 0.05) + cx, focal * it.y / max(it.z, 0.05) + cy)
        }.toTypedArray()
        box.widthM *= scales[0]; box.lengthM *= scales[1]; box.depthM *= scales[2]
    }
}
