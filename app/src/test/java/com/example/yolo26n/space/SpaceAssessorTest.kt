package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 判决与沉默策略的单测。
 *
 * 这里测的不是"准不准"，而是**该说的时候一定说、不该说的时候一定不说**——
 * 因为 README 9.7 的两条验收原则是相反的：漏报是事故，而报警疲劳会导致弃用。
 * 两者都不是靠调参能事后修补的，只能在逻辑层钉死。
 */
class SpaceAssessorTest {

    private fun cand(
        dist: Float = 1.2f,
        lat: Float = 0.1f,
        top: Float = 1.0f,
        safe: Float = -1f,
        label: String = "障碍物"
    ) = SpaceCandidate(
        label = label,
        distanceM = dist,
        lateralM = lat,
        topHeightM = top,
        safeDistanceM = if (safe < 0f) dist else safe
    )

    @Test
    fun `路径内两米内判为停止`() {
        val a = SpaceAssessor()
        val r = a.assess(listOf(cand(dist = 1.2f, lat = 0.1f)), nowMs = 1_000)
        assertNotNull("应该报", r)
        assertEquals(Severity.STOP, r!!.severity)
        assertTrue("句首必须是档位词，盲人靠前两个字决定停不停：${r.text}", r.text.startsWith("停"))
        assertTrue("应给出米数：${r.text}", r.text.contains("1.2"))
        assertTrue("应带称呼：${r.text}", r.text.contains("障碍物"))
    }

    @Test
    fun `路径内三米判为注意 不给米数`() {
        val a = SpaceAssessor()
        val r = a.assess(listOf(cand(dist = 3.0f)), nowMs = 1_000)!!
        assertEquals(Severity.CAUTION, r.severity)
        assertTrue("3 m 处误差已超 10 cm，不该报精确数字：${r.text}", !r.text.contains("3.0"))
        assertTrue(r.text.contains("三米内"))
    }

    @Test
    fun `路径外近距离只报位置不报停止`() {
        val a = SpaceAssessor()
        val r = a.assess(listOf(cand(dist = 1.5f, lat = 0.9f)), nowMs = 1_000)!!
        assertEquals(Severity.INFO, r.severity)
        assertTrue("应指明左右：${r.text}", r.text.contains("右侧"))
    }

    @Test
    fun `地面纹理不算障碍`() {
        val a = SpaceAssessor()
        // 顶边离地 3 cm = 画在路面上的标线的典型反投影结果
        assertNull("斑马线/阴影不该报", a.assess(listOf(cand(top = 0.03f)), nowMs = 1_000))
    }

    @Test
    fun `路缘石级别的高度仍然要报`() {
        val a = SpaceAssessor()
        // 标准路缘石 0.12 m：阈值若取 0.15 会把它滤掉，踏空正是最危险的情况
        val r = a.assess(listOf(cand(dist = 0.9f, top = 0.12f)), nowMs = 1_000)
        assertNotNull("12 cm 的路缘石必须报", r)
        assertEquals(Severity.STOP, r!!.severity)
    }

    @Test
    fun `底边悬空的物体按保守下界判停 且文案不报精确米数`() {
        val a = SpaceAssessor()
        // 接地估计 2.4 m（本该只算"注意"），但底横杆离地 0.45 m，
        // 真实距离可能只有 1.6 m —— 这正是护栏的失效模式，必须按近端判
        val r = a.assess(
            listOf(cand(dist = 2.4f, lat = 0.0f, safe = 1.6f)),
            nowMs = 1_000
        )!!
        assertEquals(Severity.STOP, r.severity)
        assertTrue("悬空物体的接地距离只是上界，不能说死一个数字：${r.text}", !r.text.contains("2.4"))
        assertTrue("应退化为只说方位：${r.text}", r.text.contains("正前方"))
    }

    @Test
    fun `抖动大时不报米数但仍要报警`() {
        val a = SpaceAssessor()
        // 挂脖走路 ±5°，2 m 处误差 ±38 cm，此时报"1.2 米"是假精确
        val r = a.assess(listOf(cand(dist = 1.2f, lat = 0.05f)), nowMs = 0, precise = false)!!
        assertEquals("该停还是要停", Severity.STOP, r.severity)
        assertTrue("但不给假精确的数字：${r.text}", !r.text.contains("1.2"))
        assertTrue(r.text.contains("正前方"))
    }

    @Test
    fun `接地物体在可信时才给米数`() {
        val a = SpaceAssessor()
        val r = a.assess(listOf(cand(dist = 1.2f, lat = 0.05f)), nowMs = 0, precise = true)!!
        assertTrue("接地且稳定 → 报数字：${r.text}", r.text.contains("1.2 米"))
    }

    @Test
    fun `左右两个目标互抢最严重者时不能反复播报`() {
        // 真机日志里的失败序列（2026-11-01）：画面里左右各有一个杂物，
        // 同为 INFO、距离只差几厘米，"最严重者"逐帧来回跳，
        // 结果每 3 s 播一句、内容在"左侧有障碍物"和"右侧有障碍物"之间来回换。
        val a = SpaceAssessor()
        val left = { d: Float -> cand(dist = d, lat = -0.9f) }
        val right = { d: Float -> cand(dist = d, lat = 0.9f) }

        assertNotNull(a.assess(listOf(left(1.49f), right(1.51f)), 0))

        var t = 200L
        while (t <= 12_000L) {
            // 两个目标每帧都在场，只是"谁更近"在抖 → 选中的身份逐帧翻转
            val list = if ((t / 200) % 2 == 0L) listOf(left(1.49f), right(1.51f))
            else listOf(left(1.51f), right(1.49f))
            assertNull("t=$t 身份翻转不该触发播报", a.assess(list, t))
            t += 200
        }
    }

    @Test
    fun `消失足够久之后再出现算新危险`() {
        val a = SpaceAssessor()
        val list = listOf(cand(lat = 0.9f, dist = 1.5f))
        assertNotNull(a.assess(list, 0))
        assertNull(a.assess(emptyList(), 1_000))
        // 在场记录 TTL 1.5 s：消失超过它，再出现就该重新报一次
        assertNotNull(a.assess(list, 5_000))
    }

    /**
     * 按真机的帧节奏喂数据（6 FPS ≈ 170 ms 一帧）。
     *
     * 不能"每测一个时间点跳一次"——判决器靠"每帧刷新在场时间"来区分新旧危险，
     * 稀疏喂帧会让在場记录过期，测出来的行为和真机不一样。
     */
    private fun feed(
        a: SpaceAssessor,
        list: List<SpaceCandidate>,
        fromMs: Long,
        toMs: Long,
        step: Long = 170L
    ): List<Announcement> {
        val out = mutableListOf<Announcement>()
        var t = fromMs
        while (t <= toMs) {
            a.assess(list, t)?.let { out.add(it) }
            t += step
        }
        return out
    }

    @Test
    fun `同一处危险只说一次 不会每隔几秒重复`() {
        val a = SpaceAssessor()
        // 真机实测过的最糟情况：静止物体每 3 s 说一次，一直说下去。
        // 距离分箱被判为"身份"时就会这样，所以身份只用档位 + 左右。
        val said = feed(a, listOf(cand(dist = 1.2f)), 0, 7_000)
        assertEquals("7 秒内只该说一次，实际：${said.map { it.text }}", 1, said.size)
    }

    @Test
    fun `持续存在的停止危险每八秒提醒一次`() {
        val a = SpaceAssessor()
        val said = feed(a, listOf(cand(dist = 1.2f)), 0, 17_000)
        // 首次 + 8 s + 16 s
        assertEquals("首次 + 每 8 s 提醒，实际：${said.map { it.atMs }}", 3, said.size)
        assertTrue("第一次必须立刻说", said[0].atMs < 200)
        assertTrue("第二次在 8 s 附近", said[1].atMs in 8_000..8_500)
    }

    @Test
    fun `不同危险之间至少隔三秒`() {
        val a = SpaceAssessor()
        // 左侧 INFO → 右侧 INFO：档位相同、方位不同，是两条不同的话
        assertNotNull(a.assess(listOf(cand(dist = 1.5f, lat = -0.9f)), 0))
        assertNull("同一瞬间换一侧也不该连说两句", a.assess(listOf(cand(dist = 1.5f, lat = 0.9f)), 1_000))
        assertNotNull("间隔够了就可以说", a.assess(listOf(cand(dist = 1.5f, lat = 0.9f)), 3_100))
    }

    @Test
    fun `危险升级必须打断节流`() {
        val a = SpaceAssessor()
        // 先报一条外围的（INFO），0.5 s 后升级成路径内的 STOP
        assertNotNull(a.assess(listOf(cand(dist = 1.5f, lat = 0.9f)), 0))
        val escalated = a.assess(listOf(cand(dist = 1.0f, lat = 0.05f)), 500)
        assertNotNull("升级到 STOP 不能被 3 s 节流挡住", escalated)
        assertEquals(Severity.STOP, escalated!!.severity)
    }

    @Test
    fun `危险消失时不播报 但状态要清空`() {
        val a = SpaceAssessor()
        assertNotNull(a.assess(listOf(cand(dist = 1.2f)), 0))
        // 视野里什么都没有：静默。播一句"现在安全了"是纯噪音，还会挤掉下一句真话
        assertNull(a.assess(emptyList(), 200))
        // 状态清空后，下一处危险（不同距离分箱）在间隔够长时应立即播报
        assertNotNull(a.assess(listOf(cand(dist = 0.8f)), 3_100))
    }

    @Test
    fun `多目标取最严重 同档位取最近`() {
        val a = SpaceAssessor()
        val r = a.assess(
            listOf(
                cand(dist = 3.0f),                 // CAUTION
                cand(dist = 1.8f),                 // STOP
                cand(dist = 0.9f)                  // STOP 且更近 ← 应选它
            ),
            nowMs = 1_000
        )!!
        assertEquals(Severity.STOP, r.severity)
        assertTrue("应选最近的那个：${r.text}", r.text.contains("0.9"))
    }

    @Test
    fun `左右侧的判定用横向偏移符号`() {
        val a = SpaceAssessor()
        val left = a.assess(listOf(cand(lat = -0.9f, dist = 1.5f)), 1_000)!!
        assertTrue("左侧：${left.text}", left.text.contains("左侧"))
    }

    @Test
    fun `reset 后立刻可以重新播报`() {
        val a = SpaceAssessor()
        val list = listOf(cand(dist = 1.2f))
        assertNotNull(a.assess(list, 0))
        assertNull(a.assess(list, 100))
        a.reset() // 切模型 / 重建相机后调用
        assertNotNull("reset 之后不该继承上一条的节流状态", a.assess(list, 200))
    }

    @Test
    fun `最近距离为零或负的脏数据被丢弃`() {
        val a = SpaceAssessor()
        assertNull(a.assess(listOf(cand(dist = 0f)), 1_000))
        assertNull(a.assess(listOf(cand(dist = -1f)), 1_000))
    }

    // ---- 演示计数：单位是"一次决定"，两个数必须同量纲 ----

    @Test
    fun `说出口的算一次决定也算一次播报`() {
        val a = SpaceAssessor()
        assertNotNull(a.assess(listOf(cand(dist = 1.2f)), 0))
        assertEquals(1, a.decisionCount)
        assertEquals(1, a.announcedCount)
        assertEquals(0, a.silencedCount)
    }

    @Test
    fun `有判决但被去重压住的算沉默不算播报`() {
        val a = SpaceAssessor()
        val list = listOf(cand(dist = 1.2f))
        assertNotNull(a.assess(list, 0))
        assertNull(a.assess(list, 100))          // 同身份，未到间隔
        assertEquals(2, a.decisionCount)
        assertEquals(1, a.announcedCount)
        assertEquals(1, a.silencedCount)
    }

    @Test
    fun `空场景不产生决定——沉默不该被算成沉默策略的功劳`() {
        val a = SpaceAssessor()
        assertNull(a.assess(emptyList(), 0))
        assertNull(a.assess(listOf(cand(dist = 9f, lat = 5f)), 100)) // 路径外且太远
        assertEquals("没有危险就没有决定", 0, a.decisionCount)
        assertEquals(0, a.announcedCount)
    }

    @Test
    fun `reset 不清计数——换镜头不该擦掉演示对照数字`() {
        val a = SpaceAssessor()
        assertNotNull(a.assess(listOf(cand(dist = 1.2f)), 0))
        a.reset()
        assertEquals(1, a.decisionCount)
        assertEquals(1, a.announcedCount)
    }

    @Test
    fun `resetStats 只清计数不影响节流状态`() {
        val a = SpaceAssessor()
        val list = listOf(cand(dist = 1.2f))
        assertNotNull(a.assess(list, 0))
        a.resetStats()
        assertEquals(0, a.decisionCount)
        assertEquals(0, a.announcedCount)
        assertNull("刚刚播过，节流仍生效", a.assess(list, 100))
    }
}
