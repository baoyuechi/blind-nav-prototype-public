package com.example.yolo26n.capture

import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/**
 * 分析帧率：把**身体运动量**映射成一个连续变化的目标帧率。
 *
 * ## 为什么是"无级"
 *
 * 目标帧率 `fps = floor × (ceil/floor)^m`（几何插值，m ∈ [0,1]）——m 每变一点，帧率就变一点，
 * 没有档位跳变。而定帧率时代的 6/8/10 是三个孤立的点，中间的空隙没人能选。
 *
 * 但必须说清**它能到什么程度**：实际出帧受采集帧率量化。采集 15 fps 时，相邻两帧间隔恒为
 * 66.7 ms，所以**瞬时**帧率只能是 15/n（15、7.5、5、3.75…）。本类用**漏桶信用**让平均速率
 * 连续——目标 8.5 fps 时实际按 2、2、1… 的间隔抖动，20 秒平均正好 8.5。
 * 所以：**平均无级，瞬时离散**。这是物理约束，不是实现偷懒。
 *
 * ## 为什么不做成"运动越慢越省电"
 *
 * 下行有硬下限 6 fps：接近速度 10 m/s、STOP 阈值 2 m，从 CAUTION（3.5 m）到 STOP 只有 0.15 s，
 * 低于 5 fps 就有整帧落空的风险。**能变的只有往上**。这也决定了它省不了多少电，
 * 真正的省电在采集侧（见 docs），不在这里。
 *
 * ## 为什么用几何插值而不是线性
 *
 * 帧率是"每秒看几次"，人对倍率敏感、对差值不敏感。线性插值会让 6→8 这一段（占一半行程）
 * 只换来 33% 的采样提升，而 10→12 只占很小一段却同样值 20%。几何插值每单位运动量给
 * 相同的倍率增量。
 *
 * 纯 Kotlin、无 Android 依赖，时间由调用方传入，可 JVM 直测。
 */
class AnalysisRate(
    /** 下限。不要低于 6，理由见类注释 */
    private val floorFps: Float = 6f,
    /** 上限。推理 42–52 ms，理论上限约 19 fps，留余量取 12 */
    private val ceilFps: Float = 12f,
    /** 采集帧率：目标不可能超过它，超过只是白算 */
    private val capFps: Float = 15f,
    /** 运动量 EMA 时间常数。1 s 是"不跟着每一步步幅抖动，但两次呼吸内能跟上" */
    private val tauSec: Float = 1f
) {

    /** 当前目标帧率（已平滑）。首帧之前等于 [floorFps] */
    var fps: Float = floorFps
        private set

    /** 平滑后的运动量 0..1；NaN = 还没有样本 */
    var motionEma: Float = Float.NaN
        private set

    /** 漏桶余量（纳秒）。carry 住余数才能让平均速率连续——这就是"无级"的来源 */
    private var creditNs = 0.0

    private var lastCheckNs = 0L
    private var lastArrivalNs = 0L

    fun reset() {
        fps = floorFps
        motionEma = Float.NaN
        creditNs = 0.0
        lastCheckNs = 0L
        lastArrivalNs = 0L
    }

    /**
     * 每收到一帧相机输出调用一次（**在转 Bitmap 之前**，这才是省算力的地方）。
     *
     * @param motionNow 当前运动量 0..1，由 [motionLevel] 给出。NaN / 越界会被钳
     * @return true = 这一帧要处理；false = 丢掉（调用方必须 close ImageProxy）
     */
    fun onFrame(nowNs: Long, motionNow: Float): Boolean {
        val m = clamp01(motionNow)

        if (!motionEma.isFinite()) {
            // 首帧：不做平滑（没有历史），并立即放行，避免冷启动多等一个间隔
            motionEma = m
            lastArrivalNs = nowNs
            lastCheckNs = nowNs
            creditNs = 0.0
            fps = fpsFor(m)
            return true
        }

        val dtSec = (nowNs - lastArrivalNs) / 1e9f
        lastArrivalNs = nowNs
        // 断流（>0.5 s，例如切后台）后不跨空档平滑，否则重启时会有一段假的高速
        if (dtSec > 0f && dtSec <= MAX_DT_SEC) {
            val a = dtSec / (tauSec + dtSec)
            motionEma += a * (m - motionEma)
        }
        fps = fpsFor(motionEma)

        val intervalNs = intervalNs()
        val gapNs = (nowNs - lastCheckNs).toDouble()
        lastCheckNs = nowNs

        creditNs = if (gapNs > intervalNs * MAX_CATCHUP) {
            // 长空档（暂停/断流）后只补一次，不把攒下的信用一次性放完——
            // 否则恢复瞬间会连发好几帧，白烧算力还制造无意义的推理峰值
            intervalNs
        } else {
            min(creditNs + gapNs, intervalNs * 2.0)
        }

        if (creditNs < intervalNs) return false
        // 只留下不足一个间隔的余数；多出来的（抖动产生的一次性盈余）丢掉，
        // 避免"攒够两份一起发"
        creditNs = min(creditNs - intervalNs, intervalNs)
        return true
    }

    /** 当前目标间隔（纳秒） */
    fun intervalNs(): Double = 1e9 / fps.coerceAtLeast(0.5f)

    fun describe(): String = String.format(Locale.US, "fps %.1f motion %.2f", fps, motionEma)

    private fun fpsFor(m: Float): Float {
        val lo = floorFps.coerceAtLeast(1f)
        val hi = ceilFps.coerceAtMost(capFps).coerceAtLeast(lo)
        if (hi <= lo) return lo
        return (lo * (hi / lo).pow(m)).coerceIn(lo, hi)
    }

    private fun clamp01(v: Float): Float = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f

    companion object {
        /**
         * 步态强度下界：低于它算"没在走"。
         * `GaitDetector` 的判走阈值是 0.4，这里取 0.30 让"刚起步"就已经有一点速率响应，
         * 不至于出现"已经在走但帧率还停在待机档"的空窗。
         */
        const val GAIT_LOW = 0.30f

        /**
         * 步态强度上界：到这里帧率吃到满。
         * 1.50 是**待标定值**——guide CSV 里已经记录了 `gaitStd`（列名 gait_std），
         * 拿明天的实测数据回算中位数/分位数后再定，不要凭感觉改。
         */
        const val GAIT_HIGH = 1.50f

        /** 转身满量程。85°/s 是快转身，45°/s 已经值得提高采样 */
        const val YAW_FULL_DEG_PER_SEC = 45f

        private const val MAX_DT_SEC = 0.5f
        private const val MAX_CATCHUP = 4.0

        /**
         * 身体运动量 0..1。两个来源取**较大者**：
         * - 步态强度（去重力加速度模长的标准差）反映"走得多用力/多快"
         * - 角速度反映"正在转身"——转身时画面横移最快，最容易漏掉横穿目标
         *
         * 二者取 max 而不是相加：它们描述的是同一件事（画面变化有多快）的两个侧面，
         * 相加会让"边快走边转头"直接顶到上限，失去分辨力。
         */
        fun motionLevel(gaitStd: Float, yawRateDegPerSec: Float): Float {
            val g = if (gaitStd.isFinite()) {
                ((gaitStd - GAIT_LOW) / (GAIT_HIGH - GAIT_LOW)).coerceIn(0f, 1f)
            } else {
                0f
            }
            val y = if (yawRateDegPerSec.isFinite()) {
                (abs(yawRateDegPerSec) / YAW_FULL_DEG_PER_SEC).coerceIn(0f, 1f)
            } else {
                0f
            }
            return maxOf(g, y)
        }
    }
}
