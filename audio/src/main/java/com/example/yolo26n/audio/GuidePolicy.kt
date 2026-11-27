package com.example.yolo26n.audio

import kotlin.math.abs

/**
 * 航向偏差 → 声音。纯状态机，无 Android 依赖，可 JVM 直测。
 *
 * ## 编码原则（借自 Google Project Guideline，Apache-2.0）
 *
 * 原文：跑者向右偏 → **左耳**蜂鸣（线在左边）→ 偏得越多频率越高。
 * 即**蜂鸣出现在「应该往那边修正」的一侧**。
 *
 * ## 为什么方位只表达「哪边」、频率表达「多少」
 *
 * 单源引擎只有 8 档频率可用，而 ILD 在 30° 与 90° 上都只有约 6 dB（2026-11-24 实测曲线），
 * 把角度连续映射到方位是假精度——3° 与 5° 的差别听不出来。
 * 所以：`azimuthDeg` 只承载符号（含一个可变的最小侧化量），`rateHz` 承载幅度。
 *
 * ## 三处迟滞，别搞混
 *
 * | 位置 | 参数 | 防的是什么 |
 * |---|---|---|
 * | 死区 | 3.0 进 / 2.0 出 | 边界抖导致 10 Hz 开关闸门（听感是"咔咔咔"） |
 * | 报警 | 35 进 / 25 出 | 报警后轻微回调就退出、再进，形成警报颤振 |
 * | 方位 | **无迟滞** | 侧别切换必须立即生效——安全相关，宁可跳不可拖 |
 */
class GuidePolicy(private val cfg: Config = Config()) {

    data class Config(
        /** 死区（进入）：低于它不发声。3° 在 20 m 处约 1.05 m 横向 */
        val deadbandDeg: Float = 3f,
        /** 死区（退出）：已发声时要掉到这么低才静音 */
        val deadbandExitDeg: Float = 2f,
        /** 满偏：到这个偏差频率到顶，再大也只是同一句话说得更急 */
        val fullScaleDeg: Float = 20f,
        /** 最小侧化：刚出死区时也要能听出"在哪一边" */
        val azMinDeg: Float = 12f,
        /** 最大侧化：不住 ±75° 逼近，那里非个体化 HRTF 前后混淆严重 */
        val azMaxDeg: Float = 55f,
        val rateDeg: FloatArray = floatArrayOf(3f, 8f, 14f, 20f),
        val rateHz: FloatArray = floatArrayOf(1.2f, 2.6f, 5.0f, 8.0f),
        /** 恒定增益：响度不承载语义，否则会和障碍 STOP 的 0.30 混淆 */
        val gain: Float = 0.28f,
        /** 进入报警的偏差 */
        val alarmDeg: Float = 35f,
        /** 退出报警的偏差 */
        val alarmExitDeg: Float = 25f,
        /** 报警确认时间：避免转弯时的一两帧触发 */
        val alarmConfirmMs: Long = 1_000L,
        val alarmBurstOnMs: Long = 500L,
        val alarmBurstOffMs: Long = 250L,
        val alarmGain: Float = 0.45f,
        val alarmRateHz: Float = 8f
    )

    private var veering = false
    private var alarm = false
    // -1 而不是 0L：0 是合法的 SystemClock 时刻（单测与开机早期都会出现），
    // 用它当"未设置"哨兵会让候选时间被反复重置，报警永远不触发。
    private var alarmCandidateSinceMs = -1L
    private var alarmEnteredMs = 0L

    var state: GuideState = GuideState.WAITING_LOCK
        private set

    fun reset() {
        veering = false
        alarm = false
        alarmCandidateSinceMs = -1L
        alarmEnteredMs = 0L
        state = GuideState.WAITING_LOCK
    }

    /**
     * @param errDeg 当前航向 − 锁定航向，**顺时针（向右）为正**；null = 没有锁或姿态不可信
     */
    fun update(errDeg: Float?, nowMs: Long): GuideCue {
        if (errDeg == null || !errDeg.isFinite()) {
            // 没有参考就绝不能出声：过期的方向提示比没有提示更危险
            veering = false
            alarm = false
            alarmCandidateSinceMs = -1L
            state = GuideState.WAITING_LOCK
            return GuideCue.idle(GuideState.WAITING_LOCK, nowMs)
        }

        val d = abs(errDeg)

        // ---- 报警判定（先进后出，独立于 veering 迟滞）
        if (!alarm) {
            if (d >= cfg.alarmDeg) {
                if (alarmCandidateSinceMs < 0L) alarmCandidateSinceMs = nowMs
                else if (nowMs - alarmCandidateSinceMs >= cfg.alarmConfirmMs) {
                    alarm = true
                    alarmEnteredMs = nowMs
                    // 注意：walking 门由调用方在传入 errDeg 前处理（站着不动 → 传 null 或压低）
                }
            } else {
                alarmCandidateSinceMs = -1L
            }
        } else if (d <= cfg.alarmExitDeg) {
            alarm = false
            alarmCandidateSinceMs = -1L
        }

        if (alarm) {
            val period = cfg.alarmBurstOnMs + cfg.alarmBurstOffMs
            val phase = if (period <= 0) 0L else (nowMs - alarmEnteredMs) % period
            val on = phase < cfg.alarmBurstOnMs
            state = GuideState.ALARM
            return GuideCue(
                active = on,
                azimuthDeg = sideOf(errDeg) * cfg.azMaxDeg,
                rateHz = cfg.alarmRateHz,
                gain = cfg.alarmGain,
                state = GuideState.ALARM,
                atMs = nowMs
            )
        }

        // ---- 死区迟滞
        if (!veering) {
            if (d > cfg.deadbandDeg) veering = true
        } else if (d < cfg.deadbandExitDeg) {
            veering = false
        }

        if (!veering) {
            state = GuideState.ON_LINE
            return GuideCue.idle(GuideState.ON_LINE, nowMs)
        }

        val span = (cfg.fullScaleDeg - cfg.deadbandDeg).coerceAtLeast(0.01f)
        val t = ((d - cfg.deadbandDeg) / span).coerceIn(0f, 1f)
        val az = cfg.azMinDeg + t * (cfg.azMaxDeg - cfg.azMinDeg)
        val rate = piecewise(d, cfg.rateDeg, cfg.rateHz)

        state = GuideState.VEER
        return GuideCue(
            active = true,
            azimuthDeg = sideOf(errDeg) * az,
            rateHz = rate,
            gain = cfg.gain,
            state = GuideState.VEER,
            atMs = nowMs
        )
    }

    /** 右偏（err>0）→ 需要往左 → 声像偏左 → 正方位（引擎左正） */
    private fun sideOf(errDeg: Float): Float = if (errDeg >= 0f) 1f else -1f

    private fun piecewise(x: Float, xs: FloatArray, ys: FloatArray): Float {
        if (x <= xs.first()) return ys.first()
        if (x >= xs.last()) return ys.last()
        for (i in 1 until xs.size) {
            if (x <= xs[i]) {
                val x0 = xs[i - 1]
                val x1 = xs[i]
                val k = if (x1 - x0 <= 0f) 0f else (x - x0) / (x1 - x0)
                return ys[i - 1] + k * (ys[i] - ys[i - 1])
            }
        }
        return ys.last()
    }
}
