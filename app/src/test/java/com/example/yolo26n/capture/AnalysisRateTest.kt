package com.example.yolo26n.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisRateTest {

    /** 采集帧率 15 fps 的真实帧间隔（ns） */
    private val frameNs = 66_666_666L

    private fun feed(rate: AnalysisRate, motion: Float, frames: Int, startNs: Long = 0L): Int {
        var emitted = 0
        for (i in 0 until frames) {
            if (rate.onFrame(startNs + i * frameNs, motion)) emitted++
        }
        return emitted
    }

    @Test
    fun `首帧立即放行`() {
        val rate = AnalysisRate()
        assertTrue(rate.onFrame(0L, 0f))
    }

    @Test
    fun `静止时停在下限`() {
        val rate = AnalysisRate()
        feed(rate, 0f, 100)
        assertEquals(6f, rate.fps, 1e-3f)
    }

    @Test
    fun `满运动量顶到上限`() {
        val rate = AnalysisRate()
        feed(rate, 1f, 100)
        assertEquals(12f, rate.fps, 1e-3f)
    }

    @Test
    fun `运动量越大帧率越高且单调`() {
        var last = 0f
        var m = 0f
        while (m <= 1.0001f) {
            val rate = AnalysisRate()
            rate.onFrame(0L, m) // 首帧直接采用，不经过平滑
            assertTrue("m=$m fps=${rate.fps}", rate.fps >= last - 1e-3f)
            last = rate.fps
            m += 0.1f
        }
        assertEquals(12f, last, 1e-2f)
    }

    @Test
    fun `目标帧率不超过采集帧率`() {
        // 采集只有 8 fps 时，要 12 是没有意义的
        val rate = AnalysisRate(capFps = 8f)
        feed(rate, 1f, 100)
        assertEquals(8f, rate.fps, 1e-3f)
    }

    @Test
    fun `平均帧率等于目标值`() {
        // 目标 6 * 2^0.5 ≈ 8.485 fps，20 秒应当产出约 170 帧
        val rate = AnalysisRate()
        val frames = 300 // 20 s @ 15 fps
        val emitted = feed(rate, 0.5f, frames)
        val expected = rate.fps * (frames * frameNs) / 1e9f
        assertEquals(expected, emitted.toFloat(), 2f)
    }

    @Test
    fun `瞬时帧率只能是采集帧率的整数分之一`() {
        val rate = AnalysisRate()
        feed(rate, 0.7f, 5)
        var prevEmit = 0
        var emittedGaps = ArrayList<Int>()
        for (i in 5 until 105) {
            val on = rate.onFrame(i * frameNs, 0.7f)
            if (on) {
                if (prevEmit > 0) emittedGaps.add(i - prevEmit)
                prevEmit = i
            }
        }
        // 相邻出帧间隔应当只出现 1 或 2 个采集周期（15/n 的体现），不会是 1.7 这种
        assertTrue(emittedGaps.toString(), emittedGaps.all { it == 1 || it == 2 })
    }

    @Test
    fun `运动量突变时平滑上升而不是一步到位`() {
        val rate = AnalysisRate()
        rate.onFrame(0L, 0f)
        assertEquals(6f, rate.fps, 1e-3f)
        rate.onFrame(frameNs, 1f) // 一帧之内从 0 跳到 1
        assertTrue("fps=${rate.fps}", rate.fps > 6f)
        assertTrue("fps=${rate.fps}", rate.fps < 7f)
    }

    @Test
    fun `长空档后只补一帧且不连发`() {
        val rate = AnalysisRate()
        assertTrue(rate.onFrame(0L, 0f))
        // 断流 10 秒
        assertTrue("恢复后第一帧应当放行", rate.onFrame(10_000_000_000L, 0f))
        assertFalse("不应连发", rate.onFrame(10_000_000_000L + frameNs, 0f))
    }

    @Test
    fun `运动量越界与 NaN 被钳住`() {
        val rate = AnalysisRate()
        feed(rate, 5f, 50)
        assertEquals(12f, rate.fps, 1e-3f)

        val rate2 = AnalysisRate()
        feed(rate2, Float.NaN, 50)
        assertEquals(6f, rate2.fps, 1e-3f)

        val rate3 = AnalysisRate()
        feed(rate3, -3f, 50)
        assertEquals(6f, rate3.fps, 1e-3f)
    }

    @Test
    fun `reset 后回到下限并重新立即放行`() {
        val rate = AnalysisRate()
        feed(rate, 1f, 50)
        rate.reset()
        assertEquals(6f, rate.fps, 1e-3f)
        assertTrue(rate.onFrame(0L, 0f))
    }

    @Test
    fun `运动量下限以下是零`() {
        assertEquals(0f, AnalysisRate.motionLevel(0f, 0f), 1e-4f)
        assertEquals(0f, AnalysisRate.motionLevel(AnalysisRate.GAIT_LOW, 0f), 1e-4f)
    }

    @Test
    fun `步态强度单调映射到运动量`() {
        val a = AnalysisRate.motionLevel(0.6f, 0f)
        val b = AnalysisRate.motionLevel(1.0f, 0f)
        val c = AnalysisRate.motionLevel(AnalysisRate.GAIT_HIGH, 0f)
        assertTrue(a < b && b < c)
        assertEquals(1f, c, 1e-4f)
    }

    @Test
    fun `转身也能提高运动量`() {
        assertEquals(0.5f, AnalysisRate.motionLevel(0f, 22.5f), 1e-3f)
        assertEquals(1f, AnalysisRate.motionLevel(0f, 90f), 1e-3f)
        // 负角速度同样有效（向左转）
        assertEquals(0.5f, AnalysisRate.motionLevel(0f, -22.5f), 1e-3f)
    }

    @Test
    fun `两者取较大者而不是相加`() {
        // 边快走边转头不该直接顶满，否则失去分辨力
        val v = AnalysisRate.motionLevel(1.0f, 40f)
        assertEquals(maxOf(0.583f, 0.889f), v, 0.02f)
        assertTrue(v < 1f)
    }
}
