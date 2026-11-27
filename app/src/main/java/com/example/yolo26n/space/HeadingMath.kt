package com.example.yolo26n.space

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 从姿态四元数取「设备 −Z 轴（光轴 / 身体朝向）的水平航向」。
 *
 * 为什么单独一个文件而不是塞进 [Attitude]：`Attitude` 的既有函数被 45 条单测锁着，
 * 新增航向不应该让那些断言承担回归风险。这里只做纯算术，可 JVM 直测。
 *
 * ## 与 Attitude 的关系（同一套取法，不是另一套）
 *
 * `Attitude.pitchDegFromQuaternion` 用的是旋转矩阵第三列（设备 +Z 的像），因为光轴是 −Z：
 *
 * ```
 * R02 = 2(xz + wy)
 * R12 = 2(yz − wx)
 * R22 = 1 − 2(x² + y²)      // 现有代码里叫 camAxisZ
 * f   = (−R02, −R12, −R22)  // 光轴在世界系的方向
 * pitch = asin(−f_z) = asin(R22)
 * ```
 *
 * 这里补上水平分量：`yaw = atan2(f_x, f_y)`，世界系取 ENU（X 东、Y 北、Z 上），
 * 所以**顺时针（向右转）为正**。
 *
 * ## 三条必须知道的推论
 *
 * 1. **绕光轴滚转不影响航向**：绕自身 Z 转，f 不变。胸挂手机随呼吸/步态滚转 ±5°，
 *    航向不受污染——这正是不用设备 +X 轴、而用 −Z 的原因。
 * 2. **俯仰只放大噪声，不引入偏差**：水平投影长度是 cos(pitch)，角度本身不变，
 *    但四元数噪声被放大 1/cos(pitch) 倍（45° → ×1.41，60° → ×2.0）。
 *    所以 [MIN_HORIZ_NORM] 以下判无效、不许锁定。
 * 3. **`TYPE_GAME_ROTATION_VECTOR` 的 0° 是任意参考**（无磁力计），绝对方位没有意义，
 *    只能用于差值 `wrap180(yaw − lock)`。漂移问题见 [HeadingTrack] 的注释。
 */
object HeadingMath {

    /**
     * 水平投影长度的下限。0.5 ≈ cos(60°)。
     *
     * 低于它意味着光轴与水平面夹角超过 60°（挂脖过低、或手机平放在桌上），
     * 此时 yaw 的噪声被放大两倍以上，锁航向会锁到一个抖动的值上。
     */
    const val MIN_HORIZ_NORM: Float = 0.5f

    /** 一帧的姿态解算结果 */
    data class Heading(
        /** 顺时针为正，[-180, 180)；参考零点由传感器决定，无绝对意义 */
        val yawDeg: Float,
        /** |cos(pitch)|，1 = 完全水平，0 = 垂直向下 */
        val horizNorm: Float,
        /** pitch（度），向下为正，与 Attitude 同一约定，仅用于日志 */
        val pitchDeg: Float
    ) {
        /** 是否可用于航向比较与锁定 */
        val valid: Boolean get() = horizNorm >= MIN_HORIZ_NORM
    }

    /**
     * @param x/y/z/w Android `SensorEvent.values` 顺序（w 在最后）
     * @return null 表示四元数退化（全零或非有限），调用方应视为「本帧无效」
     */
    fun fromQuaternion(x: Float, y: Float, z: Float, w: Float): Heading? {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !w.isFinite()) return null
        val norm = sqrt(x * x + y * y + z * z + w * w)
        if (norm < 1e-6f) return null
        // 归一化：传感器通常已归一，但个别机型有 0.1% 量级偏差，不影响角度却让断言难写
        val nx = x / norm
        val ny = y / norm
        val nz = z / norm
        val nw = w / norm

        val r02 = 2f * (nx * nz + nw * ny)
        val r12 = 2f * (ny * nz - nw * nx)
        val r22 = 1f - 2f * (nx * nx + ny * ny)

        val fx = -r02
        val fy = -r12
        val horiz = sqrt(fx * fx + fy * fy)

        // pitch 与 Attitude 逐字一致：asin(-camAxisZ) = asin(-R22)
        val pitch = Math.toDegrees(
            kotlin.math.asin((-r22).coerceIn(-1f, 1f).toDouble())
        ).toFloat()

        // 光轴几乎垂直（平放/朝下）时 atan2 的分母接近 0，角度完全不可信
        val yaw = if (horiz < 1e-4f) 0f
        else Math.toDegrees(atan2(fx.toDouble(), fy.toDouble())).toFloat()

        return Heading(wrap180(yaw), horiz, pitch)
    }

    /** 把角度折到 [-180, 180)。**先 wrap 再运算**，否则跨 ±180 会算出 358° 的假偏差 */
    fun wrap180(deg: Float): Float {
        if (!deg.isFinite()) return 0f
        var d = deg % 360f
        if (d >= 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    /** 两个角之间的最短弧差，结果在 [-180, 180) */
    fun deltaDeg(from: Float, to: Float): Float = wrap180(to - from)

    /** 角度差的绝对值 */
    fun absDelta(from: Float, to: Float): Float = abs(deltaDeg(from, to))
}
