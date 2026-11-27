package com.example.yolo26n.space

import kotlin.math.asin
import kotlin.math.sqrt

/**
 * 姿态 → 俯仰角。抽出来是纯函数，因为这里有一个**极其隐蔽**的符号陷阱：
 *
 * 四元数给的是"设备 −Z 轴（后摄光轴）在世界系里的方向"，相机朝下时它的 Z 分量是 **−1**；
 * 而本项目约定"向下为正"，所以要取反。写反了不会崩、不会报错，只会让俯仰角整体镜像——
 * 平视时看起来正常（0° 附近不敏感），低头看地时距离仍然是正数，肉眼几乎抓不到。
 *
 * 真机实测抓法：同时读陀螺仪融合与加速度计，两路相差 176° 就说明符号反了（2026-11-01 实测）。
 * 世界系为 Android 约定的 ENU（Z 向上）。
 */
object Attitude {

    /**
     * `TYPE_GAME_ROTATION_VECTOR` 的四元数 → 俯仰角（度，相机光轴低于水平为正）。
     *
     * @param x/y/z/w 四元数分量，`values[3]` 是 w
     */
    fun pitchDegFromQuaternion(x: Float, y: Float, z: Float, w: Float): Float {
        // R·(0,0,−1) 的 Z 分量：−(1 − 2(x²+y²)) = 2(x²+y²) − 1
        // 单位四元数（设备系 = 世界系，屏幕朝上）→ −1 → 光轴朝正下方
        val camAxisZ = 2f * (x * x + y * y) - 1f
        return radToDeg(asin((-camAxisZ).coerceIn(-1f, 1f)))
    }

    /**
     * 加速度计读数 → 俯仰角。静止时读数方向就是"向上"，所以相机朝下时 az/|a| → +1。
     * 不需要磁力计，因此不受附近金属影响；代价是会被走路时的竖直加速度污染。
     */
    fun pitchDegFromAccel(ax: Float, ay: Float, az: Float): Float? {
        val norm = sqrt(ax * ax + ay * ay + az * az)
        if (norm < 1e-3f) return null
        return radToDeg(asin((az / norm).coerceIn(-1f, 1f)))
    }

    private fun radToDeg(rad: Float): Float = Math.toDegrees(rad.toDouble()).toFloat()
}
