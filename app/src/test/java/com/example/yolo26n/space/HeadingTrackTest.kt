package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * 航向跟踪：滤波、锁定、跨 ±180、失效自动解锁。
 *
 * 这组测试的价值在于**把「多少度算偏离」这件事变成可复现的数字**，
 * 否则参数只能靠真机上瞎调。
 */
class HeadingTrackTest {

    private val dtMs = 20L // 50 Hz，与 SENSOR_DELAY_GAME 一致

    /** 按 50 Hz 连续喂 yaw，返回最后一帧的时间戳（ms） */
    private fun feed(
        track: HeadingTrack,
        yaws: FloatArray,
        startMs: Long = 0L,
        horiz: Float = 1f
    ): Long {
        var t = startMs
        for (y in yaws) {
            track.push(y, horiz, t * 1_000_000L)
            t += dtMs
        }
        return t
    }

    private fun steady(value: Float, ms: Long): FloatArray =
        FloatArray((ms / dtMs).toInt()) { value }

    @Test
    fun `恒定航向经过滤波后保持稳定`() {
        val t = HeadingTrack()
        feed(t, steady(10f, 2_000))
        assertEquals(10f, t.yawDeg, 0.2f)
        assertTrue(t.valid)
        assertEquals(0f, t.yawRateDegPerSec, 1f)
    }

    @Test
    fun `一秒一次的正弦摆动被压到三分之一以下`() {
        // 步态造成的躯干摆动典型 ±5~8°，若不被滤掉会持续把 8° 当成"偏离"
        val track = HeadingTrack()
        var t = 0L
        var maxAbs = 0f
        val n = 500 // 10 s
        for (i in 0 until n) {
            val sec = i * dtMs / 1000.0
            val y = (8.0 * sin(2 * PI * 1.0 * sec)).toFloat()
            track.push(y, 1f, t * 1_000_000L)
            t += dtMs
            // 取稳态（最后 2 s）的残余幅度
            if (i > n - 100) maxAbs = maxOf(maxAbs, abs(track.yawDeg))
        }
        assertTrue("滤波后残余应 <3°（实际 $maxAbs）", maxAbs < 3f)
    }

    @Test
    fun `九十度快速转身一帧内跟上`() {
        // 超过 120°/s 视为真转弯，必须直接跟随，不能被 EMA 拖成慢动作
        val track = HeadingTrack()
        var t = feed(track, FloatArray(50) { 0f })
        t = feed(track, floatArrayOf(90f), t)
        assertEquals(90f, track.yawDeg, 2f)
    }

    @Test
    fun `锁定取一秒中位数而不是瞬时值`() {
        val track = HeadingTrack()
        val t = feed(track, steady(12f, 1_500))
        assertTrue(track.lockNow(t * 1_000_000L))
        assertNotNull(track.lockDeg)
        assertEquals(12f, track.lockDeg!!, 0.3f)
    }

    @Test
    fun `单帧尖峰不会把锁定值带跑`() {
        val track = HeadingTrack()
        var t = feed(track, steady(12f, 1_200))
        t = feed(track, floatArrayOf(45f), t)   // 一帧错觉
        t = feed(track, steady(12f, 300), t)
        assertTrue(track.lockNow(t * 1_000_000L))
        assertEquals("尖峰不该进参考", 12f, track.lockDeg!!, 1.5f)
    }

    @Test
    fun `锁定后偏差是当前航向与参考的差`() {
        val track = HeadingTrack()
        var t = feed(track, steady(0f, 1_200))
        track.lockNow(t * 1_000_000L)
        assertEquals(0f, track.errDeg()!!, 0.2f)
    }

    @Test
    fun `跨正负一百八十度时偏差不会变成三百六十度`() {
        val track = HeadingTrack()
        // 从 179° 慢慢转到 -179°（实际只转了 2°）
        val yaws = floatArrayOf(179f, 179.4f, 179.8f, -179.8f, -179.4f, -179f, -179f, -179f)
        var t = feed(track, yaws)
        t = feed(track, steady(-179f, 1_000), t)
        track.lockNow(t * 1_000_000L)
        val err = track.errDeg()
        assertNotNull(err)
        assertTrue("跨 ±180 的偏差必须是小角：$err", abs(err!!) < 3f)
    }

    @Test
    fun `正在急转时拒绝锁定`() {
        val track = HeadingTrack()
        var t = 0L
        // 250 °/s 急转 0.4 s
        var yaw = 0f
        repeat(20) {
            track.push(yaw, 1f, t * 1_000_000L)
            t += dtMs
            yaw += 5f
        }
        assertTrue("角速度必须被识别为急转：${track.yawRateDegPerSec}", abs(track.yawRateDegPerSec) > 30f)
        assertFalse("急转时不该允许锁定", track.lockNow(t * 1_000_000L))
    }

    @Test
    fun `姿态持续不可信两秒后自动解锁`() {
        val track = HeadingTrack()
        var t = feed(track, steady(0f, 1_200))
        val lockT = t * 1_000_000L
        assertTrue(track.lockNow(lockT))
        assertNotNull(track.errDeg())

        // 之后每一帧都地平线过低（低头看手机 / 手机被挡）
        repeat(150) {
            track.push(0f, 0.1f, t * 1_000_000L)
            t += dtMs
        }
        assertNull("姿态不可信超过 2 s 必须解锁，宁可不说不能乱指", track.errDeg())
        assertFalse(track.hasLock)
    }

    @Test
    fun `未锁定时偏差为空`() {
        val track = HeadingTrack()
        feed(track, steady(0f, 500))
        assertNull(track.errDeg())
        assertFalse(track.hasLock)
    }

    @Test
    fun `传感器断流后重新开始不产生假偏差`() {
        val track = HeadingTrack()
        var t = feed(track, steady(0f, 500))
        // 断流 3 s 后从 40° 恢复（例如手机被拿起重新对准）
        t += 3_000
        feed(track, steady(40f, 500), t)
        assertEquals(40f, track.yawDeg, 1f)
    }

    @Test
    fun `重置后状态清空`() {
        val track = HeadingTrack()
        val t = feed(track, steady(20f, 1_200))
        track.lockNow(t * 1_000_000L)
        track.reset()
        assertNull(track.errDeg())
        assertTrue(track.yawDeg.isNaN())
        assertFalse(track.valid)
    }
}
