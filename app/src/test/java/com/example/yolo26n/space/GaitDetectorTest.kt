package com.example.yolo26n.space

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * 步态检测只回答「在不在走」，用于报警去抖与日志分段。
 * 判据必须是可复现的数字，否则「站着别报警」这条只能靠现场感觉。
 */
class GaitDetectorTest {

    private val dtMs = 20L

    @Test
    fun `静止时判定为未行走`() {
        val g = GaitDetector()
        var t = 0L
        repeat(150) {
            g.push(0f, 0f, 9.81f, t * 1_000_000L)
            t += dtMs
        }
        assertFalse(g.walking)
        assertTrue("静止时标准差应接近 0：${g.accelStd}", g.accelStd < 0.05f)
    }

    @Test
    fun `周期性加速度判定为行走`() {
        val g = GaitDetector()
        var t = 0L
        repeat(300) { i ->
            val sec = i * dtMs / 1000.0
            val az = (9.81 + 1.2 * sin(2 * PI * 1.8 * sec)).toFloat()
            g.push(0f, 0f, az, t * 1_000_000L)
            t += dtMs
        }
        assertTrue("1.8 Hz 步频应被识别（std=${g.accelStd}）", g.walking)
    }

    @Test
    fun `样本不足时不算行走`() {
        val g = GaitDetector()
        repeat(5) { i -> g.push(0f, 0f, 9.81f + i, i * 20L * 1_000_000L) }
        assertFalse(g.walking)
    }

    @Test
    fun `停止走动后回到未行走状态`() {
        val g = GaitDetector()
        var t = 0L
        repeat(300) { i ->
            val sec = i * dtMs / 1000.0
            g.push(0f, 0f, (9.81 + 1.2 * sin(2 * PI * 1.8 * sec)).toFloat(), t * 1_000_000L)
            t += dtMs
        }
        assertTrue(g.walking)
        // 站着不动 3 s（窗口 2 s），应回落
        repeat(150) {
            g.push(0f, 0f, 9.81f, t * 1_000_000L)
            t += dtMs
        }
        assertFalse("停下 3 s 后应判为未行走（std=${g.accelStd}）", g.walking)
    }

    @Test
    fun `重置后清空状态`() {
        val g = GaitDetector()
        var t = 0L
        repeat(300) { i ->
            val sec = i * dtMs / 1000.0
            g.push(0f, 0f, (9.81 + 1.2 * sin(2 * PI * 1.8 * sec)).toFloat(), t * 1_000_000L)
            t += dtMs
        }
        g.reset()
        assertFalse(g.walking)
        assertTrue(g.accelStd == 0f)
    }
}
