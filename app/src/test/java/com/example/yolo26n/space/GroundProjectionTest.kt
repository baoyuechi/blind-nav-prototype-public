package com.example.yolo26n.space

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 地面反投影的单测。
 *
 * 这些数字全部可以手算复核——这是刻意的：反投影是整个产品的中枢，
 * 一旦公式错了，后面所有"前方 1.2 米"都是错的，而真机上肉眼很难发现
 * （因为错得很"平滑"）。所以先在这里把坐标系钉死，再上真机标定。
 *
 * 夹具取小米 13 主摄的近似值：640×480 分析流、水平 FOV 约 65° → fx≈500、
 * 挂脖高度 1.35 m。真机上这两个值要换成实测，但公式不变。
 */
class GroundProjectionTest {

    private val intrinsics = CameraIntrinsics(fx = 500f, fy = 500f, cx = 320f, cy = 240f)

    private fun cam(pitchDeg: Float = 0f, h: Float = 1.35f) =
        CameraModel(intrinsics, mountHeightM = h, pitchDeg = pitchDeg)

    /**
     * 正解：给定真实水平距离，反推它落在哪一行像素。
     * 由 K = h/s 解出 t_v = (K·cosθ − sinθ)/(cosθ + K·sinθ)。
     * 测试里用它生成输入，避免"用错误公式验证错误公式"。
     */
    private fun vForDistance(s: Float, cam: CameraModel): Float {
        val k = cam.mountHeightM / s
        val tv = (k * cam.cosPitch - cam.sinPitch) / (cam.cosPitch + k * cam.sinPitch)
        return cam.intrinsics.cy + tv * cam.intrinsics.fy
    }

    private fun assertClose(expected: Float, actual: Float?, tol: Float, msg: String = "") {
        assertTrue("$msg 期望 $expected 实际 $actual", actual != null)
        assertTrue("$msg 期望 $expected 实际 $actual（容差 $tol）", abs(expected - actual!!) <= tol)
    }

    @Test
    fun `水平放置时 距离只取决于竖直像素`() {
        val c = cam(pitchDeg = 0f)
        val v = vForDistance(2f, c)
        assertEquals(577.5f, v, 0.01f) // 手算：240 + 500×1.35/2
        assertClose(2.0f, GroundProjection.distanceAt(v, c), 0.01f, "2 m")
        // 横向偏移不影响距离——这正是"地面是水平面"的直接推论
        assertClose(2.0f, GroundProjection.distanceAt(v, c), 0.01f)
    }

    @Test
    fun `横向偏移按小孔相似三角形给出`() {
        val c = cam(pitchDeg = 0f)
        val v = vForDistance(2f, c)
        // u 偏右 100 px → t_u = 0.2 → X = h·t_u/denom = 1.35×0.2/0.675 = 0.4 m
        assertClose(0.4f, GroundProjection.lateralAt(420f, v, c), 0.005f, "右 0.4 m")
        assertClose(-0.4f, GroundProjection.lateralAt(220f, v, c), 0.005f, "左 0.4 m")
        assertClose(0f, GroundProjection.lateralAt(320f, v, c), 0.005f, "正中")
    }

    @Test
    fun `顶边高度按同一竖直面反推`() {
        val c = cam(pitchDeg = 0f)
        val vBottom = vForDistance(2f, c)
        // 想让顶边离地 0.9 m：height = h − s·t_v → t_v = (1.35−0.9)/2 = 0.225
        val vTop = 240f + 0.225f * 500f
        assertClose(0.9f, GroundProjection.heightAboveGround(vTop, 2f, c), 0.01f, "顶边 0.9 m")
    }

    @Test
    fun `低头时同一行像素对应更近的地面`() {
        val flat = cam(pitchDeg = 0f)
        val down = cam(pitchDeg = 12f)
        val v = vForDistance(2f, down)
        // 生成值与反投影必须自洽：这是对俯仰项符号的严格检查（符号写反会给出 ~0.6 m）
        assertClose(2.0f, GroundProjection.distanceAt(v, down), 0.02f, "低头 12° 自洽")
        // 同一个 v 在平视模型下会算得更远（因为平视时该射线打得更远）
        val flatS = GroundProjection.distanceAt(v, flat)!!
        assertTrue("平视应更远：flat=$flatS down=2.0", flatS > 2.0f)
    }

    @Test
    fun `视界以上返回 null 而不是无穷大`() {
        val c = cam(pitchDeg = 0f)
        assertNull("地平线本身无解", GroundProjection.distanceAt(240f, c))
        assertNull("天空无解", GroundProjection.distanceAt(100f, c))
        // 抬头时整个画面就没有地面了，必须全部 null，否则上层会拿到巨大数字
        val up = cam(pitchDeg = -20f)
        assertNull(GroundProjection.distanceAt(240f, up))
    }

    @Test
    fun `距离对俯仰角的敏感度随距离平方增长`() {
        val h = 1.35f
        // README 9.7 声称 2 m 处 1° ≈ 7.6 cm，这里把它变成可执行断言
        assertClose(0.0753f, GroundProjection.distanceSensitivityPerDeg(2f, h), 0.002f, "2 m")
        assertClose(0.0363f, GroundProjection.distanceSensitivityPerDeg(1f, h), 0.002f, "1 m")
        assertClose(0.1403f, GroundProjection.distanceSensitivityPerDeg(3f, h), 0.003f, "3 m")

        // 这条断言是"2 m 内报数字、3 m 外只报档位"的定量依据
        assertTrue(
            "3 m 处 1° 已超 10 cm，不该报精确数字",
            GroundProjection.distanceSensitivityPerDeg(3f, h) > 0.10f
        )
    }

    @Test
    fun `挂脖摆动的代价 量化报警阈值`() {
        // 人走路时胸口俯仰抖动约 ±3–5°。这是本项目最大的系统性误差源。
        val h = 1.35f
        val errPerDeg = GroundProjection.distanceSensitivityPerDeg(2f, h)
        val errAt2m = errPerDeg * 5f
        assertTrue(
            "2 m 处 ±5° 误差约 ${errAt2m * 100} cm——超过 30 cm，必须靠 IMU 低通滤波压住",
            errAt2m > 0.30f
        )
    }

    @Test
    fun `俯仰角旋转不改变同一物体的距离 自洽性`() {
        // 对一组距离与俯仰角做往返：正解 → 反投影 → 必须回到原值（1% 以内）
        for (pitch in floatArrayOf(-5f, 0f, 5f, 12f, 20f)) {
            val c = cam(pitchDeg = pitch)
            for (s in floatArrayOf(0.6f, 1f, 2f, 3.5f, 6f)) {
                val v = vForDistance(s, c)
                if (v > intrinsics.cy + 4000f || v < intrinsics.cy - 4000f) continue
                assertClose(s, GroundProjection.distanceAt(v, c), s * 0.01f + 0.005f, "pitch=$pitch s=$s")
            }
        }
    }

    @Test
    fun `内参按输出分辨率线性缩放`() {
        // 传感器 1/1.56"：约 7.6 × 5.7 mm，f = 5.4 mm
        val at480 = CameraIntrinsics.fromSensor(5.4f, 7.6f, 5.7f, 640, 480)
        val at960 = CameraIntrinsics.fromSensor(5.4f, 7.6f, 5.7f, 1280, 960)
        assertClose(5.4f / 7.6f * 640f, at480.fx, 0.01f, "640 宽")
        assertClose(at480.fx * 2f, at960.fx, 0.01f, "1280 宽 → fx 翻倍")
        assertTrue("同宽高比不应报警", !at960.aspectMismatch())

        // 16:9 输出会触发裁剪告警——这类结果不能用，必须先标定
        val cropped = CameraIntrinsics.fromSensor(5.4f, 7.6f, 5.7f, 1280, 720)
        assertTrue(cropped.aspectMismatch())
    }

    @Test
    fun `视场角法与焦距法必须互为反函数`() {
        // 两条路给同一台机器，必须能对上：焦距法 → 反算 FOV → 视场角法 → 回到同一个 fx。
        // （不去比较两个"手填的器件参数"是否一致——小米 13 的真实焦距/传感器尺寸
        //   要真机读出来才知道，这里只验证换算链路自洽。）
        val sensor = CameraIntrinsics.fromSensor(5.4f, 7.6f, 5.7f, 640, 480)
        val hFov = Math.toDegrees(2 * kotlin.math.atan(320.0 / sensor.fx)).toFloat()
        val fromFov = CameraIntrinsics.fromHorizontalFov(hFov, 640, 480)
        assertClose(sensor.fx, fromFov.fx, 0.5f, "焦距法 → FOV → 视场角法")

        // 65° @640 → 320/tan(32.5°) ≈ 502.7，与夹具里 fx=500 同量级
        val fov65 = CameraIntrinsics.fromHorizontalFov(65f, 640, 480)
        assertClose(502.7f, fov65.fx, 1f, "FOV 65°")
    }

    @Test
    fun `俯仰角增大时同一像素的横向偏移同比缩小`() {
        val flat = cam(0f)
        val down = cam(15f)
        val v = 400f
        val u = 420f
        val xFlat = GroundProjection.lateralAt(u, v, flat)!!
        val xDown = GroundProjection.lateralAt(u, v, down)!!
        // 低头 → 同一行射线打得更近 → 横向偏移更小（比值 0.844 → 0.475）
        assertTrue("低头后横向偏移应更小：flat=$xFlat down=$xDown", abs(xDown) < abs(xFlat))
        // 注意：X/s 的比值**不是**俯仰不变量（差的那一项是 cosθ − t_v·sinθ），
        // 别把它当成"竖直面假设"的检查——真正的检查在上面那条往返自洽里
    }

    @Test
    fun `projectBox 取底边中点而不是端点`() {
        val c = cam(0f)
        val vBottom = vForDistance(2f, c)
        // 左 220、右 420 → 中点 320（正前方），端点会给出 ±0.4 m
        val g = GroundProjection.projectBox(220f, 300f, 420f, vBottom, c)!!
        assertClose(2.0f, g.distanceM, 0.01f, "距离取底边")
        assertClose(0f, g.lateralM, 0.005f, "横向取中点")
    }
}
