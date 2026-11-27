package com.example.yolo26n.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 障碍 / 引导的通道仲裁。
 *
 * 核心不变量：**障碍永远优先**。这不是偏好问题——障碍通道是 11/28 演示依赖、
 * 18 条单测锁着行为的主线；新通道在任何时刻都不能让障碍 cue 被推迟。
 */
class CueArbiterTest {

    private fun guide(now: Long = 0L) =
        GuideCue(active = true, azimuthDeg = 20f, rateHz = 3f, gain = 0.28f, state = GuideState.VEER, atMs = now)

    @Test
    fun `障碍在响时引导必须让路`() {
        val a = CueArbiter()
        a.onObstacle(true, 1_000)
        assertFalse(a.allowGuide(guide(), 1_000))
        assertEquals(CueArbiter.Owner.OBSTACLE, a.owner)
    }

    @Test
    fun `障碍熄火后四百毫秒内仍归障碍`() {
        val a = CueArbiter()
        a.onObstacle(true, 0)
        a.onObstacle(false, 100)
        assertFalse("399 ms 时不该放行", a.allowGuide(guide(), 399))
        assertTrue("401 ms 时放行", a.allowGuide(guide(), 401))
    }

    @Test
    fun `引导占用期间障碍出现会重新抢占`() {
        val a = CueArbiter()
        assertTrue(a.allowGuide(guide(), 1_000))
        a.onObstacle(true, 1_050)
        assertEquals(CueArbiter.Owner.OBSTACLE, a.owner)
        assertFalse(a.allowGuide(guide(), 1_060))
    }

    @Test
    fun `引导超过有效期判为过期`() {
        val a = CueArbiter()
        assertTrue(a.allowGuide(guide(), 1_000))
        assertFalse("250 ms 内不算过期", a.guideStale(1_200))
        assertTrue("251 ms 后必须过期，否则会一直响着过期方向", a.guideStale(1_251))
    }

    @Test
    fun `空 cue 不放行`() {
        val a = CueArbiter()
        assertFalse(a.allowGuide(null, 0))
    }

    @Test
    fun `从未有过障碍时引导立即可用`() {
        // 这条防的是 Long.MIN_VALUE 相位溢出：`now - MIN_VALUE` 变负数会让引导永远被拒
        val a = CueArbiter()
        assertTrue(a.allowGuide(guide(), 0))
        assertTrue(a.allowGuide(guide(), 60_000))
    }

    @Test
    fun `重置后回到初始状态`() {
        val a = CueArbiter()
        a.onObstacle(true, 0)
        a.reset()
        assertEquals(CueArbiter.Owner.NONE, a.owner)
        assertTrue(a.allowGuide(guide(), 1))
    }
}
