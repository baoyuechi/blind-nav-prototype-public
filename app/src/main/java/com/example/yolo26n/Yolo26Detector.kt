package com.example.yolo26n

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 输入张量内存布局 */
enum class Layout { NHWC, NCHW }

/** bbox 编码方式 */
enum class BoxFormat { XYXY, XYWH }

/**
 * 推理后端。GPU 的语义是「尝试用 GPU，失败自动回落 CPU」——
 * 实际跑在哪由 [Yolo26Detector.actualBackend] 如实上报，绝不把「请求了 GPU」当成「跑在 GPU」。
 */
enum class Backend { CPU, GPU }

/**
 * 一个模型的完整契约。每项都是实测出来的（tools/inspect_models.py），不是猜的：
 *
 * yolo26n.tflite（john-rocky）：[1,384,384,3] NHWC -> [1,84,3024]，xyxy，NMS 头 top-k 已摘除，候选稀疏
 * yolo26s_w8a32.tflite（官方）：[1,3,640,640] NCHW -> [1,84,8400]，xywh，经典头，必须 NMS
 *
 * [backend] 是跟着模型走的，不再由用户/命令行临时决定——两者的 GPU 表现实测完全相反：
 *   26s 开 GPU：infer 166.5→81.2 ms（2.05×）、fps 5.8→10.7，且精度无损（tv 0.92→0.94、person 0.76→0.75）
 *   26n 开 GPU：infer 43.3→19.4 ms，但**精度崩**——person 0.78→0.52、tv 完全消失、dets 1.6→0.1
 *               （100% 委托 392/392，说明不是没生效，是 fp16 数值精度问题；26n 是 fp32 导出，动态范围更敏感）
 * 所以这里硬绑定，避免有人手滑把 26n 开到 GPU 上然后以为检测器坏了。
 */
data class ModelSpec(
    val asset: String,
    val label: String,
    val layout: Layout,
    val boxFormat: BoxFormat,
    val backend: Backend
)

/** 26s 在前：它是当前精度与速度都最优的主力配置，启动即用。 */
val MODELS = listOf(
    ModelSpec("yolo26s_w8a32.tflite", "26s-640", Layout.NCHW, BoxFormat.XYWH, Backend.GPU),
    ModelSpec("yolo26n.tflite", "26n-384", Layout.NHWC, BoxFormat.XYXY, Backend.CPU)
)

/**
 * YOLO26 检测器（LiteRT Interpreter，可选 GPU delegate）。
 * 单一实例、单线程串行调用（由调用方的单线程 Executor 保证），内部无锁。
 *
 * 句柄释放顺序必须是 interpreter -> gpuDelegate -> compatList，
 * 反了就是 native use-after-free（见 close()）。
 */
class Yolo26Detector(
    context: Context,
    private val spec: ModelSpec,
    private val requestedBackend: Backend = Backend.CPU,
    /**
     * 跳过 [CompatibilityList] 的白名单判断，强行尝试 GPU delegate。
     *
     * 为什么要这个开关：`CompatibilityList` 是一张**保守的机型/驱动白名单**，
     * 不在表里不等于跑不动。真机实测 iQOO Neo 11（SM8750 / Adreno 830）被判定
     * 不支持，26s 掉回 CPU 后单核占用 107%（小米 13 走 GPU 是 23.8%）。
     * 这种"白名单没跟上新 GPU"的情况值得实测一次再决定，而不是直接认账。
     */
    private val forceGpu: Boolean = false
) : Closeable {

    /** 实际生效的后端；init 内确定一次，之后只读。 */
    @Volatile
    var actualBackend: Backend = Backend.CPU
        private set

    /** delegate 生效情况的简短描述，供日志和现场诊断用。 */
    @Volatile
    var delegateNote: String = "cpu"
        private set

    private var interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null
    private var compatList: CompatibilityList? = null

    private val inputSize: Int
    private val numClasses: Int
    private val numAnchors: Int

    private val output: Array<Array<FloatArray>>
    private val inputBuffer: ByteBuffer
    private val inputView: FloatBuffer
    private val inputFloats: FloatArray
    private val pixels: IntArray
    private val canvasBitmap: Bitmap
    private val letterboxCanvas: Canvas
    private val resamplePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val closed = AtomicBoolean(false)
    private var warmupMs = 0L

    init {
        val model = try {
            context.assets.open(spec.asset).use { it.readBytes() }
        } catch (e: IOException) {
            throw IllegalStateException(
                "缺少模型 assets/${spec.asset}，期望路径 app/src/main/assets/${spec.asset}", e
            )
        }

        interpreter = buildInterpreter(model)

        val inShape = interpreter.getInputTensor(0).shape()
        val outShape = interpreter.getOutputTensor(0).shape()

        require(inShape.size == 4 && inShape[0] == 1) { "输入张量维度异常：${inShape.contentToString()}" }
        require(
            (spec.layout == Layout.NCHW && inShape[1] == 3) ||
                (spec.layout == Layout.NHWC && inShape[3] == 3)
        ) { "输入布局与声明的 ${spec.layout} 不符：${inShape.contentToString()}" }

        inputSize = if (spec.layout == Layout.NCHW) inShape[2] else inShape[1]
        require(
            (spec.layout == Layout.NCHW && inShape[3] == inputSize) ||
                (spec.layout == Layout.NHWC && inShape[2] == inputSize)
        ) { "输入不是正方形：${inShape.contentToString()}" }

        require(outShape.size == 3 && outShape[0] == 1 && outShape[1] == 4 + CocoLabels.NAMES.size) {
            "输出张量不是 [1,${4 + CocoLabels.NAMES.size},N]：${outShape.contentToString()}"
        }
        numClasses = outShape[1] - 4
        numAnchors = outShape[2]

        output = Array(1) { Array(outShape[1]) { FloatArray(numAnchors) } }
        inputFloats = FloatArray(3 * inputSize * inputSize)
        inputBuffer = ByteBuffer.allocateDirect(inputFloats.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        inputView = inputBuffer.asFloatBuffer()
        pixels = IntArray(inputSize * inputSize)
        canvasBitmap = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        letterboxCanvas = Canvas(canvasBitmap)

        warmup(model)

        Log.i(
            TAG,
            "loaded ${spec.asset} bytes=${model.size} input=${inShape.contentToString()} " +
                "output=${outShape.contentToString()} layout=${spec.layout} bbox=${spec.boxFormat} " +
                "classes=$numClasses anchors=$numAnchors be=${actualBackend.name.lowercase()} " +
                "delegate=$delegateNote warmup=${warmupMs}ms cls=${CocoLabels.NAMES.size} " +
                "pre=RGB/255/letterbox(pad=$PAD_GRAY)"
        )
    }

    /**
     * 建 Interpreter；请求 GPU 时尝试挂 delegate，任何失败都回落纯 CPU。
     * 注意 UnsatisfiedLinkError：非 arm64 或 ABI 裁剪时 .so 缺失，走不到 Java 层异常体系。
     */
    private fun buildInterpreter(model: ByteArray): Interpreter {
        val buffer = ByteBuffer.allocateDirect(model.size).order(ByteOrder.nativeOrder()).apply {
            put(model)
            rewind()
        }
        if (requestedBackend != Backend.GPU) {
            actualBackend = Backend.CPU
            delegateNote = "cpu"
            return buildCpuInterpreter(buffer)
        }
        return try {
            val cl = CompatibilityList()
            compatList = cl
            if (!cl.isDelegateSupportedOnThisDevice && forceGpu) {
                Log.w(TAG, "白名单判定不支持，但 --ez forcegpu true：强行尝试 GPU delegate")
            }
            if (!cl.isDelegateSupportedOnThisDevice && !forceGpu) {
                releaseGpuHandles()
                actualBackend = Backend.CPU
                delegateNote = "unsupported"
                Log.w(TAG, "GPU delegate 不支持本机，回落 CPU")
                buildCpuInterpreter(buffer)
            } else {
                val opts = cl.bestOptionsForThisDevice
                // 26s 是 int8 权重（图内有 DEQUANTIZE），不开这个开关会被整图拒绝
                opts.setQuantizedModelsAllowed(true)
                // 第一轮 A/B 保持 fp32，别把 fp16 的精度差混进速度对比
                opts.setPrecisionLossAllowed(false)
                val d = GpuDelegate(opts)
                gpuDelegate = d
                actualBackend = Backend.GPU
                delegateNote = "ok"
                Interpreter(
                    buffer,
                    Interpreter.Options().addDelegate(d).setNumThreads(NUM_THREADS)
                )
            }
        } catch (t: UnsatisfiedLinkError) {
            fallbackToCpuAfterGpuFailure(t, buffer)
        } catch (t: Exception) {
            fallbackToCpuAfterGpuFailure(t, buffer)
        }
    }

    private fun buildCpuInterpreter(buffer: ByteBuffer): Interpreter {
        buffer.rewind()
        return Interpreter(buffer, Interpreter.Options().setNumThreads(NUM_THREADS))
    }

    private fun fallbackToCpuAfterGpuFailure(t: Throwable, buffer: ByteBuffer): Interpreter {
        releaseGpuHandles()
        actualBackend = Backend.CPU
        delegateNote = "error:${t.javaClass.simpleName}"
        Log.w(TAG, "GPU delegate 创建失败，回落 CPU：${t.javaClass.simpleName}: ${t.message}")
        return buildCpuInterpreter(buffer)
    }

    /**
     * 跑两次空推理，把 shader 编译/图变换的代价关在构造函数里，避免污染首帧 FPS。
     * 图变换异常是延迟到首次 run 才抛的，所以这里必须兜底重建纯 CPU interpreter。
     */
    private fun warmup(model: ByteArray) {
        if (actualBackend != Backend.GPU) return
        val t0 = System.nanoTime()
        try {
            interpreter.run(inputBuffer, output)
            interpreter.run(inputBuffer, output)
            warmupMs = (System.nanoTime() - t0) / 1_000_000
        } catch (t: UnsatisfiedLinkError) {
            fallbackToCpuAfterWarmupFailure(t, model, t0)
        } catch (t: Exception) {
            fallbackToCpuAfterWarmupFailure(t, model, t0)
        }
    }

    private fun fallbackToCpuAfterWarmupFailure(t: Throwable, model: ByteArray, startedAtNanos: Long) {
        Log.w(TAG, "GPU warm-up 失败，回落 CPU：${t.javaClass.simpleName}: ${t.message}")
        try {
            interpreter.close()
        } catch (ignored: Throwable) {
        }
        releaseGpuHandles()
        val buffer = ByteBuffer.allocateDirect(model.size).order(ByteOrder.nativeOrder()).apply {
            put(model)
            rewind()
        }
        interpreter = Interpreter(buffer, Interpreter.Options().setNumThreads(NUM_THREADS))
        actualBackend = Backend.CPU
        delegateNote = "fallback:${t.javaClass.simpleName}"
        warmupMs = (System.nanoTime() - startedAtNanos) / 1_000_000
    }

    private fun releaseGpuHandles() {
        gpuDelegate?.let {
            try {
                it.close()
            } catch (ignored: Throwable) {
            }
        }
        gpuDelegate = null
        compatList?.let {
            try {
                it.close()
            } catch (ignored: Throwable) {
            }
        }
        compatList = null
    }

    /**
     * @param src 已按旋转角摆正的整帧图像
     * @return 检测框（原图归一化坐标 xyxy）与三阶段耗时
     */
    fun detect(
        src: Bitmap,
        confThreshold: Float = 0.35f,
        iouThreshold: Float = 0.45f
    ): FrameResult {
        val t0 = System.nanoTime()

        // ---- 预处理：等比缩放 + 居中灰边（letterbox），避免拉伸导致框整体偏移 ----
        val srcW = src.width
        val srcH = src.height
        val scale = min(inputSize.toFloat() / srcW, inputSize.toFloat() / srcH)
        val drawW = (srcW * scale).roundToInt()
        val drawH = (srcH * scale).roundToInt()
        val padX = (inputSize - drawW) / 2
        val padY = (inputSize - drawH) / 2

        letterboxCanvas.drawColor(PAD)
        letterboxCanvas.drawBitmap(
            src,
            null,
            RectF(
                padX.toFloat(), padY.toFloat(),
                (padX + drawW).toFloat(), (padY + drawH).toFloat()
            ),
            resamplePaint
        )
        canvasBitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        // ARGB_8888 -> RGB float /255。NHWC 交错写，NCHW 按平面写
        if (spec.layout == Layout.NHWC) {
            var o = 0
            for (p in pixels) {
                inputFloats[o++] = ((p shr 16) and 0xFF) * INV_255
                inputFloats[o++] = ((p shr 8) and 0xFF) * INV_255
                inputFloats[o++] = (p and 0xFF) * INV_255
            }
        } else {
            val plane = inputSize * inputSize
            var oR = 0
            var oG = plane
            var oB = plane * 2
            for (p in pixels) {
                inputFloats[oR++] = ((p shr 16) and 0xFF) * INV_255
                inputFloats[oG++] = ((p shr 8) and 0xFF) * INV_255
                inputFloats[oB++] = (p and 0xFF) * INV_255
            }
        }
        inputView.rewind()
        inputView.put(inputFloats)

        val t1 = System.nanoTime()
        interpreter.run(inputBuffer, output)
        val t2 = System.nanoTime()

        // ---- 后处理：按 boxFormat 解码 -> 置信度过滤 -> 反 letterbox -> 手动 NMS ----
        val raw = output[0]
        val candidates = ArrayList<Detection>(32)
        for (i in 0 until numAnchors) {
            var bestScore = 0f
            var bestCls = 0
            for (c in 0 until numClasses) {
                val s = raw[4 + c][i]
                if (s > bestScore) {
                    bestScore = s
                    bestCls = c
                }
            }
            if (bestScore < confThreshold) continue

            val bx1: Float
            val by1: Float
            val bx2: Float
            val by2: Float
            if (spec.boxFormat == BoxFormat.XYXY) {
                bx1 = raw[0][i]; by1 = raw[1][i]; bx2 = raw[2][i]; by2 = raw[3][i]
            } else {
                val cx = raw[0][i]
                val cy = raw[1][i]
                val halfW = raw[2][i] / 2f
                val halfH = raw[3][i] / 2f
                bx1 = cx - halfW; by1 = cy - halfH; bx2 = cx + halfW; by2 = cy + halfH
            }

            // 反 letterbox：模型内归一化坐标 -> 原图归一化坐标
            val x1 = ((bx1 * inputSize - padX) / drawW).coerceIn(0f, 1f)
            val y1 = ((by1 * inputSize - padY) / drawH).coerceIn(0f, 1f)
            val x2 = ((bx2 * inputSize - padX) / drawW).coerceIn(0f, 1f)
            val y2 = ((by2 * inputSize - padY) / drawH).coerceIn(0f, 1f)
            if (x2 - x1 < MIN_BOX_SIDE || y2 - y1 < MIN_BOX_SIDE) continue

            candidates.add(Detection(x1, y1, x2, y2, bestScore, bestCls))
        }
        val kept = nms(candidates, iouThreshold)

        val t3 = System.nanoTime()
        return FrameResult(
            kept,
            (t1 - t0) / 1e6f,
            (t2 - t1) / 1e6f,
            (t3 - t2) / 1e6f
        )
    }

    /** 手动 NMS：稀疏头只出几个候选，稠密头几十个，同类才互相抑制。 */
    private fun nms(candidates: ArrayList<Detection>, iouThreshold: Float): List<Detection> {
        candidates.sortByDescending { it.score }
        val kept = ArrayList<Detection>(MAX_DETECTIONS)
        for (d in candidates) {
            var suppressed = false
            for (k in kept) {
                if (k.cls == d.cls && iou(d, k) > iouThreshold) {
                    suppressed = true
                    break
                }
            }
            if (suppressed) continue
            kept.add(d)
            if (kept.size == MAX_DETECTIONS) break
        }
        return kept
    }

    private fun iou(a: Detection, b: Detection): Float {
        val w = min(a.x2, b.x2) - max(a.x1, b.x1)
        val h = min(a.y2, b.y2) - max(a.y1, b.y1)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h
        val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return inter / union
    }

    /**
     * 顺序不能改：interpreter 先关（它的 native teardown 仍持有 delegate 指针），
     * 再关 delegate，最后关 CompatibilityList。幂等，切模型与 onDestroy 都会调用。
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            interpreter.close()
        } catch (ignored: Throwable) {
        }
        releaseGpuHandles()
    }

    private companion object {
        const val TAG = "Yolo26"
        const val NUM_THREADS = 4
        const val MAX_DETECTIONS = 25
        const val MIN_BOX_SIDE = 0.002f
        const val INV_255 = 1f / 255f
        const val PAD_GRAY = 114
        val PAD = 0xFF727272.toInt()
    }
}
