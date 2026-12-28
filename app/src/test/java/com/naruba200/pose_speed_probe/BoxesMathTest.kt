package com.naruba200.pose_speed_probe

import org.junit.Test
import kotlin.math.*

/**
 * Unit tests for pure math / geometry helpers in Boxes.kt.
 * These have no Android or ONNX dependencies and can run on any JVM.
 */
class BoxesMathTest {

    @Test
    fun smoothstep_clamps_outside_range() {
        // t < 0 -> 0
        assertEquals(0.0, smoothstep(-1.0, 0.0, 1.0), 1e-9)
        // t > 1 -> 1
        assertEquals(1.0, smoothstep(2.0, 0.0, 1.0), 1e-9)
    }

    @Test
    fun smoothstep_boundaries() {
        assertEquals(0.0, smoothstep(0.0, 0.0, 1.0), 1e-9)
        assertEquals(1.0, smoothstep(1.0, 0.0, 1.0), 1e-9)
    }

    @Test
    fun smoothstep_midpoint_is_0_5() {
        // smoothstep(0.5) = 0.5*0.5*(3-1) = 0.5
        assertEquals(0.5, smoothstep(0.5, 0.0, 1.0), 1e-9)
    }

    @Test
    fun smoothstep_s_steepness() {
        // At t=0.25: 0.25^2 * (3 - 2*0.25) = 0.0625 * 2.5 = 0.15625
        assertEquals(0.15625, smoothstep(0.25, 0.0, 1.0), 1e-9)
        // At t=0.75: 0.75^2 * (3 - 2*0.75) = 0.5625 * 1.5 = 0.84375
        assertEquals(0.84375, smoothstep(0.75, 0.0, 1.0), 1e-9)
    }

    @Test
    fun percentile_single_element() {
        assertEquals(5.0, percentile(listOf(5.0), 0.5), 1e-9)
        assertEquals(5.0, percentile(listOf(5.0), 0.0), 1e-9)
        assertEquals(5.0, percentile(listOf(5.0), 1.0), 1e-9)
    }

    @Test
    fun percentile_empty_returns_zero() {
        assertEquals(0.0, percentile(emptyList(), 0.5), 1e-9)
    }

    @Test
    fun percentile_linear() {
        val vals = listOf(1.0, 2.0, 3.0, 4.0, 5.0)
        // q=0.0 -> min = 1
        assertEquals(1.0, percentile(vals, 0.0), 1e-9)
        // q=1.0 -> max = 5
        assertEquals(5.0, percentile(vals, 1.0), 1e-9)
        // q=0.5 -> median = 3
        assertEquals(3.0, percentile(vals, 0.5), 1e-9)
        // q=0.25 -> index = 4*0.25 = 1.0 -> vals[1] = 2
        assertEquals(2.0, percentile(vals, 0.25), 1e-9)
        // q=0.75 -> index = 4*0.75 = 3.0 -> vals[3] = 4
        assertEquals(4.0, percentile(vals, 0.75), 1e-9)
    }

    @Test
    fun percentile_interpolation() {
        val vals = listOf(1.0, 3.0)
        // q=0.5 -> index = (2-1)*0.5 = 0.5 -> interp between 1 and 3 = 2
        assertEquals(2.0, percentile(vals, 0.5), 1e-9)
    }

    @Test
    fun vec3_operations() {
        val a = Vec3(1.0, 2.0, 3.0)
        val b = Vec3(4.0, 5.0, 6.0)
        assertEquals(Vec3(5.0, 7.0, 9.0), a + b)
        assertEquals(Vec3(-3.0, -3.0, -3.0), a - b)
        assertEquals(Vec3(2.0, 4.0, 6.0), a * 2.0)
        assertEquals(1.0 + 10.0 + 27.0, a.dot(b), 1e-9) // 1*4 + 2*5 + 3*6
        // cross(1,2,3) x (4,5,6) = (2*6-3*5, 3*4-1*6, 1*5-2*4) = (12-15, 12-6, 5-8)
        assertEquals(Vec3(-3.0, 6.0, -3.0), a.cross(b))
        assertEquals(sqrt(14.0), a.len(), 1e-9)
        assertEquals(Vec3(1.0 / sqrt(14.0), 2.0 / sqrt(14.0), 3.0 / sqrt(14.0)), a.unit(a), 1e-6)
    }

    @Test
    fun vec3_unit_fallback_on_zero() {
        val zero = Vec3(0.0, 0.0, 0.0)
        val fallback = Vec3(1.0, 0.0, 0.0)
        assertEquals(fallback, zero.unit(fallback))
    }

    @Test
    fun clamp_bounds() {
        assertEquals(0.0, clamp(-5.0, 0.0, 10.0))
        assertEquals(10.0, clamp(15.0, 0.0, 10.0))
        assertEquals(5.0, clamp(5.0, 0.0, 10.0))
    }

    @Test
    fun clamp_non_finite_returns_fallback() {
        // len() <= 1e-9 or non-finite triggers fallback
        val nan = Vec3(Double.NaN, Double.NaN, Double.NaN)
        val fallback = Vec3(0.0, 1.0, 0.0)
        assertEquals(fallback, nan.unit(fallback))
    }
}
