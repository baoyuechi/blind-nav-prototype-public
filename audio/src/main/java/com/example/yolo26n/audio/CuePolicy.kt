package com.example.yolo26n.audio

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/**
 * 空间提示音的纯逻辑：方位/仰角换算、速率表、状态机、平滑。
 *
 * 全部是纯 Kotlin，不碰 Android、不碰 native —— 因此可以在 JVM 上直接单测，
 * 和 `space/` 那 45 条测试同一个待遇。
 *
 * 核心判断：**语音沉默 ≠ 听觉沉默**。
 * `SpaceAssessor.assess()` 返回 null 有三种原因（没危险 / 已经说过 / 节流窗口内），
 * 后两种必须继续 tick —— 否则会变成"用户朝椅子走过去，第一秒响一下然后静音 8 秒"。
 * 所以本类只看 `pickMostSevere()` 的结果，不看 `Announcement`。
 */
class CuePolicy(private val cfg: Config = Config()) {

    data class Config(
        /** 线性增益，0.30 ≈ −10.5 dBFS */
        val tickGain: Float = 0.30f,
        /** INFO 档是否也 tick。默认关：INFO 是"路径外的东西"，响起来就是噪音 */
        val tickInfo: Boolean = false,
        val rateFloorHz: Float = 1.0f,
        val rateCeilHz: Float = 8.0f,
        /** 单帧丢失后沿用上一份参数继续 tick 的时长（6 fps 下一帧 170 ms） */
        val holdMs: Long = 400L,
        /** 方位平滑时间常数。越大越稳、越迟钝 */
        val smoothTauMs: Float = 120f,
        val azimuthClampDeg: Float = 75f,
        val elevationClampDeg: Float = 20f,
        /** 底边悬空（safeDistance 明显小于 distance）时收紧仰角：topHeight 不可信 */
        val elevationHangingClampDeg: Float = 10f,
        /** 档位下降时的距离迟滞，避开 2.00 m 边界抖动 */
        val rateHysteresisM: Float = 0.15f,
        /**
         * 方位跳变超过这个角度就不平滑，直接跳。
         * 定在 15°：6 fps 下正常走向目标的逐帧变化通常 <5°，
         * 而左右换边（±19° 互换）是 38° 级别——用 45° 会漏掉这种换边。
         */
        val azimuthJumpDeg: Float = 15f
    )

    data class Cue(
        val active: Boolean,
        val azimuthDeg: Float,
        val elevationDeg: Float,
        val distanceM: Float,
        val rateHz: Float,
        val gain: Float
    )

    private var lastFocusAtMs = Long.MIN_VALUE
    private var lastLevel: CueLevel? = null
    private var lastCue: Cue? = null

    /** 平滑后的方位（度）。null 表示还没有历史 */
    private var smoothedAz: Float? = null
    private var lastUpdateMs = Long.MIN_VALUE

    fun reset() {
        lastFocusAtMs = Long.MIN_VALUE
        lastLevel = null
        lastCue = null
        smoothedAz = null
        lastUpdateMs = Long.MIN_VALUE
    }

    /**
     * @param focus null = 本帧没有目标
     * @return 本帧应下发给引擎的参数（active=false 表示熄火）
     */
    fun update(focus: SpatialFocus?, nowMs: Long): Cue {
        val gated = when {
            focus == null -> null
            focus.level == CueLevel.INFO && !cfg.tickInfo -> null
            else -> focus
        }

        if (gated == null) {
            // HOLD：刚丢一帧就沿用上一份参数继续 tick；超过 holdMs 才熄火
            val prev = lastCue
            if (prev != null && prev.active && nowMs - lastFocusAtMs <= cfg.holdMs) {
                return prev
            }
            lastLevel = null
            smoothedAz = null
            lastUpdateMs = nowMs
            return OFF.also { lastCue = it }
        }

        lastFocusAtMs = nowMs
        val dist = max(gated.distanceM, MIN_DISTANCE_M)

        // --- 方位：我们的 lateralM 是右正左负，引擎是逆时针（向左）为正 → 取负号
        val azRaw = clamp(
            Math.toDegrees(atan2(-gated.lateralM.toDouble(), dist.toDouble())).toFloat(),
            -cfg.azimuthClampDeg, cfg.azimuthClampDeg
        )
        val az = smoothAzimuth(azRaw, nowMs)

        // --- 仰角：障碍物顶边相对相机光心的高度。必须钳制，见下
        val hanging = gated.safeDistanceM < 0.95f * gated.distanceM
        val elClamp = if (hanging) cfg.elevationHangingClampDeg else cfg.elevationClampDeg
        val elRaw = Math.toDegrees(
            atan2((gated.topHeightM - gated.mountHeightM).toDouble(), dist.toDouble())
        ).toFloat()
        // 表只覆盖 −40°..+90°，越界引擎会静默做最近邻钳位（最难查的一类失效）；
        // 而非个体化 HRTF 的仰角精度本身只有 ±15–20°，所以主动钳在 ±20° 更诚实。
        val el = clamp(elRaw, -elClamp, elClamp)

        // --- 速率：紧迫度唯一载体
        val dropped = lastLevel != null && gated.level.rank < lastLevel!!.rank
        val dCue = (if (gated.level == CueLevel.STOP) gated.safeDistanceM else gated.distanceM) +
            (if (dropped) cfg.rateHysteresisM else 0f)
        val rate = clamp(rateFor(gated.level, dCue), cfg.rateFloorHz, cfg.rateCeilHz)

        lastLevel = gated.level
        lastUpdateMs = nowMs
        val cue = Cue(
            active = true,
            azimuthDeg = az,
            elevationDeg = el,
            distanceM = dist,
            rateHz = rate,
            gain = cfg.tickGain
        )
        lastCue = cue
        return cue
    }

    private fun smoothAzimuth(azRaw: Float, nowMs: Long): Float {
        val prev = smoothedAz
        // 两个条件任一成立就跳：① 跨过正前方（符号翻转），② 单帧变化超过阈值。
        // 平滑换边会让"危险从右边换到左边"延迟近一秒，这是安全相关的错误。
        val crossedFront = prev != null && (prev > 0f) != (azRaw > 0f) &&
            abs(azRaw - prev) > 10f
        if (prev == null || crossedFront || abs(azRaw - prev) > cfg.azimuthJumpDeg) {
            smoothedAz = azRaw
            return azRaw
        }
        val dt = if (lastUpdateMs == Long.MIN_VALUE) 170f
        else (nowMs - lastUpdateMs).toFloat().coerceIn(1f, 500f)
        val alpha = (dt / (cfg.smoothTauMs + dt)).coerceIn(0.05f, 1f)
        val v = prev + alpha * (azRaw - prev)
        smoothedAz = v
        return v
    }

    /**
     * 速率表。**STOP 的下限 4.0 Hz 高于 CAUTION 的上限 3.0 Hz**，
     * 所以档位升级在听觉上必然是一次频率跳升，不依赖用户比较 3.9 与 4.1。
     */
    fun rateFor(level: CueLevel, dCueM: Float): Float = when (level) {
        CueLevel.STOP -> piecewise(
            dCueM,
            floatArrayOf(0.30f, 1.00f, 1.50f, 2.00f),
            floatArrayOf(8.0f, 6.5f, 5.5f, 4.0f),
            below = 8.0f,
            above = 4.0f
        )
        CueLevel.CAUTION -> piecewise(
            dCueM,
            floatArrayOf(2.00f, 2.75f, 3.50f),
            floatArrayOf(3.0f, 2.2f, 1.5f),
            below = 3.0f,
            above = 1.2f
        )
        CueLevel.INFO -> 1.0f
    }

    private fun piecewise(
        x: Float,
        xs: FloatArray,
        ys: FloatArray,
        below: Float,
        above: Float
    ): Float {
        if (x <= xs.first()) return below
        if (x >= xs.last()) return above
        for (i in 0 until xs.size - 1) {
            if (x <= xs[i + 1]) {
                val t = (x - xs[i]) / (xs[i + 1] - xs[i])
                return ys[i] + t * (ys[i + 1] - ys[i])
            }
        }
        return above
    }

    private fun clamp(v: Float, lo: Float, hi: Float) = min(max(v, lo), hi)

    companion object {
        /** 距离下限：防除零，也防近到方位角爆掉 */
        const val MIN_DISTANCE_M = 0.30f

        val OFF = Cue(
            active = false, azimuthDeg = 0f, elevationDeg = 0f,
            distanceM = 0f, rateHz = 1.0f, gain = 0.30f
        )
    }
}
