package com.example.yolo26n.space

import kotlin.math.abs

/**
 * 航向跟踪：把 50 Hz 的原始航向滤波成可用的「身体朝向」，并提供锁定参考与偏差。
 *
 * 用途只有一个——判断用户是否在**持续**偏离自己锁定的方向（veering）。
 * 不做位置、不做里程、不做路径理解。**这是纯 IMU 方案的能力边界，必须写进产品说明。**
 *
 * ## 为什么滤波要在「最短弧增量域」做
 *
 * 直接在绝对角上做中值/均值，跨 ±180° 时会算出 358° 的假变化（358 与 −2 是同一朝向）。
 * 所以：先 `delta = wrap180(raw − prev)`，在 delta 上做中值，再累加回 filtered。
 *
 * ## 参数为什么是这些
 *
 * | 参数 | 值 | 依据 |
 * |---|---|---|
 * | 中值窗 | 5 点 @50 Hz = 100 ms | 步频 1.8 Hz 周期 550 ms，100 ms 窗不会吃掉步态，只砍单点尖峰 |
 * | EMA τ | 0.6 s | 对 1 Hz 摆动衰减约 1/(1+2π·0.6) ≈ 0.21（−13.5 dB）：8° 胸摆 → 1.7° 残余 |
 * | 跳变阈 | 120 °/s | 步态摆动不超过 40 °/s，真转弯必然超过；超阈值直接跳，否则 EMA 会把 90° 转弯拖成 3 s |
 *
 * 代价是约 0.6 s 的滞后（1.2 m/s 下 0.7 m）。若户外出现修正过冲，把 τ 降到 0.4 s。
 *
 * ## 漂移
 *
 * `TYPE_GAME_ROTATION_VECTOR` 的航向靠陀螺积分、只用加速度计校正倾斜，**不校正航向**，
 * 因此静止也会慢慢转。消费级零偏 0.01–0.05 °/s，即 1 分钟 0.6–3°、5 分钟 3–15°。
 * 结论：**20 m 尺度上漂移不是主误差；连续使用超过 1 分钟必须重新锁定。**
 * 本类不自动重锁——自动重锁会把「正在拐弯」固化成新基线，是这类功能最隐蔽的失效。
 */
class HeadingTrack(
    private val medianWindow: Int = 5,
    private val tauSec: Float = 0.6f,
    private val jumpRateDegPerSec: Float = 120f,
    private val lockWindowNs: Long = 1_000_000_000L,
    private val invalidClearNs: Long = 2_000_000_000L,
    private val lockMaxRateDegPerSec: Float = 30f,
    private val minHorizNorm: Float = HeadingMath.MIN_HORIZ_NORM,
    historyCapacity: Int = 64
) {
    private val deltaRing = FloatArray(medianWindow)
    private var deltaIdx = 0
    private var deltaCount = 0

    private val histYaw = FloatArray(historyCapacity)
    private val histNs = LongArray(historyCapacity)
    private var histIdx = 0
    private var histCount = 0

    private var filtered = Float.NaN
    /** 上一帧的**原始**航向。角速度必须用它算，不能用 raw−filtered */
    private var prevRaw = Float.NaN
    private var lastNs = 0L
    private var lastValidNs = 0L

    /** 滤波后航向；NaN = 还没有样本 */
    var yawDeg: Float = Float.NaN
        private set

    /** 最近一帧姿态是否可用于航向（pitch 过大时为 false） */
    var valid: Boolean = false
        private set

    /** 平滑后的角速度，°/s。正值 = 向右转 */
    var yawRateDegPerSec: Float = 0f
        private set

    /** 锁定的参考航向；null = 未锁定 */
    var lockDeg: Float? = null
        private set

    val hasLock: Boolean get() = lockDeg != null

    fun push(rawYawDeg: Float, horizNorm: Float, tNs: Long) {
        if (!rawYawDeg.isFinite() || horizNorm < minHorizNorm) {
            valid = false
            // 姿态长时间不可信（低头看手机、手机被遮挡）→ 解锁，宁可不说也不能乱指
            if (lockDeg != null && lastValidNs != 0L && tNs - lastValidNs > invalidClearNs) {
                lockDeg = null
            }
            return
        }

        val dtSec = if (lastNs == 0L) 0f else (tNs - lastNs) / 1e9f
        val prev = filtered

        if (prev.isNaN() || prevRaw.isNaN() || dtSec <= 0f || dtSec > 0.5f) {
            // 首帧或传感器断流后重启：不滤波，直接采用
            filtered = HeadingMath.wrap180(rawYawDeg)
            prevRaw = rawYawDeg
            yawRateDegPerSec = 0f
        } else {
            // 角速度必须用**相邻两帧 raw** 的差来算。
            // 用 (raw − filtered)/dt 会把滤波滞后误当成急转：1 Hz ±8° 摆动时
            // 那个差值可达 7.7°，除以 20 ms 就是 385 °/s，于是每帧都触发"急转直跳"，
            // 滤波等于没开（这个 bug 在单测里表现为残余 7.76°，几乎等于原幅度）。
            val rawDelta = HeadingMath.deltaDeg(prevRaw, rawYawDeg)
            val instRate = rawDelta / dtSec
            prevRaw = rawYawDeg

            pushDelta(rawDelta)
            val med = medianDelta()

            if (abs(instRate) > jumpRateDegPerSec) {
                // 真转弯：直接跟，避免被 EMA 拖成慢动作
                filtered = HeadingMath.wrap180(rawYawDeg)
            } else {
                val alpha = dtSec / (tauSec + dtSec)
                filtered = HeadingMath.wrap180(prev + alpha * med)
            }
            yawRateDegPerSec = 0.7f * yawRateDegPerSec + 0.3f * instRate
        }

        lastNs = tNs
        lastValidNs = tNs
        valid = true
        yawDeg = filtered
        pushHistory(filtered, tNs)
    }

    /**
     * 以「最近 1 s 的中位数」为参考。
     *
     * 不用瞬时值：单帧抖动不该进参考。中位数在增量域算，避免跨 ±180 出错。
     *
     * @return false 表示此刻不适合锁定——正在转弯（|角速度| > 30 °/s）、姿态不可信、或样本不足。
     * 调用方应给出可感知的失败反馈（三短震），**不要静默失败**。
     */
    fun lockNow(tNs: Long): Boolean {
        if (!valid || filtered.isNaN()) return false
        if (abs(yawRateDegPerSec) > lockMaxRateDegPerSec) return false

        val samples = recent(tNs, lockWindowNs)
        if (samples.size < 5) return false

        val base = samples.last()
        val deltas = FloatArray(samples.size) { HeadingMath.deltaDeg(base, samples[it]) }
        deltas.sort()
        val median = deltas[deltas.size / 2]
        lockDeg = HeadingMath.wrap180(base + median)
        return true
    }

    fun clearLock() {
        lockDeg = null
    }

    /** 当前偏差 = 滤波航向 − 锁定航向，顺时针为正。null = 未锁定 */
    fun errDeg(): Float? {
        val l = lockDeg ?: return null
        if (filtered.isNaN()) return null
        return HeadingMath.deltaDeg(l, filtered)
    }

    fun reset() {
        filtered = Float.NaN
        prevRaw = Float.NaN
        yawDeg = Float.NaN
        valid = false
        yawRateDegPerSec = 0f
        lockDeg = null
        lastNs = 0L
        lastValidNs = 0L
        deltaIdx = 0
        deltaCount = 0
        histIdx = 0
        histCount = 0
    }

    private fun pushDelta(d: Float) {
        deltaRing[deltaIdx] = d
        deltaIdx = (deltaIdx + 1) % deltaRing.size
        if (deltaCount < deltaRing.size) deltaCount++
    }

    private fun medianDelta(): Float {
        if (deltaCount == 0) return 0f
        val copy = FloatArray(deltaCount) { deltaRing[it] }
        copy.sort()
        return copy[copy.size / 2]
    }

    private fun pushHistory(yaw: Float, tNs: Long) {
        histYaw[histIdx] = yaw
        histNs[histIdx] = tNs
        histIdx = (histIdx + 1) % histYaw.size
        if (histCount < histYaw.size) histCount++
    }

    private fun recent(tNs: Long, windowNs: Long): FloatArray {
        val out = ArrayList<Float>(histCount)
        for (k in 0 until histCount) {
            val i = (histIdx - 1 - k + histYaw.size * 2) % histYaw.size
            if (tNs - histNs[i] > windowNs) break
            out.add(histYaw[i])
        }
        // 让返回顺序变成从旧到新，便于「最后一个是当前值」
        out.reverse()
        return out.toFloatArray()
    }
}
