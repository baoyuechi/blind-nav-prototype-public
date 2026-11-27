package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneWitnessTest {

    private fun car(distanceM: Float, lateralM: Float, cls: Int = 2) = SpaceCandidate(
        label = "汽车",
        distanceM = distanceM,
        lateralM = lateralM,
        topHeightM = 1.5f,
        cls = cls
    )

    /** 把车喂到「确认完成」，返回那一帧的结果 */
    private fun confirm(lw: LaneWitness, c: SpaceCandidate, startMs: Long = 0L): LaneWitness.Intrusion? {
        lw.update(listOf(c), startMs)
        return lw.update(listOf(c), startMs + 1_200L)
    }

    @Test
    fun `空画面永不报`() {
        val lw = LaneWitness()
        var t = 0L
        repeat(50) {
            assertNull(lw.update(emptyList(), t))
            t += 100L
        }
        assertFalse(lw.isIntruding)
    }

    @Test
    fun `车在走廊外不报`() {
        val lw = LaneWitness()
        // 站在人行道中央时，同向车流在左侧 3 m 左右 —— 这是常态，绝不能报
        repeat(30) { i ->
            assertNull(lw.update(listOf(car(5f, -3f)), i * 100L))
        }
        assertFalse(lw.isIntruding)
    }

    @Test
    fun `单帧不算确认`() {
        val lw = LaneWitness()
        assertNull(lw.update(listOf(car(3f, 0f)), 0L))
        assertFalse(lw.isIntruding)
    }

    @Test
    fun `持续确认时间后触发且只报一次`() {
        val lw = LaneWitness()
        val first = confirm(lw, car(3f, 0f))
        assertNotNull(first)
        assertTrue(first!!.speak)
        assertEquals(3f, first.distanceM, 1e-3f)
        assertTrue(lw.isIntruding)

        // 紧接着几帧不应重复播报
        assertFalse(lw.update(listOf(car(3f, 0f)), 1_300L)!!.speak)
        assertFalse(lw.update(listOf(car(3f, 0f)), 2_000L)!!.speak)
    }

    @Test
    fun `持续处于车道内按提醒间隔再说一次`() {
        val lw = LaneWitness()
        confirm(lw, car(4f, 0.2f))
        assertFalse(lw.update(listOf(car(4f, 0.2f)), 5_000L)!!.speak)
        val again = lw.update(listOf(car(4f, 0.2f)), 1_200L + 10_000L)
        assertNotNull(again)
        assertTrue(again!!.speak)
    }

    @Test
    fun `车消失超过清除时间才退出`() {
        val lw = LaneWitness()
        confirm(lw, car(3f, 0f))
        // 1 秒没有车：还认为在车道里（抗检测抖动）
        assertNull(lw.update(emptyList(), 1_200L + 1_000L))
        assertTrue(lw.isIntruding)
        // 超过 2 秒：退出
        lw.update(emptyList(), 1_200L + 2_100L)
        assertFalse(lw.isIntruding)
    }

    @Test
    fun `退出后冷却期内重新进入不报`() {
        val lw = LaneWitness()
        confirm(lw, car(3f, 0f))
        lw.update(emptyList(), 3_400L) // 触发退出，冷却到 18_400
        assertFalse(lw.isIntruding)

        // 冷却期内又进了走廊：确认时间到了也不报
        assertNull(lw.update(listOf(car(3f, 0f)), 5_000L))
        assertNull(lw.update(listOf(car(3f, 0f)), 6_200L))
        assertFalse(lw.isIntruding)
    }

    @Test
    fun `冷却结束后重新进入可以再报`() {
        val lw = LaneWitness()
        confirm(lw, car(3f, 0f))
        lw.update(emptyList(), 3_400L)
        // 18_400 之后
        assertNull(lw.update(listOf(car(3f, 0f)), 19_000L))
        val again = lw.update(listOf(car(3f, 0f)), 20_200L)
        assertNotNull(again)
        assertTrue(again!!.speak)
    }

    @Test
    fun `自行车不算车辆`() {
        val lw = LaneWitness()
        // COCO 1 = bicycle。自行车上人行道是常态，把它当车道证据会造成大量误报
        repeat(30) { i -> assertNull(lw.update(listOf(car(3f, 0f, cls = 1)), i * 100L)) }
        assertFalse(lw.isIntruding)
    }

    @Test
    fun `摩托车与大型车辆都算`() {
        val lw1 = LaneWitness()
        assertNotNull(confirm(lw1, car(4f, 0f, cls = 3)))
        val lw2 = LaneWitness()
        assertNotNull(confirm(lw2, car(4f, 0f, cls = 7)))
    }

    @Test
    fun `太近和太远都不算`() {
        val lw = LaneWitness()
        // 1.5 m：STOP 通路已经负责，不需要两条通路同时喊
        repeat(30) { i -> assertNull(lw.update(listOf(car(1.5f, 0f)), i * 100L)) }
        // 11 m：投影误差已大，且可能是弯道对向来车
        repeat(30) { i -> assertNull(lw.update(listOf(car(11f, 0f)), i * 150L)) }
        assertFalse(lw.isIntruding)
    }

    @Test
    fun `左右两侧对称判定`() {
        val right = LaneWitness()
        val r = confirm(right, car(3f, 0.6f))
        assertNotNull(r)
        assertEquals(0.6f, r!!.lateralM, 1e-3f)
    }

    @Test
    fun `多车时取走廊内最近的`() {
        val lw = LaneWitness()
        lw.update(listOf(car(6f, 0.2f), car(3.2f, -0.4f)), 0L)
        val hit = lw.update(listOf(car(6f, 0.2f), car(3.2f, -0.4f)), 1_200L)
        assertNotNull(hit)
        assertEquals(3.2f, hit!!.distanceM, 1e-3f)
    }

    @Test
    fun `措辞把位置说在最前面`() {
        val lw = LaneWitness()
        val hit = confirm(lw, car(3f, 0f))!!
        val text = lw.textOf(hit)
        assertTrue(text, text.startsWith("注意，你已在车道上"))
        assertTrue(text, text.contains("3.0"))
    }
}
