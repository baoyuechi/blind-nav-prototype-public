package com.example.yolo26n.space

import kotlin.math.abs

/**
 * **车道侵入判决**：用「车辆出现在你正前方的通行走廊里」这一事实，反推你自己在车道上。
 *
 * ## 为什么这条判据性质完全不同
 *
 * 现有的 [SpaceAssessor] 判的是**环境**（前方有什么、会不会撞上）；
 * 本类判的是**用户自己的位置**（我是不是已经走错到车道里了）。
 *
 * 这正是纯 IMU 航向引导缺的那一块绝对参考：航向引导只能说"你偏离了刚才锁定的方向"，
 * 它无法知道那个方向本身是不是对的。而"一辆车在你正前方 3 米"是**绝对事实**——
 * 人行道上不会出现这种情况，出现了就说明你在车道里（或正在横穿）。
 *
 * ## 为什么阈值和主判决不一样
 *
 * | 量 | 主判决 | 本类 | 理由 |
 * |---|---|---|---|
 * | 走廊半宽 | 0.4 m | **1.0 m** | 主判决判"正前方有东西挡路"；本类判"整个身体在车道里"，需要更宽的窗口 |
 * | 确认时间 | 无（单帧即报） | **1200 ms** | 单帧误检（远处车辆抖动、广告牌）不该触发"你走错路了"这种强断言 |
 * | 距离下限 | — | **2.0 m** | 2 m 内单帧就已经是 STOP，不需要两条通路同时喊 |
 * | 距离上限 | 3.5 m | **10 m** | 判"在车道里"要看车流的整体，不只是最近那一辆 |
 *
 * ## 无法区分的两种情况（已知局限，不试图消除）
 *
 * 「违停车车头伸到你走的路上」与「你走进车道」在几何上完全等价，都会持续触发。
 * 两者都值得报，所以不区分；措辞用中性的"前方有车"。不要为了区分它们去加类别/牌照判断——
 * 那正是四次语义路线失败的同一个坑。
 *
 * 纯 Kotlin、无 Android 依赖、时间由调用方传入，可 JVM 直测。
 */
class LaneWitness(
    /** COCO：2 汽车、3 摩托车、5 大巴、7 卡车。**不含自行车**——自行车上人行道是常态 */
    private val vehicleCls: Set<Int> = setOf(2, 3, 5, 7),
    /** 通行走廊半宽。1.0 m 而不是 0.4 m，理由见类注释 */
    private val corridorHalfM: Float = 1.0f,
    private val minDistanceM: Float = 2.0f,
    private val maxDistanceM: Float = 10f,
    /** 持续这么久才算"在车道里"，单帧误检不算 */
    private val confirmMs: Long = 1_200L,
    /** 车消失这么久才判退出，抗检测抖动 */
    private val clearMs: Long = 2_000L,
    /** 退出后的冷却：防止在人行道边反复进出时刷屏 */
    private val rearmMs: Long = 15_000L,
    /** 持续处于车道里时的重复提醒间隔 */
    private val reminderMs: Long = 10_000L
) {

    /**
     * @param distanceM 走廊内最近那辆车的距离
     * @param speak 这一帧是否应该播报（进入时 true；持续期间每 [reminderMs] 一次）
     * @param sinceMs 本次侵入开始的时刻（用户可据此知道"已经走了多久"）
     */
    data class Intrusion(
        val distanceM: Float,
        val lateralM: Float,
        val speak: Boolean,
        val sinceMs: Long
    )

    private var active = false
    private var enteredMs = 0L
    private var lastSeenMs = 0L
    private var lastSpokeMs = 0L
    /** -1 而不是 0：0 是合法的时钟值（单测与开机早期），用它当哨兵会让候选被反复重置 */
    private var candidateSinceMs = -1L
    private var rearmUntilMs = 0L

    val isIntruding: Boolean get() = active

    fun reset() {
        active = false
        enteredMs = 0L
        lastSeenMs = 0L
        lastSpokeMs = 0L
        candidateSinceMs = -1L
        rearmUntilMs = 0L
    }

    /**
     * @param candidates 已完成地面反投影的候选（[SpaceCandidate]）
     * @return null = 未判定为车道侵入
     */
    fun update(candidates: List<SpaceCandidate>, nowMs: Long): Intrusion? {
        val hit = candidates
            .asSequence()
            .filter { it.cls in vehicleCls }
            .filter { abs(it.lateralM) <= corridorHalfM }
            .filter { it.distanceM >= minDistanceM && it.distanceM <= maxDistanceM }
            .minByOrNull { it.distanceM }

        if (hit == null) {
            candidateSinceMs = -1L
            if (active && nowMs - lastSeenMs >= clearMs) {
                active = false
                rearmUntilMs = nowMs + rearmMs
            }
            return null
        }

        lastSeenMs = nowMs

        if (!active) {
            // 冷却期内即使又看到车也不报：人行道边来回蹭不会变成刷屏
            if (nowMs < rearmUntilMs) return null
            if (candidateSinceMs < 0L) {
                candidateSinceMs = nowMs
                return null
            }
            if (nowMs - candidateSinceMs < confirmMs) return null

            active = true
            enteredMs = candidateSinceMs
            lastSpokeMs = nowMs
            return Intrusion(hit.distanceM, hit.lateralM, speak = true, sinceMs = enteredMs)
        }

        val speak = nowMs - lastSpokeMs >= reminderMs
        if (speak) lastSpokeMs = nowMs
        return Intrusion(hit.distanceM, hit.lateralM, speak, enteredMs)
    }

    /** 播报措辞。不报米数以外的东西：这里唯一要传达的是"你人已经在车道上了" */
    fun textOf(i: Intrusion): String {
        val side = when {
            i.lateralM < -corridorHalfM -> "左侧"
            i.lateralM > corridorHalfM -> "右侧"
            else -> "正前方"
        }
        return String.format(
            java.util.Locale.US,
            "注意，你已在车道上，%s %.1f 米有车",
            side, i.distanceM
        )
    }
}
