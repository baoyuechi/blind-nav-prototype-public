package com.example.yolo26n.space

import kotlin.math.sqrt

/**
 * 极简步态检测：只回答「用户是不是在走」。
 *
 * 为什么只做这一件事：本轮不需要里程。步长估计误差普遍 20%+，
 * 拿它去算横向位移只会变成假精确（比不报更坏）。而「在不在走」只用于两处：
 *
 * 1. **报警去抖**：站着不动时的 35° 偏差多半是转身或姿态晃动，不值得报警
 * 2. **日志分段**：事后把「直行段」与「转弯/静止段」分开统计
 *
 * 判据：去重力后的加速度模长 `|a| − 9.81` 在 2 s 窗内的标准差。
 * 静止 0.02–0.05，走路 0.5–2.5，阈值 0.4 落在两者之间（需真机实测确认）。
 */
class GaitDetector(
    windowSec: Float = 2f,
    sampleRateHz: Int = 50,
    private val threshold: Float = 0.4f,
    private val minSamples: Int = 20
) {
    private val ring = FloatArray((windowSec * sampleRateHz).toInt().coerceAtLeast(minSamples))
    private var idx = 0
    private var count = 0
    private var lastNs = 0L

    /** 去重力后模长的标准差；样本不足时为 0 */
    var accelStd: Float = 0f
        private set

    var walking: Boolean = false
        private set

    fun push(ax: Float, ay: Float, az: Float, tNs: Long) {
        if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return
        if (lastNs != 0L && tNs <= lastNs) return
        lastNs = tNs

        val norm = sqrt(ax * ax + ay * ay + az * az)
        ring[idx] = norm - 9.81f
        idx = (idx + 1) % ring.size
        if (count < ring.size) count++

        if (count < minSamples) {
            accelStd = 0f
            walking = false
            return
        }

        var sum = 0f
        for (i in 0 until count) sum += ring[i]
        val mean = sum / count
        var sq = 0f
        for (i in 0 until count) {
            val d = ring[i] - mean
            sq += d * d
        }
        accelStd = sqrt(sq / count)
        walking = accelStd > threshold
    }

    fun reset() {
        idx = 0
        count = 0
        lastNs = 0L
        accelStd = 0f
        walking = false
    }
}
