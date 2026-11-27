package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 四元数 → 航向的符号与边界。
 *
 * 为什么这组测试必须存在：航向的**镜像错误不会崩、不会报错**，只会在真机上
 * 让「往左修」说成「往右修」——和 2026-11-01 抓到的 pitch 176° 反号是同一类失效。
 * 只有独立构造旋转矩阵再反解，才能证明 q→yaw 这一路没写反。
 */
class HeadingTest {

    /**
     * 构造「光轴朝 (yaw, pitch) 方向、绕光轴滚转 roll」的姿态矩阵，再转成四元数。
     *
     * 与 `HeadingMath` 走的是**相反方向**（矩阵→四元数 vs 四元数→角度），
     * 所以两者对上才算真的对。
     *
     * 世界系 ENU：X 东、Y 北、Z 上；光轴是设备的 −Z。
     */
    private fun quatOf(yawDeg: Float, pitchDeg: Float, rollDeg: Float = 0f): FloatArray {
        val y = Math.toRadians(yawDeg.toDouble())
        val p = Math.toRadians(pitchDeg.toDouble())
        val rl = Math.toRadians(rollDeg.toDouble())

        // forward（光轴）与 up，均无 roll
        val f = doubleArrayOf(cos(p) * sin(y), cos(p) * cos(y), -sin(p))
        val u0 = doubleArrayOf(sin(p) * sin(y), sin(p) * cos(y), cos(p))
        val r0 = doubleArrayOf(f[1] * u0[2] - f[2] * u0[1], f[2] * u0[0] - f[0] * u0[2], f[0] * u0[1] - f[1] * u0[0])

        // 绕光轴滚转：r' = r·cosρ + (f×r)·sinρ，f×r = −u
        val r = DoubleArray(3) { r0[it] * cos(rl) - u0[it] * sin(rl) }
        val u = DoubleArray(3) { u0[it] * cos(rl) + r0[it] * sin(rl) }

        // 列：设备 X→r、Y→u、Z→−f
        val m = arrayOf(
            doubleArrayOf(r[0], u[0], -f[0]),
            doubleArrayOf(r[1], u[1], -f[1]),
            doubleArrayOf(r[2], u[2], -f[2])
        )
        return matrixToQuat(m)
    }

    private fun matrixToQuat(m: Array<DoubleArray>): FloatArray {
        val tr = m[0][0] + m[1][1] + m[2][2]
        val x: Double
        val y: Double
        val z: Double
        val w: Double
        if (tr > 0) {
            val s = sqrt(tr + 1.0) * 2
            w = 0.25 * s
            x = (m[2][1] - m[1][2]) / s
            y = (m[0][2] - m[2][0]) / s
            z = (m[1][0] - m[0][1]) / s
        } else if (m[0][0] > m[1][1] && m[0][0] > m[2][2]) {
            val s = sqrt(1.0 + m[0][0] - m[1][1] - m[2][2]) * 2
            w = (m[2][1] - m[1][2]) / s
            x = 0.25 * s
            y = (m[0][1] + m[1][0]) / s
            z = (m[0][2] + m[2][0]) / s
        } else if (m[1][1] > m[2][2]) {
            val s = sqrt(1.0 + m[1][1] - m[0][0] - m[2][2]) * 2
            w = (m[0][2] - m[2][0]) / s
            x = (m[0][1] + m[1][0]) / s
            y = 0.25 * s
            z = (m[1][2] + m[2][1]) / s
        } else {
            val s = sqrt(1.0 + m[2][2] - m[0][0] - m[1][1]) * 2
            w = (m[1][0] - m[0][1]) / s
            x = (m[0][2] + m[2][0]) / s
            y = (m[1][2] + m[2][1]) / s
            z = 0.25 * s
        }
        return floatArrayOf(x.toFloat(), y.toFloat(), z.toFloat(), w.toFloat())
    }

    private fun heading(yaw: Float, pitch: Float = 0f, roll: Float = 0f): HeadingMath.Heading {
        val q = quatOf(yaw, pitch, roll)
        // Android 的 values 顺序是 (x, y, z, w)
        val h = HeadingMath.fromQuaternion(q[0], q[1], q[2], q[3])
        assertNotNull("四元数不应退化：yaw=$yaw pitch=$pitch", h)
        return h!!
    }

    @Test
    fun `水平朝北时航向为零`() {
        assertEquals(0f, heading(0f).yawDeg, 0.05f)
    }

    @Test
    fun `向右转九十度航向为正九十`() {
        // 顺时针（向右）为正 —— 这是整个功能唯一会「静默镜像」的地方
        assertEquals(90f, heading(90f).yawDeg, 0.05f)
    }

    @Test
    fun `向左转九十度航向为负九十`() {
        assertEquals(-90f, heading(-90f).yawDeg, 0.05f)
    }

    @Test
    fun `绕光轴滚转不改变航向`() {
        // 胸挂随呼吸/步态滚 ±5°，若航向跟着变，veering 就永远在误报
        val base = heading(30f, 20f, 0f).yawDeg
        for (roll in floatArrayOf(-20f, -5f, 5f, 20f, 45f)) {
            val h = heading(30f, 20f, roll)
            assertEquals("roll=$roll 时航向必须不变", base, h.yawDeg, 0.1f)
        }
    }

    @Test
    fun `俯仰不引入航向偏差`() {
        val flat = heading(42f, 0f).yawDeg
        val tilted = heading(42f, 40f).yawDeg
        assertEquals(flat, tilted, 0.2f)
    }

    @Test
    fun `俯仰四十五度时水平投影约为余弦`() {
        val h = heading(0f, 45f)
        assertEquals(0.7071f, h.horizNorm, 0.01f)
        assertTrue("45° 仍应可用", h.valid)
    }

    @Test
    fun `俯仰超过六十度判定无效`() {
        val h = heading(0f, 75f)
        assertFalse("pitch=75° 时航向噪声被放大 3.9 倍，必须判无效", h.valid)
    }

    @Test
    fun `平放桌面时光轴朝下判定无效`() {
        val h = heading(0f, 89.9f)
        assertFalse(h.valid)
        assertTrue("水平投影必须接近 0：${h.horizNorm}", h.horizNorm < 0.05f)
    }

    @Test
    fun `四元数未归一化不改变结果`() {
        val q = quatOf(25f, 15f)
        val scaled = FloatArray(4) { q[it] * 1.003f }
        val a = HeadingMath.fromQuaternion(q[0], q[1], q[2], q[3])!!
        val b = HeadingMath.fromQuaternion(scaled[0], scaled[1], scaled[2], scaled[3])!!
        assertEquals(a.yawDeg, b.yawDeg, 0.05f)
    }

    @Test
    fun `全零四元数返回空`() {
        assertNull(HeadingMath.fromQuaternion(0f, 0f, 0f, 0f))
    }

    @Test
    fun `跨越正负一百八十度时最短弧正确`() {
        assertEquals(2f, HeadingMath.deltaDeg(179f, -179f), 0.01f)
        assertEquals(-2f, HeadingMath.deltaDeg(-179f, 179f), 0.01f)
    }

    @Test
    fun `wrap180 把外角折回区间`() {
        assertEquals(-170f, HeadingMath.wrap180(190f), 0.01f)
        assertEquals(170f, HeadingMath.wrap180(-190f), 0.01f)
        assertEquals(0f, HeadingMath.wrap180(360f), 0.01f)
        assertTrue(HeadingMath.wrap180(180f) < 180f)
    }

    @Test
    fun `航向接近正负一百八十时仍然连续`() {
        val a = heading(179.5f).yawDeg
        val b = heading(-179.5f).yawDeg
        assertEquals("180° 附近必须仍然连续", 1f, HeadingMath.deltaDeg(a, b), 0.2f)
    }
}
