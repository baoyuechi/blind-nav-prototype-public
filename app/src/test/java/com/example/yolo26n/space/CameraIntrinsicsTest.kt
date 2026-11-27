package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内参的单测。夹具用**小米 13 后置主摄的实测值**（不是估计值）：
 *
 * ```
 * adb shell dumpsys media.camera
 *   android.lens.info.availableFocalLengths = 5.43 mm
 *   android.sensor.info.physicalSize        = 8.192 × 6.144 mm   (精确 4:3)
 *   android.sensor.info.pixelArraySize      = 4096 × 3072
 * ```
 * → 640 宽分析流上 fx = fy = 5.43/8.192 × 640 = 424.3
 * → 水平视场角 2·atan(8.192/(2×5.43)) = 74.06°，与 README 记的 74° 对得上。
 */
class CameraIntrinsicsTest {

    private val focalMm = 5.43f
    private val sensorW = 8.192f
    private val sensorH = 6.144f

    @Test
    fun `真机参数给出的内参与实测视场角一致`() {
        val k = CameraIntrinsics.fromSensor(focalMm, sensorW, sensorH, 640, 480)
        assertEquals(424.219f, k.fx, 0.01f)
        assertEquals(424.219f, k.fy, 0.01f)
        assertFalse("原生 4:3，不该报警", k.aspectMismatch())

        val hFov = Math.toDegrees(2 * kotlin.math.atan(sensorW / (2.0 * focalMm))).toFloat()
        assertEquals(74.06f, hFov, 0.1f)

        // 视场角法必须能反推回同一个 fx（这条在真 bug 出现前是失败的）
        val back = CameraIntrinsics.fromHorizontalFov(hFov, 640, 480)
        assertEquals(k.fx, back.fx, 1f)
    }

    @Test
    fun `竖屏旋转后主点必须换轴`() {
        val src = CameraIntrinsics.fromSensor(focalMm, sensorW, sensorH, 640, 480)
        val up = src.rotated(90, 640, 480)
        // 旋转后是 480×640，主点在新图正中
        assertEquals(240f, up.cx, 0.01f)
        assertEquals(320f, up.cy, 0.01f)
        // fx/fy 相等时看不出来，所以下面单独测不等的情况
        assertEquals(src.fx, up.fx, 0.01f)
    }

    @Test
    fun `旋转时 fx 与 fy 必须互换`() {
        // 构造一个 fx≠fy 的内参（模拟被裁剪/拉伸过的输出）
        val src = CameraIntrinsics(fx = 400f, fy = 500f, cx = 320f, cy = 240f)
        val up = src.rotated(90, 640, 480)
        assertEquals("旋转后 x 方向用原来的 fy", 500f, up.fx, 0.01f)
        assertEquals("旋转后 y 方向用原来的 fx", 400f, up.fy, 0.01f)
        assertEquals(240f, up.cx, 0.01f) // 原 cy
        assertEquals(320f, up.cy, 0.01f) // 原 cx
    }

    @Test
    fun `270 度与 90 度结果对称`() {
        val src = CameraIntrinsics.fromSensor(focalMm, sensorW, sensorH, 640, 480)
        val a = src.rotated(90, 640, 480)
        val b = src.rotated(270, 640, 480)
        assertEquals(a.cx, b.cx, 0.01f)
        assertEquals(a.cy, b.cy, 0.01f)
        assertEquals(a.fx, b.fx, 0.01f)
    }

    @Test
    fun `180 度只翻主点不换轴`() {
        val src = CameraIntrinsics(fx = 400f, fy = 400f, cx = 320f, cy = 240f)
        val up = src.rotated(180, 640, 480)
        assertEquals(320f, up.cx, 0.01f)
        assertEquals(240f, up.cy, 0.01f)
        assertEquals(400f, up.fx, 0.01f)
    }

    @Test
    fun `旋转后相对主点的偏移必须按顺时针 90 度旋转`() {
        // ⚠️ 注意这里**不能**测"同一像素在旋转前后投影出同样的距离"——
        // 那是错的：竖屏时传感器的 v 轴指向侧面，地面反投影公式只在地面重力对齐的
        // 坐标系里成立（竖屏下就是摆正后的那张图）。真正要保证的是"偏移量正确旋转"，
        // 之后所有几何都在摆正后的坐标系里算。
        val src = CameraIntrinsics.fromSensor(focalMm, sensorW, sensorH, 640, 480)
        val up = src.rotated(90, 640, 480)

        for (u in floatArrayOf(200f, 320f, 500f)) {
            for (v in floatArrayOf(150f, 240f, 400f)) {
                val duSrc = u - src.cx
                val dvSrc = v - src.cy

                val uUp = 480f - v
                val vUp = u
                val duUp = uUp - up.cx
                val dvUp = vUp - up.cy

                assertEquals("du 旋转 u=$u v=$v", -dvSrc, duUp, 0.01f)
                assertEquals("dv 旋转 u=$u v=$v", duSrc, dvUp, 0.01f)
            }
        }
    }

    @Test
    fun `真机上 2 米处底边落在预期像素行`() {
        // 竖屏：480×640，主点 (240,320)，f=424.3
        val k = CameraIntrinsics.fromSensor(focalMm, sensorW, sensorH, 640, 480).rotated(90, 640, 480)
        val cam = CameraModel(k, 1.35f, 0f)
        val v = 320f + (1.35f / 2f) * k.fy
        assertEquals(606.4f, v, 0.5f)
        assertEquals(2.0f, GroundProjection.distanceAt(v, cam)!!, 0.01f)
        assertTrue("2 m 处底边应在画面下部", v > 320f)
    }
}
