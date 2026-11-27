package com.example.yolo26n.capture

import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.example.yolo26n.space.CameraIntrinsics
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.atan

/**
 * CameraX 帧源。
 *
 * 这份代码是从 `MainActivity` 原样搬出来的（startCamera / buildAnalysis / analyze 的取帧部分），
 * 行为与搬迁前逐行等价——包括那些看似啰嗦的注释，它们记录的是真机踩过的坑。
 *
 * 与 ARCore 的关键差异（决定了两者不能共存）：
 * 这里能通过 `unbind(preview)` 真正停掉一条渲染通路，这是黑屏省电（发光面积 92%→0.35%）的来源。
 */
class CameraXFrameSource(
    private val activity: ComponentActivity,
    private val previewView: PreviewView,
    private val analysisExecutor: Executor
) : FrameSource {

    override val kind: SourceKind = SourceKind.CAMERAX

    @Volatile
    override var capabilities = SourceCapabilities(note = "CameraX 1.4.1 · 单目 · 无深度")
        private set

    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null

    private var listener: FrameSource.Listener? = null
    private var camerasLogged = false
    private var ultrawideForcedOff = false

    /** 逻辑后摄的物理子相机里，焦距明显更短的那颗（小米 13 上是 "2"，1.906 mm） */
    @Volatile
    private var ultrawidePhysicalId: String? = null

    @Volatile
    private var ultrawideProbed = false

    /** 最近一次告知 CameraX 的显示方向；-1 表示还没设过 */
    @Volatile
    private var lastRotation = -1

    @Volatile
    private var config = SourceConfig()

    /** 节流用；只在分析线程读写 */
    private var lastFrameNs = 0L

    /**
     * 分析帧率自适应：外部注入「当前运动量 0..1」（由 `AnalysisRate.motionLevel` 算出）。
     *
     * **null = 固定帧率**，此时走原来的常数节流分支，行为与加这个功能之前逐行等价。
     * 这是刻意的：自适应是实验特性，默认不改变演示基线。
     */
    @Volatile
    var motionSource: (() -> Float)? = null

    /** 自适应帧率器；每次 bind 重建（采集帧率可能变，cap 要跟着变） */
    @Volatile
    private var rate: AnalysisRate? = null

    /** 当前目标分析帧率，0 = 未启用自适应。给日志/状态用 */
    @Volatile
    var currentFps: Float = 0f
        private set

    private var lastRateLogNs = 0L

    /** 相机硬件参数，绑定后从 CameraCharacteristics 读一次 */
    @Volatile
    private var focalMm = 0f

    @Volatile
    private var sensorWidthMm = 0f

    @Volatile
    private var sensorHeightMm = 0f

    /**
     * 屏幕方向变了。**用 case 不重建 Activity 时必须显式调**，否则 CameraX 的
     * targetRotation 停在旧值，imageInfo.rotationDegrees 给出错值——表现为整帧被转
     * 180°、框退化成贯穿画面的竖线（第一版踩过）。
     */
    fun onDisplayRotationChanged(rotation: Int) {
        if (rotation == lastRotation) return
        lastRotation = rotation
        runCatching {
            preview?.targetRotation = rotation
            analysis?.targetRotation = rotation
        }.onFailure { Log.w(TAG, "设 targetRotation 失败：${it.message}") }
        Log.i(TAG, "显示方向 → targetRotation=$rotation")
    }

    override fun configure(config: SourceConfig) {
        this.config = config
    }

    override fun start(listener: FrameSource.Listener) {
        this.listener = listener
        ultrawideForcedOff = false
        val cfg0 = config
        val providerFuture = ProcessCameraProvider.getInstance(activity)
        providerFuture.addListener({
            try {
                val p = providerFuture.get()
                val backCount = if (!camerasLogged) {
                    logBackCameras(p).also { camerasLogged = true }
                } else {
                    p.availableCameraInfos.count { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                }

                // 超广角有两种拿法：独立的 CameraX 相机（backCount>=2），或逻辑相机背后的
                // 物理子相机（厂商隐藏时唯一的路）。必须在 bind 之前定下来。
                val ultraPhys = probeUltrawide(p)
                var cfg = cfg0
                if (cfg.ultrawide) {
                    when {
                        ultraPhys != null -> cfg = cfg.copy(physicalCameraId = ultraPhys)
                        backCount < 2 -> {
                            cfg = cfg.copy(ultrawide = false)
                            ultrawideForcedOff = true
                        }
                    }
                }

                val pvBuilder = Preview.Builder()
                    .setResolutionSelector(ratio4x3Selector())
                // 只有显式指定物理相机时才加这一句；默认路径与原来完全一致
                cfg.physicalCameraId?.let {
                    Camera2Interop.Extender(pvBuilder).setPhysicalCameraId(it)
                }
                val pv = pvBuilder.build()
                    .apply { setSurfaceProvider(previewView.surfaceProvider) }

                val an = buildAnalysis(cfg)

                // 首帧就按当前显示方向取景（不重建 Activity 时这条尤其重要）
                val rot0 = previewView.display?.rotation ?: android.view.Surface.ROTATION_0
                pv.targetRotation = rot0
                an.targetRotation = rot0
                lastRotation = rot0

                // 自适应帧率的采集上限 = 本次 bind 的采集帧率；换镜头重建时要跟着换
                rate = AnalysisRate(capFps = cfg.captureFps.toFloat())
                currentFps = 0f

                provider = p
                preview = pv
                analysis = an

                p.unbindAll()
                val camera = p.bindToLifecycle(
                    activity,
                    selectorFor(cfg),
                    pv, an
                )
                // 距离估计要靠这颗镜头的真实焦距与传感器尺寸；读一次就够（换成 Constant）
                // 必须传本次 bind 实际用的 cfg：切到物理超广角时 fx 与主摄差 2.85 倍
                readIntrinsics(camera.cameraInfo, cfg)
                capabilities = SourceCapabilities(
                    hasDepth = false,
                    hasMetricPose = false,
                    cameraFpsRange = IntRange(cfg.captureFps, cfg.captureFps),
                    note = "CameraX 1.4.1 · 单目 · 无深度"
                )
                listener.onBound(backCount, ultraPhys != null || backCount >= 2)
                Log.i(
                    TAG,
                    "camera bound: lens=${if (cfg.ultrawide) "ULTRAWIDE" else "WIDE"}" +
                        (cfg.physicalCameraId?.let { " physical=$it" } ?: "") + " " +
                        "preview 1280x960@4:3, analysis ${cfg.analysisWidth}x${cfg.analysisWidth * 3 / 4}@4:3, " +
                        "capture ${cfg.captureFps}fps, " +
                        "analyze ${cfg.targetFps}fps, KEEP_ONLY_LATEST"
                )
            } catch (t: Throwable) {
                Log.e(TAG, "相机绑定失败：${t.javaClass.simpleName}: ${t.message}", t)
                listener.onError(SourceError.CAMERA_IN_USE)
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    override fun stop() {
        runCatching {
            provider?.unbindAll()
        }.onFailure { Log.w(TAG, "unbindAll 失败：${it.javaClass.simpleName}") }
        provider = null
        preview = null
        analysis = null
    }

    /**
     * 黑屏省电：把预览 use case 从 session 里摘掉。
     * 之后相机只为分析流采集，不再输出预览帧、也不再做显示合成。
     */
    override fun setPreviewEnabled(enabled: Boolean): Boolean {
        val p = provider ?: return false
        val pv = preview ?: return false
        return runCatching {
            if (enabled) {
                val an = analysis ?: return false
                // 两个 use case 必须一起 bind：CameraX 只会保留本次传入的，漏传会把分析流拆掉
                p.bindToLifecycle(
                    activity,
                    selectorFor(config),
                    pv, an
                )
            } else {
                p.unbind(pv)
            }
            true
        }.onFailure { Log.w(TAG, "切换预览失败（黑屏仍生效）：${it.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    override fun close() {
        stop()
        listener = null
    }

    /* ---------- 取帧 ---------- */

    /**
     * 分析回调。两步：先按目标帧率丢帧（**丢掉之前不做任何转换**），再转 Bitmap、摆正、算内参。
     *
     * 丢帧有两种模式，**必须互斥**：
     * - 固定（[motionSource] == null）：`1 / targetFps` 常数间隔，原有行为
     * - 自适应：交给 [AnalysisRate]，帧间隔随运动量连续变化
     */
    private fun onImage(image: ImageProxy) {
        val nowNs = System.nanoTime()

        val rt = rate
        val ms = motionSource
        if (rt != null && ms != null) {
            if (!rt.onFrame(nowNs, ms())) {
                image.close() // 必须先 close，否则管线饿死
                return
            }
            currentFps = rt.fps
            if (nowNs - lastRateLogNs >= 5_000_000_000L) {
                lastRateLogNs = nowNs
                Log.i(TAG, "分析帧率 ${rt.describe()}")
            }
        } else {
            currentFps = 0f
            val cfg = config
            val intervalNs = 1_000_000_000L / cfg.targetFps.coerceAtLeast(1)
            if (nowNs - lastFrameNs < intervalNs) {
                image.close() // 必须先 close，否则管线饿死
                return
            }
            lastFrameNs = nowNs
        }

        val l = listener
        if (l == null) {
            image.close()
            return
        }

        var frame: Frame? = null
        try {
            val src = image.toBitmap() // YUV_420_888 -> ARGB_8888 拷贝
            val rotation = image.imageInfo.rotationDegrees
            val upright = if (rotation == 0) src else Bitmap.createBitmap(
                src, 0, 0, src.width, src.height,
                Matrix().apply { postRotate(rotation.toFloat()) }, true
            )
            val k = if (focalMm > 0f && sensorWidthMm > 0f && sensorHeightMm > 0f) {
                CameraIntrinsics
                    .fromSensor(focalMm, sensorWidthMm, sensorHeightMm, src.width, src.height)
                    .rotated(rotation, src.width, src.height)
            } else {
                null
            }
            frame = Frame(
                bitmap = upright,
                srcWidth = src.width,
                srcHeight = src.height,
                rotationDegrees = rotation,
                intrinsics = k,
                timestampNs = nowNs,
                source = SourceKind.CAMERAX
            ) {
                if (upright !== src) src.recycle()
                upright.recycle()
                image.close() // 必须在推理结束后关闭，否则管线饿死
            }
            frame.also { l.onFrame(it) }
        } catch (t: Throwable) {
            // 转换失败也别把 ImageProxy 漏掉，否则几帧之后管线就饿死了
            Log.e(TAG, "取帧失败：${t.javaClass.simpleName}: ${t.message}", t)
            runCatching { frame?.close() ?: image.close() }
        }
    }

    /* ---------- 相机配置 ---------- */

    private fun buildAnalysis(cfg: SourceConfig): ImageAnalysis {
        val builder = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(cfg.analysisWidth, cfg.analysisWidth * 3 / 4),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

        val ext = Camera2Interop.Extender(builder)
        ext.setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
            Range(cfg.captureFps, cfg.captureFps)
        )
        // 物理子相机：逻辑相机会把 setPhysicalCameraId 传给 session，
        // 由 HAL 决定是否真的切到那颗镜头（拒绝时不报错，只是不出来）
        cfg.physicalCameraId?.let { ext.setPhysicalCameraId(it) }

        return builder.build().apply {
            setAnalyzer(analysisExecutor) { image -> onImage(image) }
        }
    }

    /**
     * Preview 与分析流锁同一个宽高比，Overlay 的 FILL_CENTER 映射才成立。
     *
     * 预览分辨率上限 1280×960：不设的话 CameraX 会给到传感器最大（1080p 以上），
     * 而这块屏对使用者其实是"看不见"的（视障辅助场景），高分辨率只换来 ISP 和合成的额外功耗。
     */
    private fun ratio4x3Selector() = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(
                Size(1280, 960),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
            )
        )
        .build()

    /**
     * DEFAULT_BACK_CAMERA 只会给主摄。超广角的焦距最小，按焦距升序排，第一个就是它；
     * CameraSelector 取滤波器返回列表里的第一项。
     */
    /** 单一入口：前摄 / 超广角 / 主摄。start 与重新绑定必须用同一个，否则会静默换镜头 */
    private fun selectorFor(cfg: SourceConfig): CameraSelector = when {
        cfg.frontCamera -> CameraSelector.DEFAULT_FRONT_CAMERA
        cfg.physicalCameraId != null -> CameraSelector.DEFAULT_BACK_CAMERA
        cfg.ultrawide -> ultrawideSelector()
        else -> CameraSelector.DEFAULT_BACK_CAMERA
    }

    /**
     * 找逻辑后摄背后的超广角物理子相机。
     *
     * 厂商普遍不把超广角作为独立 CameraX 相机暴露（小米 13 的 cameraIdList 只有 0/1），
     * 但它会挂在逻辑相机的 LOGICAL_MULTI_CAMERA 里，通过 setPhysicalCameraId 可用。
     * 判据：焦距 < 主摄的 0.8 倍。取不到就返回 null，调用方据此关掉按钮。
     */
    private fun probeUltrawide(provider: ProcessCameraProvider): String? {
        if (ultrawideProbed) return ultrawidePhysicalId
        ultrawideProbed = true
        if (android.os.Build.VERSION.SDK_INT < 29) return null
        runCatching {
            val cm = activity.getSystemService(android.content.Context.CAMERA_SERVICE)
                as android.hardware.camera2.CameraManager
            for (info in provider.availableCameraInfos) {
                if (info.lensFacing != CameraSelector.LENS_FACING_BACK) continue
                val c2 = Camera2CameraInfo.from(info)
                val mainFocal = c2.getCameraCharacteristic(
                    CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
                )?.minOrNull() ?: continue
                // 用 CameraManager 直接读逻辑相机的 physicalCameraIds，比
                // LOGICAL_MULTI_CAMERA 那条 Key 稳（后者在本工程的编译路径上取不到）
                val logicalId = c2.cameraId
                val physIds = runCatching {
                    cm.getCameraCharacteristics(logicalId).physicalCameraIds
                }.getOrNull() ?: continue
                var bestId: String? = null
                var bestFocal = mainFocal
                for (pid in physIds) {
                    val f = runCatching {
                        cm.getCameraCharacteristics(pid)
                            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
                    }.getOrNull() ?: continue
                    if (f < bestFocal) {
                        bestFocal = f
                        bestId = pid
                    }
                }
                if (bestId != null && bestFocal < mainFocal * 0.8f) {
                    Log.i(
                        TAG,
                        "超广角物理相机=$bestId f=${bestFocal}mm（主摄 ${mainFocal}mm，" +
                            "比例 ${"%.2f".format(bestFocal / mainFocal)}）"
                    )
                    ultrawidePhysicalId = bestId
                    return bestId
                }
            }
        }.onFailure { Log.w(TAG, "超广角探测失败：${it.javaClass.simpleName}: ${it.message}") }
        Log.i(TAG, "未发现可用的超广角物理相机")
        return null
    }

    private fun ultrawideSelector(): CameraSelector =
        CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .addCameraFilter { infos -> infos.sortedBy { minFocalLength(it) } }
            .build()

    private fun minFocalLength(info: CameraInfo): Float =
        Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.minOrNull() ?: Float.MAX_VALUE

    /**
     * 从 CameraCharacteristics 读取距离估计所需的两个硬件量。
     *
     * `fx = f_mm / sensor_w_mm × image_w_px` —— 所以这两个值是内参的唯一来源，
     * 读不到就没有米制距离（此时屏幕上的距离会显示 `—`，而不是给个假数字）。
     */
    private fun readIntrinsics(info: CameraInfo, cfg: SourceConfig = config) {
        // 挂到物理子相机时，CameraInfo 仍是**逻辑相机**的特征（5.43 mm），
        // 直接用它会让 fx 差近一倍、所有距离变成一半且不报错。必须读物理相机自己的。
        val physId = cfg.physicalCameraId
        val c2 = Camera2CameraInfo.from(info)
        val focal: Float?
        val sensor: android.util.SizeF?
        if (physId != null) {
            val cm = activity.getSystemService(android.content.Context.CAMERA_SERVICE)
                as android.hardware.camera2.CameraManager
            val ch = try {
                cm.getCameraCharacteristics(physId)
            } catch (t: Throwable) {
                Log.w(TAG, "物理相机 $physId 读不到特征：${t.javaClass.simpleName}，回退逻辑相机")
                null
            }
            if (ch != null) {
                focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
                sensor = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                Log.i(TAG, "内参来源=物理相机 $physId（f=${focal} sensor=${sensor?.width}x${sensor?.height}）")
            } else {
                focal = c2.getCameraCharacteristic(
                    CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
                )?.minOrNull()
                sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            }
        } else {
            focal = c2.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            )?.minOrNull()
            sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        }
        if (focal == null || sensor == null || sensor.width <= 0f || sensor.height <= 0f) {
            focalMm = 0f
            Log.w(TAG, "读不到焦距/传感器尺寸 → 距离估计不可用，只画框")
            return
        }
        focalMm = focal
        sensorWidthMm = sensor.width
        sensorHeightMm = sensor.height
        val k = CameraIntrinsics.fromSensor(focal, sensor.width, sensor.height, 640, 480)
        val portrait = k.rotated(90, 640, 480)
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "内参: f=%.2fmm sensor=%.3fx%.3fmm | 640x480 fx=%.1f fy=%.1f | " +
                    "竖屏 480x640 fx=%.1f cx=%.1f cy=%.1f | mismatch=%b",
                focal, sensor.width, sensor.height, k.fx, k.fy,
                portrait.fx, portrait.cx, portrait.cy, k.aspectMismatch()
            )
        )
    }

    /** 把后置各摄像头的 id / 焦距 / 传感器尺寸 / 水平视场角打出来，用来核实到底选了谁 */
    private fun logBackCameras(provider: ProcessCameraProvider): Int {
        val backs = provider.availableCameraInfos.filter {
            it.lensFacing == CameraSelector.LENS_FACING_BACK
        }
        Log.i(
            TAG, "公开摄像头总数=${provider.availableCameraInfos.size}，后置=${backs.size}" +
                "（HAL 层有 11 个，超广角/长焦被厂商对第三方隐藏）"
        )
        backs.forEach { info ->
            val c2 = Camera2CameraInfo.from(info)
            val focals = c2.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            )
            val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            // 采集帧率范围决定相机/ISP 的基础功耗：能压到多低，比分析侧限帧更省
            val fpsRanges = c2.getCameraCharacteristic(
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
            )
            Log.i(
                TAG,
                "AE 可用帧率范围：" +
                    (fpsRanges?.joinToString { "${it.lower}-${it.upper}" } ?: "不可读")
            )
            val hfov = if (focals != null && sensor != null) Math.toDegrees(
                2 * atan(sensor.width / (2.0 * focals.minOrNull()!!))
            ) else Double.NaN
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "back camera id=%s focals=%s sensor=%.2fx%.2fmm HFOV=%.1f°",
                    c2.cameraId, focals?.contentToString(), sensor?.width, sensor?.height, hfov
                )
            )
        }
        return backs.size
    }

    private companion object {
        const val TAG = "Yolo26"
    }
}
