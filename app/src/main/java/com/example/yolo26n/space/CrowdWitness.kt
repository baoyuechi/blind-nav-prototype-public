package com.example.yolo26n.space

import kotlin.math.abs

/**
 * **人流见证**：用「别人在哪儿走」反推「此刻能走的路在哪儿」。
 *
 * ## 为什么这条路比盲道更值得做
 *
 * 盲道编码的是「城市认为你该走哪」——一条 2012 年按图施工、之后无人维护的线。
 * 人流编码的是「刚才真的有人从这走过去了」，所以它**天然把障碍物编码进去了**：
 * 哪里有施工、哪里有水坑、哪里有乱停的电动车，行人早就绕开了。
 *
 * 这与 [LaneWitness] 是同构的：车流给出车道，人流给出通行带。区别在于
 * 车流是**负证据**（车在正前方 = 你走错了），人流是**正证据**（人们都从这走 = 这里能走）。
 * 我们此前只有负证据，这是第一条「这条路正在被使用」的信号。
 *
 * ## 借的是哪句话
 *
 * 北京联合大学钟经华在谈人行道通行时说的两条通道：**车流声、其他行人的行为**。
 * 视障者本来就靠「别人往哪走」判断方向——本类只是把这个判断显式化、并把
 * 它变成「你偏了多少」这个听觉无法自测的量。
 *
 * ## 不做的事（能力边界，必须写进产品说明）
 *
 * - **不跟踪个体**：不做 ID 关联，所以拿不到行人速度与朝向，无法判断"同向/对向"，
 *   也因此**不能做"跟着前面那个人走"**。这里只有一帧的横向分布统计。
 * - **不判断人群是否在移动**：单帧无法区分"一排人在走"和"一排人在排队"。
 *   缓解办法是要求离散度小（成带）而不是散点，但排队的队伍也会成带——所以
 *   **人流只能出 CAUTION / INFO，永不 STOP**。
 * - **空人行道不给结论**：没人时返回 null，不是"安全"，是"没有参考"。
 *
 * 纯 Kotlin、无 Android 依赖、时间由调用方传入，可 JVM 直测。
 */
class CrowdWitness(
    /** 定义"带"最少要几个人。少于 3 个时中位数不可信，一个路人的怪走法就能把带拖走 */
    private val minPeople: Int = 3,
    /**
     * 太近的人不参与：1–2 m 内的行人更多是"要避让的对象"而不是"走廊的样本"，
     * 而且近距离时横向估计误差最大（挂脖 ±5° 在 2 m 处是 ±38 cm）。
     */
    private val minDistanceM: Float = 2.0f,
    /** 太远的人不参与：10 m 外的人横向位置已经不可信，且可能是对向人群 */
    private val maxDistanceM: Float = 12f,
    /** 横向离散度上限。超过它说明人群是散开的（或有人在排队/进店），不构成"带" */
    private val maxSpreadM: Float = 1.20f,
    /** 你离带中心多远算偏出。0.6 m ≈ 一个肩宽，正常并排走不会被判偏 */
    private val deadbandEnterM: Float = 0.60f,
    /** 退出阈值低于进入值，防止在边界上反复触发 */
    private val deadbandExitM: Float = 0.45f,
    /** 持续这么久才算"偏出"，单帧（有人横穿）不算 */
    private val confirmMs: Long = 1_500L,
    /** 人群消失这么久才判退出，抗检测抖动 */
    private val clearMs: Long = 2_500L,
    /** 退出后的冷却：防止在"人群进店、你继续直走"这种正常场景里刷屏 */
    private val rearmMs: Long = 20_000L,
    /** 持续处于带外时的重复提醒间隔 */
    private val reminderMs: Long = 10_000L,
    /** 到这个人数算"密集"，供上层做"人群降噪"（本类只报告，不做决定） */
    private val crowdCount: Int = 6
) {

    enum class Density { SPARSE, FLOW, CROWD }

    /**
     * @param centerM 人流带中心的横向位置（右正左负）
     * @param halfWidthM 带的半宽（稳健离散度）
     * @param offsetM 你相对带中心的偏移（右正左负）。负 = 你在人群左侧
     * @param speak 这一帧是否值得播报（刚偏出时 true；持续期间每 [reminderMs] 一次）
     */
    data class Flow(
        val centerM: Float,
        val halfWidthM: Float,
        val count: Int,
        val offsetM: Float,
        val density: Density,
        val speak: Boolean,
        val sinceMs: Long
    )

    /** 最近一次观察到的密度。即使不成带也会更新，供上层判断"是不是在人堆里" */
    var density: Density = Density.SPARSE
        private set

    private var active = false
    private var enteredMs = 0L
    private var lastSeenMs = 0L
    private var lastSpokeMs = 0L
    /** -1 而不是 0：0 是合法时钟值，用它当哨兵会让候选被反复重置 */
    private var candidateSinceMs = -1L
    private var rearmUntilMs = 0L

    fun reset() {
        density = Density.SPARSE
        active = false
        enteredMs = 0L
        lastSeenMs = 0L
        lastSpokeMs = 0L
        candidateSinceMs = -1L
        rearmUntilMs = 0L
    }

    /**
     * @param people 已完成地面反投影的候选（[SpaceCandidate]），本类只取 cls==0
     * @return null = 这一帧没有可用的人流参考（人太少 / 不成带 / 在冷却）
     */
    fun update(people: List<SpaceCandidate>, nowMs: Long): Flow? {
        val inRange = people.filter {
            it.cls == PERSON_CLS && it.distanceM >= minDistanceM && it.distanceM <= maxDistanceM
        }
        density = when {
            inRange.size >= crowdCount -> Density.CROWD
            inRange.size >= minPeople -> Density.FLOW
            else -> Density.SPARSE
        }

        if (inRange.size < minPeople) {
            return bandLost(nowMs)
        }

        val laterals = inRange.map { it.lateralM }
        val center = median(laterals)
        val spread = 1.4826f * median(laterals.map { abs(it - center) })
        if (spread > maxSpreadM) {
            // 人在，但散得不成带。这可能是广场、也可能是有人在排队进店。
            // 不能拿它当走廊参考，也不能因此判"安全"——返回 null。
            return bandLost(nowMs)
        }

        lastSeenMs = nowMs
        // 你在 x=0；带中心在 center → 你相对带的偏移就是 -center
        val offset = -center

        if (!active) {
            if (nowMs < rearmUntilMs) return null
            if (abs(offset) <= deadbandEnterM) {
                candidateSinceMs = -1L
                return null
            }
            if (candidateSinceMs < 0L) {
                candidateSinceMs = nowMs
                return null
            }
            if (nowMs - candidateSinceMs < confirmMs) return null

            active = true
            enteredMs = candidateSinceMs
            lastSpokeMs = nowMs
            return Flow(center, spread, inRange.size, offset, density, speak = true, sinceMs = enteredMs)
        }

        // 已判偏出：回到死区内才解除（迟滞）
        if (abs(offset) <= deadbandExitM) {
            active = false
            candidateSinceMs = -1L
            return null
        }

        val speak = nowMs - lastSpokeMs >= reminderMs
        if (speak) lastSpokeMs = nowMs
        return Flow(center, spread, inRange.size, offset, density, speak, enteredMs)
    }

    private fun bandLost(nowMs: Long): Flow? {
        candidateSinceMs = -1L
        if (active && nowMs - lastSeenMs >= clearMs) {
            active = false
            rearmUntilMs = nowMs + rearmMs
        }
        return null
    }

    /**
     * 措辞。不说"你偏离了人流走廊"——这个词对用户没有意义。
     * 说「别人走在你要去的那一侧」，把参照物说清楚，用户立刻能理解该往哪调。
     */
    fun textOf(f: Flow): String {
        val side = if (f.offsetM < 0f) "右侧" else "左侧"
        return String.format(
            java.util.Locale.US,
            "注意，其他人在你%s约 %.1f 米，你可能走偏了",
            side, abs(f.offsetM)
        )
    }

    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val s = values.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) * 0.5f
    }

    private companion object {
        /** COCO 0 = person */
        const val PERSON_CLS = 0
    }
}
