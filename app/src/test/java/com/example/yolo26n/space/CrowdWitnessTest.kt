package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrowdWitnessTest {

    private fun person(lateralM: Float, distanceM: Float = 5f, cls: Int = 0) = SpaceCandidate(
        label = "有人",
        distanceM = distanceM,
        lateralM = lateralM,
        topHeightM = 1.7f,
        cls = cls
    )

    /** 一群横排在同一个横向位置附近的人 */
    private fun band(center: Float, n: Int = 4, distanceM: Float = 5f): List<SpaceCandidate> =
        List(n) { person(center + (it - n / 2) * 0.05f, distanceM) }

    private fun confirm(w: CrowdWitness, people: List<SpaceCandidate>, startMs: Long = 0L): CrowdWitness.Flow? {
        w.update(people, startMs)
        return w.update(people, startMs + 1_500L)
    }

    @Test
    fun `空人行道不给结论`() {
        val w = CrowdWitness()
        var t = 0L
        repeat(30) {
            assertNull(w.update(emptyList(), t))
            t += 100L
        }
        assertEquals(CrowdWitness.Density.SPARSE, w.density)
    }

    @Test
    fun `不足三个人不构成带`() {
        val w = CrowdWitness()
        repeat(30) { i ->
            assertNull(w.update(band(2.0f, n = 2), i * 100L))
        }
        assertEquals(CrowdWitness.Density.SPARSE, w.density)
    }

    @Test
    fun `人群就在你的线上时保持沉默`() {
        val w = CrowdWitness()
        repeat(30) { i ->
            assertNull(w.update(band(0.0f), i * 100L))
        }
    }

    @Test
    fun `离死区一步之内不报`() {
        val w = CrowdWitness()
        // 带中心离你 0.4 m，比死区 0.6 m 小
        repeat(30) { i ->
            assertNull(w.update(band(0.4f), i * 100L))
        }
    }

    @Test
    fun `单帧偏离不报`() {
        val w = CrowdWitness()
        assertNull(w.update(band(2.0f), 0L))
    }

    @Test
    fun `持续偏出才报一次`() {
        val w = CrowdWitness()
        val f = confirm(w, band(2.0f))
        assertNotNull(f)
        assertTrue(f!!.speak)
        assertEquals(-2.0f, f.offsetM, 0.15f)
        // 紧接着不重复
        assertFalse(w.update(band(2.0f), 1_600L)!!.speak)
        assertFalse(w.update(band(2.0f), 2_000L)!!.speak)
    }

    @Test
    fun `持续带外按间隔提醒`() {
        val w = CrowdWitness()
        confirm(w, band(2.0f))
        assertFalse(w.update(band(2.0f), 5_000L)!!.speak)
        assertTrue(w.update(band(2.0f), 1_500L + 10_000L)!!.speak)
    }

    @Test
    fun `人群散开时不把散点当走廊`() {
        val w = CrowdWitness()
        // 广场/排队：横向从 -3 到 +5 散开，离散度过大
        val scattered = listOf(-3f, -1f, 1f, 3f, 5f).map { person(it) }
        repeat(40) { i ->
            assertNull(w.update(scattered, i * 100L))
        }
    }

    @Test
    fun `离群个体拉不动中位数`() {
        val w = CrowdWitness()
        val people = listOf(person(0.3f), person(0.3f), person(0.3f), person(5.0f))
        repeat(40) { i ->
            assertNull("centre 不应被 5 m 外的那个人拖走", w.update(people, i * 100L))
        }
    }

    @Test
    fun `太近的行人只是要避让的对象`() {
        val w = CrowdWitness()
        val close = List(4) { person(2.0f, distanceM = 1.2f) }
        repeat(30) { i ->
            assertNull(w.update(close, i * 100L))
        }
        assertEquals(CrowdWitness.Density.SPARSE, w.density)
    }

    @Test
    fun `太远的行人不参与`() {
        val w = CrowdWitness()
        val far = List(4) { person(2.0f, distanceM = 14f) }
        repeat(30) { i -> assertNull(w.update(far, i * 100L)) }
    }

    @Test
    fun `只认行人`() {
        val w = CrowdWitness()
        val cars = List(5) { person(2.0f, cls = 2) }
        repeat(30) { i -> assertNull(w.update(cars, i * 100L)) }
    }

    @Test
    fun `回到死区内解除`() {
        val w = CrowdWitness()
        confirm(w, band(2.0f))
        // 0.5 m：仍大于退出阈值 0.45，保持
        assertNotNull(w.update(band(0.5f), 2_000L))
        // 0.4 m：解除
        assertNull(w.update(band(0.4f), 2_100L))
    }

    @Test
    fun `人群消失后退出并进入冷却`() {
        val w = CrowdWitness()
        confirm(w, band(2.0f))
        w.update(emptyList(), 2_000L)     // 还不到 2.5 s，仍在场
        w.update(emptyList(), 4_200L)     // 超过 clearMs
        // 冷却期内又重新出现：确认时间到了也不报
        assertNull(w.update(band(2.0f), 6_000L))
        assertNull(w.update(band(2.0f), 7_500L))
    }

    @Test
    fun `冷却结束后可以再报`() {
        val w = CrowdWitness()
        confirm(w, band(2.0f))
        w.update(emptyList(), 4_200L)     // 冷却到 24_200
        assertNull(w.update(band(2.0f), 25_000L))
        val f = w.update(band(2.0f), 26_500L)
        assertNotNull(f)
        assertTrue(f!!.speak)
    }

    @Test
    fun `人多时标为密集`() {
        val w = CrowdWitness()
        val crowd = List(7) { person(0.0f + it * 0.1f) }
        w.update(crowd, 0L)
        assertEquals(CrowdWitness.Density.CROWD, w.density)
    }

    @Test
    fun `措辞把参照物说清楚`() {
        val w = CrowdWitness()
        val f = confirm(w, band(2.0f))!!
        val text = w.textOf(f)
        // 人在你右侧 → 你在人群左侧 → 该往右靠
        assertTrue(text, text.contains("右侧"))
        assertTrue(text, text.contains("2.0"))
    }

    @Test
    fun `reset 清空状态`() {
        val w = CrowdWitness()
        confirm(w, band(2.0f))
        w.reset()
        assertNull(w.update(band(2.0f), 2_000L))
        assertEquals(CrowdWitness.Density.FLOW, w.density)
    }
}
