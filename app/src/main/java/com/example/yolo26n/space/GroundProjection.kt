package com.example.yolo26n.space

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * 相机内参。全部单位是「当前输出图像」的像素，不是传感器像素。
 *
 * 为什么不能直接用固定值：fx 随输出分辨率线性变化。同一颗镜头在 640×480 分析流上的
 * fx 是 1280×960 预览上的一半，写死任何一个都会让另一条链路的距离算错 2 倍。
 */
data class CameraIntrinsics(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float
) {
    companion object {

        /**
         * 从 Camera2 的 `LENS_INFO_AVAILABLE_FOCAL_LENGTHS` + `SENSOR_INFO_PHYSICAL_SIZE`
         * 推内参：`fx = f_mm / sensor_w_mm × image_w_px`（小孔成像的相似三角形）。
         *
         * 这两个特性在 `MainActivity.logBackCameras()` 里已经读过了，不需要新权限，
         * 也不用跑标定板——对「2 米内 ±15 cm」这个精度预算够用。
         *
         * ⚠️ 前提是输出图与传感器同宽高比（本项目两条流都是 4:3，满足）。
         * 如果将来改用 16:9 输出，CameraX 会按 FILL 做中心裁剪，此时 fx/fy 的比值会失真，
         * [aspectMismatch] 会返回 true，需要用标定板重算，不能靠这里的结果。
         */
        fun fromSensor(
            focalLengthMm: Float,
            sensorWidthMm: Float,
            sensorHeightMm: Float,
            imageWidth: Int,
            imageHeight: Int
        ): CameraIntrinsics {
            require(sensorWidthMm > 0f && sensorHeightMm > 0f) { "传感器物理尺寸必须为正" }
            require(imageWidth > 0 && imageHeight > 0) { "图像尺寸必须为正" }
            val fx = focalLengthMm / sensorWidthMm * imageWidth
            val fy = focalLengthMm / sensorHeightMm * imageHeight
            return CameraIntrinsics(
                fx = fx,
                fy = fy,
                cx = imageWidth / 2f,
                cy = imageHeight / 2f
            )
        }

        /** 由水平视场角反推 fx：给「只知道 FOV、拿不到焦距」的机型用。fx = (w/2) / tan(FOV/2) */
        fun fromHorizontalFov(hFovDeg: Float, imageWidth: Int, imageHeight: Int): CameraIntrinsics {
            val fx = (imageWidth / 2f) / tan(Math.toRadians(hFovDeg / 2.0)).toFloat()
            return CameraIntrinsics(fx, fx, imageWidth / 2f, imageHeight / 2f)
        }
    }

    /**
     * fx 与 fy 是否已经明显不一致。同宽高比输出时两者应几乎相等；
     * 差得越多说明输出被裁剪或拉伸过，此时距离会系统性偏差，必须先标定。
     */
    fun aspectMismatch(tolerance: Float = 0.05f): Boolean =
        abs(fx - fy) / maxOf(fx, fy) > tolerance

    /**
     * 把内参从**传感器朝向的缓冲区**换算到**摆正后的图像**。
     *
     * 这是本项目最容易静默出错的一处：竖屏手持时 `ImageProxy` 给的是 640×480 的横向
     * 缓冲区，经过 `rotationDegrees = 90` 旋转后才是 480×640 的竖图。
     * 如果拿旋转前的内参去算旋转后坐标，主点会错 80 px、fx/fy 该换的没换，
     * 结果是「框画得对，距离全错」——而且错得很平滑，肉眼看不出来。
     *
     * 坐标约定用连续图像坐标（像素中心在整数位，主点在 W/2），
     * 所以顺时针 90° 的映射是 `(u,v) → (H − v, u)`，不带 −1。
     */
    fun rotated(rotationDegrees: Int, srcWidth: Int, srcHeight: Int): CameraIntrinsics =
        when (((rotationDegrees % 360) + 360) % 360) {
            90 -> CameraIntrinsics(fx = this.fy, fy = this.fx, cx = srcHeight - cy, cy = this.cx)
            180 -> CameraIntrinsics(fx = this.fx, fy = this.fy, cx = srcWidth - cx, cy = srcHeight - cy)
            270 -> CameraIntrinsics(fx = this.fy, fy = this.fx, cx = cy, cy = srcWidth - this.cx)
            else -> this
        }
}

/**
 * 相机在米制空间里的位姿。俯仰角**向下为正**（低头看地 = 正角度）。
 *
 * 挂脖场景下 [pitchDeg] 是唯一的高噪声输入：人走路时胸口有 ±3–5° 的摆动，
 * 而 2 m 处 1° 就值 7.5 cm（见 `GroundProjectionTest`），所以调用方**必须**
 * 低通滤波，并且不能让这里保留"瞬时值"的语义——滤波放在采样侧做。
 */
data class CameraModel(
    val intrinsics: CameraIntrinsics,
    /** 镜头光心离地高度，单位米。挂脖实测约 1.25–1.40，取决于身高和吊绳长度 */
    val mountHeightM: Float,
    val pitchDeg: Float
) {
    val pitchRad: Double = Math.toRadians(pitchDeg.toDouble())
    val sinPitch: Float = sin(pitchRad).toFloat()
    val cosPitch: Float = cos(pitchRad).toFloat()
}

/** 一个像素点落到地面上的结果。lateral 向右为正、向左为负 */
data class GroundPoint(val distanceM: Float, val lateralM: Float)

/**
 * 地面反投影：把「归一化像素坐标」翻译成「米制空间」。
 *
 * 这是整个产品的中枢。检测框只回答"屏幕上有没有东西"，而使用者要的是
 * "在我前面多远、偏左还是偏右、要不要停"——中间缺的就是这一层。
 *
 * 推导（相机坐标系 x 右、y 下、z 前；世界系 Y 向上、地面 Y = -h）：
 * ```
 * 射线  d = ( (u-cx)/fx, (v-cy)/fy, 1 )
 * 光轴下俯 θ  →  竖直方向归一化分量  denom = t_v·cosθ + sinθ
 * 地面交点  t = h / denom
 * 水平距离  s = h · (cosθ − t_v·sinθ) / denom
 * 横向偏移  X = h · t_u / denom
 * ```
 * 与 README 9.7 的 `s = h(cosθ − t·sinθ)/(sinθ + t·cosθ)` 是同一个式子。
 *
 * 三条不能省的使用约束：
 * 1. **底边必须是"接地"的**。栏杆底横杆离地 0.5 m，按底边算出来的距离会系统性偏远；
 *    这类物体要用 [topHeightM] 配合高度判据，不能直接用底边距离。
 * 2. **视界以上的点无解**（denom ≤ 0，射线打到天上），返回 null 而不是 ∞，
 *    否则上层会拿一个巨大数字去做阈值比较。
 * 3. **高度按"同一竖直面的水平距离"算**：竖直物体上所有点在同一水平距离上，
 *    所以用底边算出的 s 就能推顶边的离地高度，不必再解一次三维。
 */
object GroundProjection {

    /** 视界以上的采样点：没有地面交点 */
    private fun denom(v: Float, cam: CameraModel): Float {
        val tv = (v - cam.intrinsics.cy) / cam.intrinsics.fy
        return tv * cam.cosPitch + cam.sinPitch
    }

    /** 竖直距离系数 K = (t_v·cosθ + sinθ) / (cosθ − t_v·sinθ)，即 h / s */
    private fun kFactor(v: Float, cam: CameraModel): Float {
        val tv = (v - cam.intrinsics.cy) / cam.intrinsics.fy
        val d = tv * cam.cosPitch + cam.sinPitch
        return d / (cam.cosPitch - tv * cam.sinPitch)
    }

    /**
     * 单个像素点的水平距离（米）。返回 null 表示落在视界以上。
     * 距离只取决于 v（竖直方向）——这是"地面是水平面"这个假设的直接推论。
     */
    fun distanceAt(v: Float, cam: CameraModel): Float? {
        val d = denom(v, cam)
        if (d <= 1e-4f) return null
        val k = kFactor(v, cam)
        if (k <= 1e-6f) return null
        return cam.mountHeightM / k
    }

    /** 单个像素点的横向偏移（米），右正左负。距离无效时一起返回 null */
    fun lateralAt(u: Float, v: Float, cam: CameraModel): Float? {
        val d = denom(v, cam)
        if (d <= 1e-4f) return null
        val tu = (u - cam.intrinsics.cx) / cam.intrinsics.fx
        return cam.mountHeightM * tu / d
    }

    /**
     * 某个像素点相对于地面的高度（米）。用于判「顶边 0.7–1.2 m = 扶手」这类判据。
     *
     * @param distanceM 该竖直面到相机的水平距离，用同一物体底边的 [distanceAt] 结果传入
     */
    fun heightAboveGround(v: Float, distanceM: Float, cam: CameraModel): Float =
        cam.mountHeightM - distanceM * kFactor(v, cam)

    /**
     * 一个检测框的完整反投影。框用像素坐标，且必须是**摆正后**的整帧坐标。
     *
     * 取底边中点而不是底边任一点：中点最能代表"这个物体挡住了路径的哪个位置"，
     * 而底边两端在斜视角下会被透视拉偏。
     */
    fun projectBox(
        left: Float, top: Float, right: Float, bottom: Float, cam: CameraModel
    ): GroundPoint? {
        val u = (left + right) / 2f
        val s = distanceAt(bottom, cam) ?: return null
        val x = lateralAt(u, bottom, cam) ?: return null
        return GroundPoint(s, x)
    }

    /**
     * 距离的不确定度预算（米/度）。用于回答"这个数字敢不敢播报"。
     *
     * 解析式：`|ds/dθ| = h + s²/h`，随距离平方增长——
     * 1 m 处 3.6 cm/°，2 m 处 7.5 cm/°，3 m 处 14 cm/°。
     * 这就是"2 m 内报数字、3 m 外只报档位"的定量依据，不是拍脑袋。
     */
    fun distanceSensitivityPerDeg(s: Float, h: Float): Float {
        val perRad = h + s * s / h
        return perRad * (Math.PI / 180.0).toFloat()
    }
}
