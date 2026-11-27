package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * 俯仰角换算的单测。
 *
 * 这一组测试的存在理由是一次真机事故：四元数公式的符号写反，`game` 报 −88.2°、
 * `accel` 报 +88.2°，两路差 176°。符号错不会崩、不会报错，只会让距离整体镜像，
 * 而且在平视时（0° 附近）几乎看不出来——不写成断言就只能靠运气发现。
 *
 * 约定：**相机光轴低于水平面为正**。手机屏幕朝上平放桌面 = 相机朝正下方 = +90°。
 */
class AttitudeTest {

    /** 绕设备 X 轴转 angleDeg 对应的四元数（X 轴 = 屏幕横轴，绕它转就是抬头/低头） */
    private fun rotX(angleDeg: Float): FloatArray {
        val half = Math.toRadians(angleDeg / 2.0)
        return floatArrayOf(sin(half).toFloat(), 0f, 0f, cos(half).toFloat())
    }

    @Test
    fun `屏幕朝上平放时相机朝正下方 应为正九十度`() {
        // 单位四元数 = 设备系与世界系重合 = 屏幕朝上 → 后摄指向地面
        assertEquals(90f, Attitude.pitchDegFromQuaternion(0f, 0f, 0f, 1f), 0.01f)
        assertEquals(90f, Attitude.pitchDegFromAccel(0f, 0f, 9.81f)!!, 0.01f)
    }

    @Test
    fun `屏幕朝下时相机朝天 应为负九十度`() {
        assertEquals(-90f, Attitude.pitchDegFromAccel(0f, 0f, -9.81f)!!, 0.01f)
    }

    @Test
    fun `竖直手持时相机水平 应为零度`() {
        // 手机竖直立起（屏幕朝向人），重力沿设备 +y → 相机水平前视
        assertEquals(0f, Attitude.pitchDegFromAccel(0f, 9.81f, 0f)!!, 0.01f)
        // 从平放绕 X 轴抬 90° 就是竖直，两条路必须一致
        val q = rotX(-90f)
        assertEquals(
            "四元数与加速度计在竖直位姿下必须一致",
            0f, Attitude.pitchDegFromQuaternion(q[0], q[1], q[2], q[3]), 0.5f
        )
    }

    @Test
    fun `低头四十五度时两路估计一致`() {
        // 从平放（+90）往下抬头 45° → 45°
        val q = rotX(-45f)
        val fromQ = Attitude.pitchDegFromQuaternion(q[0], q[1], q[2], q[3])
        assertEquals(45f, fromQ, 0.5f)
        // 加速度计在同一姿态下："向上"= Rᵀ·(0,0,1) = (0, −sin45°, cos45°)
        val fromA = Attitude.pitchDegFromAccel(
            0f,
            -9.81f * sin(Math.toRadians(45.0)).toFloat(),
            9.81f * cos(Math.toRadians(45.0)).toFloat()
        )
        assertEquals("两路必须吻合（这正是抓符号错误的手段）", fromQ, fromA!!, 0.5f)
    }

    @Test
    fun `符号不能镜像 低头的俯仰角必须大于零`() {
        // 这条是事故的直接形式化：镜像后会得到 -45，而距离计算仍会给出一个正数
        val q = rotX(-45f)
        assertTrue(
            "低头必须是正值，得到 ${Attitude.pitchDegFromQuaternion(q[0], q[1], q[2], q[3])}",
            Attitude.pitchDegFromQuaternion(q[0], q[1], q[2], q[3]) > 0f
        )
    }

    @Test
    fun `零向量不产生 NaN`() {
        assertNull(Attitude.pitchDegFromAccel(0f, 0f, 0f))
    }

    @Test
    fun `画面朝上但设备侧倾不影响俯仰角的量级`() {
        // 绕 Z 轴转（roll）不该改变光轴与水平面的夹角
        val roll = Math.toRadians(30.0)
        val q = floatArrayOf(0f, 0f, sin(roll / 2).toFloat(), cos(roll / 2).toFloat())
        assertEquals(90f, Attitude.pitchDegFromQuaternion(q[0], q[1], q[2], q[3]), 0.01f)
    }
}
