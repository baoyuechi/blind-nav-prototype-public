package com.example.yolo26n.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 航向偏差 → 声音的映射规则。
 *
 * 这组测试要钉死三件事：**符号（哪边）**、**迟滞（会不会唠叨）**、**报警时序（可预测）**。
 * 三者错任何一个，真机上的表现分别是「指反方向」「一直响」「警报乱跳」。
 */
class GuidePolicyTest {

    private fun cue(err: Float?, now: Long = 0L, p: GuidePolicy = GuidePolicy()): GuideCue =
        p.update(err, now)

    @Test
    fun `偏差为零时静音`() {
        val c = cue(0f)
        assertFalse(c.active)
        assertEquals(GuideState.ON_LINE, c.state)
    }

    @Test
    fun `死区内静音`() {
        assertFalse(cue(1.5f).active)
        assertFalse(cue(-2.9f).active)
    }

    @Test
    fun `右偏时提示往左 声像为正`() {
        // 右偏（err>0）→ 应往左修正 → 引擎方位左正 → azimuthDeg > 0
        val c = cue(3.5f)
        assertTrue(c.active)
        assertTrue("右偏必须提示左侧：az=${c.azimuthDeg}", c.azimuthDeg > 0f)
        assertEquals(GuideState.VEER, c.state)
    }

    @Test
    fun `左偏时提示往右 声像为负`() {
        val c = cue(-3.5f)
        assertTrue(c.active)
        assertTrue("左偏必须提示右侧：az=${c.azimuthDeg}", c.azimuthDeg < 0f)
    }

    @Test
    fun `刚出死区时频率接近最低档`() {
        val c = cue(3.2f)
        assertEquals(1.2f, c.rateHz, 0.15f)
    }

    @Test
    fun `满偏时频率到上限且方位不越界`() {
        val c = cue(20f)
        assertEquals(8f, c.rateHz, 0.01f)
        assertEquals(55f, c.azimuthDeg, 0.5f)
    }

    @Test
    fun `偏差远大于满偏时方位不再增长`() {
        // 超过 55° 继续加方位只会逼近 HRTF 的前后混淆区，没有任何信息增益
        val c = cue(80f)
        assertEquals(55f, c.azimuthDeg, 0.5f)
        assertEquals(8f, c.rateHz, 0.01f)
    }

    @Test
    fun `频率随偏差单调不减`() {
        val p = GuidePolicy()
        var prev = 0f
        for (d in floatArrayOf(3.1f, 5f, 8f, 12f, 16f, 20f, 30f)) {
            val r = p.update(d, 0).rateHz
            assertTrue("d=$d 频率应不减：prev=$prev r=$r", r >= prev - 0.01f)
            prev = r
        }
    }

    @Test
    fun `方位随偏差单调不减`() {
        val p = GuidePolicy()
        var prev = 0f
        for (d in floatArrayOf(3.1f, 6f, 10f, 15f, 25f)) {
            val a = abs(p.update(d, 0).azimuthDeg)
            assertTrue("d=$d 方位应不减：prev=$prev a=$a", a >= prev - 0.05f)
            prev = a
        }
    }

    @Test
    fun `死区有迟滞 退出阈值低于进入阈值`() {
        val p = GuidePolicy()
        assertTrue(p.update(3.5f, 0).active)
        assertTrue("2.5° 仍应保持发声（退出阈值 2.0）", p.update(2.5f, 100).active)
        assertFalse("掉到 1.9° 才静音", p.update(1.9f, 200).active)
    }

    @Test
    fun `边界抖动不会反复开关闸门`() {
        // 2.9/3.1 以 10 Hz 交替 —— 没有迟滞时每次跨 3.0 都会开关一次，听感是"咔咔咔"
        val p = GuidePolicy()
        var toggles = 0
        var last = false
        for (i in 0 until 20) {
            val err = if (i % 2 == 0) 3.1f else 2.9f
            val a = p.update(err, i * 100L).active
            if (a != last) toggles++
            last = a
        }
        assertTrue("开关次数应 ≤1（实际 $toggles）", toggles <= 1)
    }

    @Test
    fun `偏差持续不足一秒不报警`() {
        val p = GuidePolicy()
        p.update(36f, 0)
        val c = p.update(36f, 900)
        assertEquals(GuideState.VEER, c.state)
    }

    @Test
    fun `偏差持续超过一秒进入报警`() {
        val p = GuidePolicy()
        p.update(36f, 0)
        val c = p.update(36f, 1_000)
        assertEquals(GuideState.ALARM, c.state)
    }

    @Test
    fun `报警需要连续成立 中途回落会重新计时`() {
        val p = GuidePolicy()
        p.update(36f, 0)
        p.update(10f, 500)      // 回落，取消候选
        p.update(36f, 600)      // 重新计时
        val c = p.update(36f, 1_500) // 距 600 只有 900 ms
        assertEquals(GuideState.VEER, c.state)
    }

    @Test
    fun `报警有退出迟滞`() {
        val p = GuidePolicy()
        p.update(36f, 0)
        p.update(36f, 1_000)
        assertEquals(GuideState.ALARM, p.update(26f, 1_200).state)
        assertEquals(GuideState.VEER, p.update(24f, 1_400).state)
    }

    @Test
    fun `报警节奏是 500 毫秒响 250 毫秒停`() {
        val p = GuidePolicy()
        p.update(36f, 0)
        p.update(36f, 1_000)          // 进入报警，t0=1000
        assertTrue("阶段 0 应在响", p.update(36f, 1_000).active)
        assertTrue("400 ms 仍应在响", p.update(36f, 1_400).active)
        assertFalse("600 ms 应静默", p.update(36f, 1_600).active)
        assertTrue("800 ms 应重新响", p.update(36f, 1_800).active)
    }

    @Test
    fun `没有参考航向时静音并回到待锁`() {
        val p = GuidePolicy()
        p.update(10f, 0)
        val c = p.update(null, 100)
        assertFalse(c.active)
        assertEquals(GuideState.WAITING_LOCK, c.state)
    }

    @Test
    fun `NaN 输入不会当成有效偏差`() {
        val c = cue(Float.NaN)
        assertFalse(c.active)
        assertEquals(GuideState.WAITING_LOCK, c.state)
    }

    @Test
    fun `增益恒定 不随偏差变化`() {
        val p = GuidePolicy()
        val a = p.update(4f, 0).gain
        val b = p.update(18f, 100).gain
        assertEquals("响度不承载语义，否则会和障碍 STOP 混淆", a, b, 0.001f)
    }

    @Test
    fun `重置后不再延续之前的报警状态`() {
        val p = GuidePolicy()
        p.update(36f, 0)
        p.update(36f, 1_000)
        assertEquals(GuideState.ALARM, p.state)
        p.reset()
        val c = p.update(1f, 2_000)
        assertFalse("重置后偏差在死区内必须静音", c.active)
        assertEquals(GuideState.ON_LINE, c.state)
    }
}
