package com.example.yolo26n

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import com.example.yolo26n.space.Attitude
import com.example.yolo26n.space.GaitDetector
import com.example.yolo26n.space.HeadingMath
import com.example.yolo26n.space.HeadingTrack
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 俯仰角估计：相机光轴低于水平面的角度，向下为正。
 *
 * 这是空间层唯一的高噪声输入，也决定了整个距离估计的精度上限——
 * 2 m 处 1° 就是 7.5 cm，而挂脖走路时胸口有 ±3–5° 的摆动（2 m 处 ±38 cm）。
 * 所以这里不是"读个传感器就完事"，重点全在**滤波**和**抖动度量**上。
 *
 * 为什么同时挂两个传感器：
 * - `TYPE_GAME_ROTATION_VECTOR`：陀螺仪 + 加速度计融合，**不含磁力计**。
 *   不用 `TYPE_ROTATION_VECTOR` 是因为靠金属栏杆/钢门时磁力计会被干扰（README 9.7 已记）。
 * - `TYPE_ACCELEROMETER`：直接给重力方向，无漂移、无融合延迟，但会被走路的竖直加速度污染。
 *
 * 两个估计在真机上的差值本身就是有用信息：静止时应几乎重合，走路时会分叉。
 * 所以这里把两者都暴露出来打日志，用实测决定信谁，而不是拍脑袋选一个。
 */
class ImuPitch(context: Context, private val tauSec: Float = 0.5f) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gameSensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** 融合后的俯仰角（度，向下为正）。滤波后，供 CameraModel 使用 */
    @Volatile
    var pitchDeg: Float = 0f
        private set

    /** 陀螺仪融合的原始值（未滤波），用于观察滤波效果 */
    @Volatile
    var rawGameDeg: Float = 0f
        private set

    /** 重力方向的原始值（未滤波） */
    @Volatile
    var rawAccelDeg: Float = 0f
        private set

    /**
     * 最近 1.5 s 内原始俯仰角的标准差（度）。
     * 走路时这个值会明显高于静止；空间层据此决定"敢不敢报米数"。
     */
    @Volatile
    var jitterDeg: Float = 0f
        private set

    @Volatile
    var ready: Boolean = false
        private set

    // ---- 航向（2026-11-25 新增，服务 veering 引导）----
    // 与 pitch 共用同一支四元数：pitch 用它的竖直分量，航向用水平分量，互不影响。

    private val heading = HeadingTrack()
    private val gait = GaitDetector()
    private var lastHeadingNs = 0L

    /** 未滤波的航向，仅供日志/CSV 对照 */
    @Volatile
    var rawYawDeg: Float = Float.NaN
        private set

    /** 滤波后的航向，顺时针（向右）为正。NaN = 尚无样本 */
    @Volatile
    var yawDeg: Float = Float.NaN
        private set

    /** 当前姿态是否足以给出可信航向（pitch > 60° 时为 false） */
    @Volatile
    var yawValid: Boolean = false
        private set

    /** 角速度，°/s。用于判断"正在转弯"以及日志 */
    @Volatile
    var yawRateDegPerSec: Float = 0f
        private set

    /** 是否在走（去重力加速度模长的 2 s 标准差 > 0.4） */
    @Volatile
    var walking: Boolean = false
        private set

    /** 去重力加速度模长的标准差，日志与 CSV 用 */
    @Volatile
    var gaitStd: Float = 0f
        private set

    /** 锁定的参考航向；null = 未锁定。给日志/CSV 用，不参与判决 */
    @Volatile
    var headingLockDeg: Float? = null
        private set

    val hasGameSensor: Boolean = gameSensor != null

    private var lastGameNs = 0L
    private var lastAccelNs = 0L
    private var emaGame = Float.NaN
    private var emaAccel = Float.NaN

    /** 抖动统计用的环形缓冲（原始 game 值 + 相邻采样去重） */
    private val ring = FloatArray(48)
    private val ringNs = LongArray(48)
    private var ringHead = 0
    private var ringCount = 0

    fun start() {
        // SENSOR_DELAY_GAME = 20 ms；采样比分析帧率（6 FPS）高得多，滤波才有素材
        gameSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        accelSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        Log.i(
            TAG,
            "IMU 启动：game=${gameSensor != null} accel=${accelSensor != null} tau=${tauSec}s"
        )
    }

    fun stop() = sm.unregisterListener(this)

    /** 切模型 / 重建相机后调用，避免沿用上一段运动状态 */
    fun resetFilter() {
        emaGame = Float.NaN
        emaAccel = Float.NaN
        ringCount = 0
        ringHead = 0
        jitterDeg = 0f
        heading.reset()
        gait.reset()
        rawYawDeg = Float.NaN
        yawDeg = Float.NaN
        yawValid = false
        yawRateDegPerSec = 0f
        walking = false
        gaitStd = 0f
        headingLockDeg = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                // 四元数 → 设备 -Z 轴（后摄光轴）的俯仰角；符号约定与陷阱见 Attitude
                val deg = Attitude.pitchDegFromQuaternion(
                    event.values[0], event.values[1], event.values[2], event.values[3]
                )

                rawGameDeg = deg
                emaGame = ema(emaGame, deg, event.timestamp, lastGameNs)
                lastGameNs = event.timestamp
                pitchDeg = emaGame
                pushSample(deg, event.timestamp)
                ready = true

                // 同一帧四元数再解一次水平航向。pitch 那三行不动 —— 它们是另一件事。
                val h = HeadingMath.fromQuaternion(
                    event.values[0], event.values[1], event.values[2], event.values[3]
                )
                if (h != null) {
                    heading.push(h.yawDeg, h.horizNorm, event.timestamp)
                    lastHeadingNs = event.timestamp
                    rawYawDeg = h.yawDeg
                    yawDeg = heading.yawDeg
                    yawValid = h.valid && heading.valid
                    yawRateDegPerSec = heading.yawRateDegPerSec
                } else {
                    yawValid = false
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                val deg = Attitude.pitchDegFromAccel(
                    event.values[0], event.values[1], event.values[2]
                ) ?: return
                rawAccelDeg = deg
                emaAccel = ema(emaAccel, deg, event.timestamp, lastAccelNs)
                lastAccelNs = event.timestamp
                gait.push(
                    event.values[0], event.values[1], event.values[2], event.timestamp
                )
                walking = gait.walking
                gaitStd = gait.accelStd
                // 没有 game 传感器时才用加速度计顶班
                if (gameSensor == null) {
                    pitchDeg = emaAccel
                    ready = true
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * 一阶低通：alpha 由**实际采样间隔**算，而不是固定系数。
     * 固定 alpha 在传感器换速率时会改变截止频率，表现为"静止时抖动突然变大"这类怪现象。
     */
    private fun ema(prev: Float, cur: Float, nowNs: Long, lastNs: Long): Float {
        if (prev.isNaN()) return cur
        val dt = if (lastNs == 0L) 0.02f else ((nowNs - lastNs).coerceIn(1_000_000L, 200_000_000L) / 1e9f)
        val alpha = (dt / (tauSec + dt)).coerceIn(0.01f, 1f)
        return prev + alpha * (cur - prev)
    }

    private fun pushSample(deg: Float, ns: Long) {
        ring[ringHead] = deg
        ringNs[ringHead] = ns
        ringHead = (ringHead + 1) % ring.size
        if (ringCount < ring.size) ringCount++

        // 1.5 s 窗口内的标准差
        val cutoff = ns - 1_500_000_000L
        var n = 0
        var sum = 0f
        var sum2 = 0f
        for (i in 0 until ringCount) {
            val idx = (ringHead - 1 - i + ring.size) % ring.size
            if (ringNs[idx] < cutoff) break
            n++
            sum += ring[idx]
            sum2 += ring[idx] * ring[idx]
        }
        if (n < 4) {
            jitterDeg = 0f
            return
        }
        val mean = sum / n
        val varr = (sum2 / n - mean * mean).coerceAtLeast(0f)
        jitterDeg = sqrt(varr)
    }

    /**
     * 当前是否"稳得住"。空间层用它决定能不能报米数：
     * 抖动大时 2 m 处的误差可能超过 30 cm，那时报"1.2 米"是假精确。
     */
    /**
     * 以最近 1 s 的中位数为参考航向。
     *
     * @return false = 此刻不可锁（正在转弯 / 姿态不可信 / 样本不足）。调用方必须给出可感知的失败反馈。
     */
    fun lockHeading(): Boolean {
        if (lastHeadingNs == 0L) return false
        val ok = heading.lockNow(lastHeadingNs)
        headingLockDeg = heading.lockDeg
        return ok
    }

    fun clearHeadingLock() {
        heading.clearLock()
        headingLockDeg = null
    }

    val hasHeadingLock: Boolean get() = heading.hasLock

    /** 当前航向 − 锁定航向（顺时针为正）。null = 未锁定 */
    fun headingErrDeg(): Float? = heading.errDeg()

    fun isStable(maxJitterDeg: Float = 1.5f): Boolean = ready && jitterDeg <= maxJitterDeg

    /** 一行可读状态，给日志和屏幕角标用 */
    fun describe(): String = String.format(
        java.util.Locale.US,
        "pitch=%.1f° game=%.1f° accel=%.1f° jitter=%.2f° %s",
        pitchDeg, rawGameDeg, rawAccelDeg, jitterDeg, if (hasGameSensor) "grv" else "accel-only"
    )

    /** 两个估计分叉的程度——静止时应该很小，走路时会变大，真机上靠它决定信谁 */
    fun divergenceDeg(): Float = if (hasGameSensor && ready) abs(rawGameDeg - rawAccelDeg) else 0f

    private companion object {
        const val TAG = "Yolo26"
    }
}
