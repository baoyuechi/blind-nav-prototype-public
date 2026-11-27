package com.example.yolo26n.capture

import android.graphics.Bitmap
import com.example.yolo26n.space.CameraIntrinsics
import java.io.Closeable

/**
 * 帧是从哪来的。加 ARCore 之后，同一个管线要能吃两种来源的帧。
 */
enum class SourceKind { CAMERAX, ARCORE, REPLAY }

/**
 * 这个帧源能提供什么。UI/判决层据此决定"要不要显示距离""要不要给厘米数"。
 *
 * 现在只有 CameraX 一个实现（无深度、无位姿），但字段先留着：
 * 加 ARCore 时不必再改一遍所有调用点。
 */
data class SourceCapabilities(
    /** 是否有逐像素深度。false 时 `Frame.depth` 恒为 null */
    val hasDepth: Boolean = false,
    /** 是否有重力对齐的米制位姿。有它就能自动标定 mountHeightM */
    val hasMetricPose: Boolean = false,
    /** 相机采集帧率范围（能量化"省电天花板"）；ARCore 常为 30..30 */
    val cameraFpsRange: IntRange? = null,
    val note: String = ""
)

/**
 * 帧源的可调配置。
 *
 * 为什么不直接暴露各个 setter：CameraX 认这些参数，ARCore 大多不认（它自己管帧率）。
 * 用一个对象传，实现方各自忽略不支持的字段，调用方不必分情况。
 */
data class SourceConfig(
    /** 分析侧目标帧率（丢帧在这里做，丢之前不做任何转换） */
    val targetFps: Int = 6,
    /** 是否用超广角镜头（仅 CameraX） */
    val ultrawide: Boolean = false,
    /**
     * 用前置摄像头（仅 CameraX）。
     *
     * 超广角在多数机型上被厂商对第三方隐藏（小米 13 实测只暴露 1 颗后摄），
     * 所以 UI 上不再拿"切超广角"当按钮，改成前后摄切换——这个是所有机器都有的能力。
     */
    val frontCamera: Boolean = false,
    /**
     * 分析流宽度（4:3，高度 = 宽 × 3/4）。默认 640。
     *
     * 提到 1280 的意义：分割模型吃 512×512，源越大 → 降采样时的抗混叠越好、
     * 夜间噪点被平均得更干净。代价是 YUV→Bitmap 的像素数变 4 倍。
     * 命令行 `--ei anres 1280` 可覆盖，用来 A/B。
     */
    val analysisWidth: Int = 640,
    /** 相机采集帧率（仅 CameraX，靠 AE 目标帧率区间压） */
    val captureFps: Int = 15,
    /**
     * 物理子相机 id（仅 CameraX）。null = 走逻辑相机的默认镜头。
     *
     * 为什么需要它：小米这类 ROM 对第三方只暴露**逻辑相机**，
     * `getCameraIdList()` 里看不到超广角/长焦；但逻辑相机的
     * `android.logicalMultiCamera.physicalIds` 会列出自己的物理子相机 id，
     * `Camera2Interop.setPhysicalCameraId()` 可以要求其中一个出流。
     * 厂商可以忽略或拒绝，所以这是"能不能用"要靠实测的开关，不是稳定 API。
     */
    val physicalCameraId: String? = null
)

enum class SourceError {
    NOT_INSTALLED,
    NOT_CAPABLE,
    DEPTH_UNSUPPORTED,
    CAMERA_IN_USE,
    SESSION_LOST,
    TRACKING_LOST,
    INTERNAL
}

/**
 * 一帧。
 *
 * 关键设计：**`bitmap` 已经是按旋转角摆正的整帧**（等价于原 `analyze()` 里的 `upright`），
 * 所以下游（检测、叠加、存图）完全不需要知道相机是怎么转的。
 * `rotationDegrees` 与 `srcWidth/srcHeight` 仍保留，因为内参换算要用"旋转前"的坐标系
 * （见 [CameraIntrinsics.rotated]）。
 *
 * **必须 close**。背后的 `ImageProxy` 不关会让管线饿死（黑屏、冻结、日志断流）。
 * 关闭责任人是持有者：谁从 [FrameSource] 拿到它，谁负责在 `finally` 里关。
 */
class Frame(
    /** 已摆正的整帧。生命周期由 [releaser] 管理，不要单独 recycle */
    val bitmap: Bitmap,
    /** 旋转前的缓冲尺寸——内参必须按这个坐标系算 */
    val srcWidth: Int,
    val srcHeight: Int,
    /** 原始缓冲区的旋转角（0/90/180/270） */
    val rotationDegrees: Int,
    /**
     * 已表达在「摆正后坐标系」里的内参。
     * null 表示这一帧拿不到内参（读不到焦距/传感器尺寸）→ 米制距离不可用，只画框。
     */
    val intrinsics: CameraIntrinsics?,
    /** 单调时钟（ns），与 [System.nanoTime] 同基准 */
    val timestampNs: Long,
    val source: SourceKind,
    /** 释放底层资源：位图回收 + ImageProxy.close()。由帧源提供 */
    private val releaser: () -> Unit
) : Closeable {

    private var closed = false

    /** 幂等。重复调用是安全的——调用方可能既有 `finally` 又有异常分支 */
    override fun close() {
        if (closed) return
        closed = true
        releaser()
    }
}
