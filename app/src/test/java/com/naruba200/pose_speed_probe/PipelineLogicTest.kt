package com.naruba200.pose_speed_probe

import com.naruba200.pose_speed_probe.Pipeline.GuardM
import com.naruba200.pose_speed_probe.Pipeline.Run
import org.junit.Test
import kotlin.math.*

/**
 * Unit tests for pure logic in Pipeline.kt (IOU, guard metrics, guard score).
 * These construct data objects directly — no Android, no ONNX, no bitmaps.
 */
class PipelineLogicTest {

    // ---------- helpers ----------

    private fun joint(x: Double, y: Double) = doubleArrayOf(x, y)

    private fun runWithJoints(vararg joints: DoubleArray): Run {
        val j2d = Array(70) { i -> if (i < joints.size) joints[i] else doubleArrayOf(0.0, 0.0) }
        val j3d = Array(70) { Vec3(0.0, 0.0, 0.0) }
        val rib = Box3D(
            "rib",
            Array(8) { Vec3(0.0, 0.0, 0.0) },
            Array(8) { doubleArrayOf(0.0, 0.0) },
            Frame(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, -1.0)),
            Vec3(0.0, 0.0, 0.0), 0.3, 0.6, 0.2, 0.1
        )
        val pelvis = Box3D(
            "pelvis",
            Array(8) { Vec3(0.0, 0.0, 0.0) },
            Array(8) { doubleArrayOf(0.0, 0.0) },
            Frame(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, -1.0)),
            Vec3(0.0, 0.0, 0.0), 0.3, 0.4, 0.2, 0.1
        )
        return Run("test", doubleArrayOf(0.2, 0.2, 0.8, 0.8), j2d, rib, pelvis, j3d)
    }

    // ---------- IOU ----------

    @Test
    fun iou_identical_boxes_is_1() {
        val a = doubleArrayOf(0.2, 0.3, 0.8, 0.9)
        assertEquals(1.0, iou(a, a), 1e-9)
    }

    @Test
    fun iou_disjoint_boxes_is_0() {
        val a = doubleArrayOf(0.0, 0.0, 0.2, 0.2)
        val b = doubleArrayOf(0.8, 0.8, 1.0, 1.0)
        assertEquals(0.0, iou(a, b), 1e-9)
    }

    @Test
    fun iou_partial_overlap() {
        // a = [0,0,2,2], b = [1,1,3,3] -> inter = [1,1,2,2] area=1, union=4+4-1=7
        val a = doubleArrayOf(0.0, 0.0, 2.0, 2.0)
        val b = doubleArrayOf(1.0, 1.0, 3.0, 3.0)
        assertEquals(1.0 / 7.0, iou(a, b), 1e-9)
    }

    @Test
    fun iou_containment() {
        // small inside big: inter = small area, union = big area
        val big = doubleArrayOf(0.0, 0.0, 4.0, 4.0)
        val small = doubleArrayOf(1.0, 1.0, 2.0, 2.0)
        assertEquals(1.0 / 16.0, iou(big, small), 1e-9)
    }

    // ---------- guardMetrics ----------

    @Test
    fun guardMetrics_torso_and_ratios() {
        val run = runWithJoints(
            joint(0.0, 0.0), // 0 nose
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(100.0, 100.0),   // 5 left shoulder
            joint(140.0, 100.0),   // 6 right shoulder -> shoulder width 40
            joint(0.0, 0.0), joint(0.0, 0.0),
            joint(100.0, 300.0),   // 9 left hip
            joint(140.0, 300.0),   // 10 right hip -> hip width 40, torso height 200
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0), joint(0.0, 0.0),
            joint(90.0, 250.0),    // 67 left acromion
            joint(150.0, 250.0),   // 68 right acromion -> acromion width 60
            joint(120.0, 150.0)    // 69 neck
        )
        val box = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val m = guardMetrics(run, box, 1000, 1000)

        // torso = hypot(120-120, 300-100) = 200
        assertEquals(200.0, m.torso, 1e-6)
        // shoulder = hypot(150-100, 250-250) / torso = 50/200 = 0.25
        assertEquals(0.25, m.shoulderTorso, 1e-6)
        // hip = hypot(140-100, 300-300) / torso = 40/200 = 0.2
        assertEquals(0.2, m.hipTorso, 1e-6)
        // core inside: joints 5,6,9,10,67,68,69 all in [0,1]x[0,1] normalized
        // x: 100/1000=0.1, 140/1000=0.14, 90/1000=0.09, 150/1000=0.15, 120/1000=0.12 -> all in [0,1]
        // y: 100/1000=0.1, 300/1000=0.3, 250/1000=0.25, 150/1000=0.15 -> all in [0,1]
        assertEquals(7, m.coreInside)
    }

    @Test
    fun guardMetrics_corners_outside_image() {
        val run = runWithJoints()
        // Box with corners at (-100, -100) and (2000, 2000) on a 1000x1000 image
        val box = doubleArrayOf(-0.1, -0.1, 2.0, 2.0)
        val m = guardMetrics(run, box, 1000, 1000)
        // All 16 corners are outside [0,1000]x[0,1000] since box extends beyond
        assertEquals(0, m.cornersInside)
    }

    @Test
    fun guardMetrics_all_corners_inside() {
        val run = runWithJoints()
        val box = doubleArrayOf(0.1, 0.1, 0.9, 0.9)
        val m = guardMetrics(run, box, 1000, 1000)
        // All corners at (100,100) which is inside [0,1000]x[0,1000]
        assertEquals(16, m.cornersInside)
    }

    // ---------- guardScore ----------

    @Test
    fun guardScore_high_detection_score_wins() {
        val run = runWithJoints()
        val box = doubleArrayOf(0.2, 0.2, 0.8, 0.8)
        val fm = GuardM(200.0, 0.25, 0.2, doubleArrayOf(0.5, 0.5), 7, 16)

        val good = guardScore("good", box, 0.9, run, fm, 1000, 1000)
        val bad = guardScore("bad", box, 0.3, run, fm, 1000, 1000)

        assertTrue(good > bad, "Higher detection score should yield higher guard score")
    }

    @Test
    fun guardScore_tiny_box_penalized() {
        val run = runWithJoints()
        val fm = GuardM(200.0, 0.25, 0.2, doubleArrayOf(0.5, 0.5), 7, 16)

        val normal = guardScore("normal", doubleArrayOf(0.2, 0.2, 0.8, 0.8), 0.5, run, fm, 1000, 1000)
        val tiny = guardScore("tiny", doubleArrayOf(0.4, 0.4, 0.45, 0.45), 0.5, run, fm, 1000, 1000)

        assertTrue(normal > tiny, "Tiny box should be penalized")
    }

    @Test
    fun guardScore_center_far_from_fallback_penalized() {
        val run = runWithJoints()
        // fallback center far away
        val fm = GuardM(200.0, 0.25, 0.2, doubleArrayOf(0.9, 0.9), 7, 16)

        val score = guardScore("test", doubleArrayOf(0.2, 0.2, 0.8, 0.8), 0.5, run, fm, 1000, 1000)
        // center distance = hypot(0.5-0.9, 0.5-0.9) = ~0.566, penalty = 1.1 * min(0.566, 0.6) = ~0.62
        assertTrue(score < 1.0, "Center far from fallback should reduce score")
    }
}
