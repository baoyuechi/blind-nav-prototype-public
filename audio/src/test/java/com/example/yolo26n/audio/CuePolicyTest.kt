package com.example.yolo26n.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CuePolicy 的纯 JVM 测试。
 *
 * 与 `space/` 的 45 条测试分开：那边锁的是"判决"，这边锁的是"怎么说方位与紧迫度"。
 * 这里所有期望值都能用纸笔算出来（几何 + 速率表），不需要真机。
 */
class CuePolicyTest {

    private fun focus(
        level: CueLevel = CueLevel.STOP,
        distanceM: Float = 2.0f,
        safeDistanceM: Float = 2.0f,
        lateralM: Float = 0f,
        topHeightM: Float = 1.0f,
        mountHeightM: Float = 1.35f,
        precise: Boolean = true,
        atMs: Long = 0
    ) = SpatialFocus(
        level, distanceM, safeDistanceM, lateralM, topHeightM, mountHeightM, precise, atMs
    )

    // ---------------- 方位换算 ----------------

    @Test
    fun `正前方目标的方位角是零`() {
        val p = CuePolicy()
        val c = p.update(focus(lateralM = 0f), 0)
        assertEquals(0f, c.azimuthDeg, 0.01f)
    }

    @Test
    fun `右侧目标方位为负_与引擎逆时针为正的约定一致`() {
        // 右 0.7 m、前 2 m → atan2(-0.7, 2) = -19.29°
        val p = CuePolicy()
        val c = p.update(focus(lateralM = 0.7f, distanceM = 2.0f), 0)
        assertEquals(-19.29f, c.azimuthDeg, 0.1f)
    }

    @Test
    fun `左侧目标方位为正`() {
        val p = CuePolicy()
        val c = p.update(focus(lateralM = -0.7f, distanceM = 2.0f), 0)
        assertEquals(19.29f, c.azimuthDeg, 0.1f)
    }

    @Test
    fun `方位角被钳在正负七十五度`() {
        val p = CuePolicy()
        // 横向 3 m、前 0.5 m → 真实 atan ≈ 80.5°，应被钳到 75°
        val c = p.update(focus(lateralM = -3.0f, distanceM = 0.5f), 0)
        assertEquals(75f, c.azimuthDeg, 0.01f)
    }

    // ---------------- 仰角 ----------------

    @Test
    fun `仰角被钳在正负二十度`() {
        // 顶边 0.9 m、相机 1.35 m、距离 1 m → atan2(-0.45, 1) = -24.2°，应钳到 -20
        val p = CuePolicy()
        val c = p.update(focus(distanceM = 1.0f, safeDistanceM = 1.0f, topHeightM = 0.9f), 0)
        assertEquals(-20f, c.elevationDeg, 0.01f)
    }

    @Test
    fun `底边悬空时仰角钳得更紧`() {
        // safeDistance 明显小于 distance → 判定为悬空 → 钳 ±10°
        val p = CuePolicy()
        val c = p.update(
            focus(distanceM = 2.0f, safeDistanceM = 1.0f, topHeightM = 0.9f), 0
        )
        assertEquals(-10f, c.elevationDeg, 0.01f)
    }

    // ---------------- 速率表（紧迫度的唯一载体）----------------

    @Test
    fun `STOP 档的三个标定点`() {
        val p = CuePolicy()
        // 椅子：safeDistance = 0.667 × 摆放距离
        assertEquals(7.21f, p.rateFor(CueLevel.STOP, 0.67f), 0.02f)
        assertEquals(5.84f, p.rateFor(CueLevel.STOP, 1.33f), 0.02f)
        assertEquals(4.39f, p.rateFor(CueLevel.STOP, 1.87f), 0.02f)
    }

    @Test
    fun `STOP 档两端被钳住`() {
        val p = CuePolicy()
        assertEquals(8.0f, p.rateFor(CueLevel.STOP, 0.10f), 0.001f)
        assertEquals(4.0f, p.rateFor(CueLevel.STOP, 5.00f), 0.001f)
    }

    @Test
    fun `CAUTION 档的上限必须低于 STOP 档的下限`() {
        val p = CuePolicy()
        val cautionMax = p.rateFor(CueLevel.CAUTION, 0.00f)
        val stopMin = p.rateFor(CueLevel.STOP, 99.0f)
        assertTrue(
            "升档必须是听觉上的频率跳升：cautionMax=$cautionMax stopMin=$stopMin",
            stopMin > cautionMax
        )
    }

    @Test
    fun `INFO 档固定一赫兹`() {
        val p = CuePolicy()
        assertEquals(1.0f, p.rateFor(CueLevel.INFO, 1.0f), 0.001f)
        assertEquals(1.0f, p.rateFor(CueLevel.INFO, 9.0f), 0.001f)
    }

    @Test
    fun `STOP 用保守下界而 CAUTION 用接地估算`() {
        // 同一帧：distance 3.0（CAUTION），safe 1.5
        val p = CuePolicy()
        val stop = p.update(
            focus(level = CueLevel.STOP, distanceM = 3.0f, safeDistanceM = 1.5f), 0
        )
        // STOP 的 d_cue = 1.5 → 落在 1.50 点，速率 5.5
        assertEquals(5.5f, stop.rateHz, 0.02f)
    }

    // ---------------- 状态机 ----------------

    @Test
    fun `INFO 默认不出声`() {
        val p = CuePolicy()
        val c = p.update(focus(level = CueLevel.INFO), 0)
        assertFalse(c.active)
    }

    @Test
    fun `打开 tickInfo 后 INFO 也出声`() {
        val p = CuePolicy(CuePolicy.Config(tickInfo = true))
        val c = p.update(focus(level = CueLevel.INFO), 0)
        assertTrue(c.active)
        assertEquals(1.0f, c.rateHz, 0.001f)
    }

    @Test
    fun `单帧丢失时沿用上一份参数继续响`() {
        val p = CuePolicy()
        val on = p.update(focus(lateralM = 0.7f), 0)
        assertTrue(on.active)
        // 170 ms 后这一帧没检测到目标（6 fps 常见抖动）
        val held = p.update(null, 170)
        assertTrue("丢一帧不该断音", held.active)
        assertEquals(on.azimuthDeg, held.azimuthDeg, 0.001f)
    }

    @Test
    fun `连续丢帧超过 hold 窗口才熄火`() {
        val p = CuePolicy()
        p.update(focus(), 0)
        assertTrue(p.update(null, 170).active)
        // 超过 400 ms
        assertFalse(p.update(null, 600).active)
    }

    @Test
    fun `语音沉默不影响 tick 继续`() {
        // 这条锁的是"tick 不看 Announcement"：只要 focus 还在，就持续响
        val p = CuePolicy()
        var now = 0L
        repeat(5) {
            val c = p.update(focus(), now)
            assertTrue("第 $it 帧应持续出声", c.active)
            now += 170
        }
    }

    @Test
    fun `左右换边时不做平滑_立刻反映`() {
        val p = CuePolicy()
        p.update(focus(lateralM = 0.7f, distanceM = 2.0f), 0)
        // 换到另一侧，角度变化超过 45°，应直接跳到新值而不是慢慢滑
        val c = p.update(focus(lateralM = -0.7f, distanceM = 2.0f), 170)
        assertEquals(19.29f, c.azimuthDeg, 0.1f)
    }

    @Test
    fun `小于跳变阈值的方位变化会被平滑`() {
        val p = CuePolicy()
        p.update(focus(lateralM = 0.7f, distanceM = 2.0f), 0)   // -19.29
        val c = p.update(focus(lateralM = 0.8f, distanceM = 2.0f), 170) // -21.8
        // 平滑后应落在两者之间，而不是直接取新值
        assertTrue(
            "平滑后应在 -21.8 与 -19.29 之间，实际 ${c.azimuthDeg}",
            c.azimuthDeg <= -19.29f && c.azimuthDeg >= -21.8f
        )
    }
}
