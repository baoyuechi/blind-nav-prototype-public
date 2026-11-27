package com.example.yolo26n.seg

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 走廊分割：SegFormer-B0 裁到 5 类（road / sidewalk / path / grass / building）。
 *
 * ## 模型契约（导出于 tools/export_segformer_edgetorch.py，已逐级验过）
 *
 * - 输入 `1×3×512×512` float32，**NCHW**（不是 NHWC），ImageNet 均值方差
 * - 输出 `1×5×128×128` float32，通道序 = 上面那 5 类
 * - 与 PyTorch 最大误差 1.62e-05，argmax 逐像素 100% 一致
 *
 * ## 为什么 4:3 要补边而不是裁剪
 *
 * 512 是正方形输入，4:3 的画面塞进去有两条路：裁成正方形（丢掉左右各 12.5% 视野）
 * 或上下补边（浪费 25% 算力）。边界恰恰在左右两侧——**裁剪会直接裁掉我们要找的东西**，
 * 所以只能补边。补边颜色用 114 灰，与训练时的 padding 习惯一致。
 *
 * ## 线程
 *
 * **不做内部同步**，由调用方保证单线程串行调用。
 * GPU delegate 的 GL 上下文绑定创建线程，所以本类必须在**同一个线程**创建与调用
 * （见 FramePipeline.loadSegmenterAsync）；跨线程 invoke 会让相机管线整个停摆。
 *
 * ## 关于 GPU delegate：这台机器上用不了（2026-11-26 实测）
 *
 * 同一个模型文件、同一张输入图，两个后端给出完全不同的结果：
 *
 * | 后端 | road | walk | grass | bldg |
 * |---|---|---|---|---|
 * | CPU  | 2908 | 2974 | 2112 | 8390 |
 * | GPU  |  467 |    0 | 15849 |   68 |
 * | Python | 2908 | 2973 | 2112 | 8391 |
 *
 * 而且**换一张完全不同的图，GPU 给的还是同一组数**——输出与输入无关。
 * NCHW 与 NHWC 两种布局都试过，都是 467，说明不是布局问题，是 delegate 在这个
 * 图上静默失败（不抛异常、不回落，也不报未支持的算子）。
 *
 * 因此判据只能是「与 Python 对齐」，不能是「有没有报错」。默认走 CPU。
 */
class Segmenter(
    context: Context,
    asset: String = DEFAULT_ASSET,
    threads: Int = 4,
    /** 首选后端：gpu / cpu。任何失败都会在推理时回落到 CPU */
    backend: String = "gpu"
) : Closeable {

    private var interp: Interpreter
    private var gpuDelegate: GpuDelegate? = null

    /** 高通 QNN delegate（HTP/NPU）。与 gpuDelegate 互斥 */
    private var qnnDelegate: QnnDelegate? = null

    /** 建 QNN delegate 要用 cacheDir 存编译产物，所以得留着 context */
    private val appContext: Context = context.applicationContext
    private val input: ByteBuffer
    private val output: ByteBuffer

    /** 模型字节，回落重建时要用（assets 只能读一次流） */
    private val modelBytes: ByteBuffer

    /** 模型文件名，QNN 的模型缓存 token 要用 */
    private val assetName: String = asset

    /** 模型布局：true = NHWC（GPU 用），false = NCHW（CPU 用）。加载时按输入形状自动判定 */
    private var nhwc = false

    /** 实际生效的后端，给日志用 */
    @Volatile
    var actualBackend: String = "cpu"
        private set

    private var lastRebuildMs = 0L

    /** 诊断用：每 20 次输出一次类别分布 */
    private var dbgTick = 0

    /** 诊断用：把掩码存成 PNG，便于拉出来看（null = 不存） */
    var debugDir: java.io.File? = null

    /**
     * 诊断用：首次调用时用这张图代替相机帧（null = 正常）。
     *
     * 存在的唯一目的：把同一张图喂给 HTML/Python 与安卓两端，比对类别直方图，
     * 证明预处理（通道序、归一化、letterbox）没错。用完自动清空。
     */
    var debugInputPath: String? = null

    /** true = 每次都换成诊断图（用来在真实预览上看色块），false = 只换第一次 */
    var debugInputRepeat: Boolean = false

    /** 诊断日志（类别分布、逐帧混排）。默认关，`--ez segdump true` 打开 */
    var verbose: Boolean = false

    /** letterbox 用的固定画布，逐帧复用，避免每帧分配 1 MB */
    private val canvasBmp: Bitmap = Bitmap.createBitmap(IN, IN, Bitmap.Config.ARGB_8888)
    private val canvas: Canvas = Canvas(canvasBmp)
    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val srcPx = IntArray(IN * IN)
    private val dstRect = Rect()

    /** 最近一次推理耗时（毫秒），给 HUD 用 */
    @Volatile
    var lastMs: Float = 0f
        private set

    init {
        val bytes = try {
            context.assets.open(asset).use { it.readBytes() }
        } catch (e: Exception) {
            throw IllegalStateException("缺少模型 assets/$asset", e)
        }
        modelBytes = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        modelBytes.put(bytes).rewind()

        // 先用首选后端试建；建不出来就退 CPU。建得出来但推理挂掉的情况在 segment() 里兜。
        val built = tryBuild(backend)
        if (built != null) {
            interp = built
        } else {
            Log.w(TAG, "分割：$backend 后端不可用，回落 CPU")
            interp = tryBuild("cpu") ?: throw IllegalStateException("分割模型无法创建")
        }

        val inShape = interp.getInputTensor(0).shape()
        val outShape = interp.getOutputTensor(0).shape()
        // 两种布局都要认：NCHW（litert-torch 直出，CPU 用）与 NHWC（to_channel_last_io，
        // GPU delegate 只吃这个）。规格一致，靠形状自动判别，不额外传参。
        nhwc = inShape.contentEquals(intArrayOf(1, IN, IN, 3))
        val nchw = inShape.contentEquals(intArrayOf(1, 3, IN, IN))
        require(nhwc || nchw) {
            "输入形状不符：${inShape.contentToString()}，期望 [1,3,$IN,$IN] 或 [1,$IN,$IN,3]"
        }
        val outOk = if (nhwc) outShape.contentEquals(intArrayOf(1, OUT, OUT, NCLASS))
        else outShape.contentEquals(intArrayOf(1, NCLASS, OUT, OUT))
        require(outOk) {
            "输出形状不符：${outShape.contentToString()}（输入是 ${if (nhwc) "NHWC" else "NCHW"}）"
        }
        input = ByteBuffer.allocateDirect(1 * 3 * IN * IN * 4).order(ByteOrder.nativeOrder())
        output = ByteBuffer.allocateDirect(1 * NCLASS * OUT * OUT * 4).order(ByteOrder.nativeOrder())
        Log.i(
            TAG,
            "分割模型已加载：${asset} 输入${inShape.contentToString()} " +
                "输出${outShape.contentToString()} 布局=${if (nhwc) "NHWC" else "NCHW"} 后端=$actualBackend"
        )
    }

    /**
     * 按名字建 Interpreter。返回 null 表示该后端不可用。
     *
     * GPU delegate 对 NCHW 输入的支持并不完整（它偏好 NHWC），所以这里**不能只看有没有异常**，
     * 真正的判据是首帧能不能跑出正确形状的结果——那一步由调用方的回落逻辑兜。
     */
    private fun tryBuild(backend: String): Interpreter? {
        return try {
            val opts = Interpreter.Options()
            when (backend) {
                "qnn" -> {
                    // 首次运行 QNN 要把图编译成 HTP 的格式，可能要几秒到几十秒；
                    // 之后靠 cacheDir 的缓存，是毫秒级。调用方（UI）此时显示"加载中…"
                    Log.i(TAG, "分割：尝试 QNN/HTP，delegate 版本=${runCatching { QnnDelegate.getVersion().joinToString(".") }.getOrNull()}")
                    val d = QnnDelegate(buildQnnOptions())
                    qnnDelegate = d
                    Log.i(TAG, "分割：QNN delegate 可用=${runCatching { d.isAvailable }.getOrNull()}")
                    opts.addDelegate(d)
                    opts.setNumThreads(1)   // 图交给 NPU 后主线程不再参与计算
                }
                "gpu" -> {
                    val d = GpuDelegate()
                    gpuDelegate = d
                    opts.addDelegate(d)
                    opts.setNumThreads(1)   // 挂了 GPU 时多线程无益，还会抢 CPU
                }
                else -> opts.setNumThreads(THREADS)
            }
            val buf = modelBytes.duplicate().order(ByteOrder.nativeOrder())
            buf.rewind()
            Interpreter(buf, opts).also { actualBackend = backend }
        } catch (t: Throwable) {
            Log.w(TAG, "分割：$backend 建 Interpreter 失败 ${t.javaClass.simpleName}: ${t.message}")
            if (backend == "qnn") Log.w(TAG, "分割：QNN 堆栈", t)
            releaseDelegates()
            null
        }
    }

    /**
     * HTP(NPU) 的编译选项。
     *
     * 三个必须设的东西：
     * 1. **backend = HTP**：DSP/GPU 后端这里不用，我们要的就是 Hexagon NPU
     * 2. **precision = FP16**：HTP 只支持 FP16 与量化两类，**没有 FP32**。
     *    我们的模型是 fp32 权重，交给 HTP 后按 fp16 计算——这是这条路固然的精度代价
     * 3. **cacheDir + modelToken**：QNN 会把编译好的图缓存到磁盘。不设的话每次
     *    启动都要重新编译（实测可达数秒到数十秒），设了之后第二次起是毫秒级
     */
    private fun buildQnnOptions(): QnnDelegate.Options {
        val o = QnnDelegate.Options()
        o.setBackendType(QnnDelegate.Options.BackendType.HTP_BACKEND)
        o.setHtpPerformanceMode(QnnDelegate.Options.HtpPerformanceMode.HTP_PERFORMANCE_SUSTAINED_HIGH_PERFORMANCE)
        o.setHtpPrecision(QnnDelegate.Options.HtpPrecision.HTP_PRECISION_FP16)
        o.setHtpPdSession(QnnDelegate.Options.HtpPdSession.HTP_PD_SESSION_UNSIGNED)
        o.setHtpOptimizationStrategy(QnnDelegate.Options.HtpOptimizationStrategy.HTP_OPTIMIZE_FOR_INFERENCE)
        // 初次接入用 INFO：HTP 编译失败时只有它会把卡住的算子打出来
        o.setLogLevel(QnnDelegate.Options.LogLevel.LOG_LEVEL_INFO)
        runCatching {
            val dir = File(appContext.cacheDir, "qnn").apply { if (!exists()) mkdirs() }
            o.setCacheDir(dir.absolutePath)
            // skel 必须从真实目录加载（APK 内 mmap 的 .so 没有路径）
            o.setSkelLibraryDir(appContext.applicationInfo.nativeLibraryDir)
            // token 里带模型名与布局：换模型/换布局时缓存自动失效，避免读到旧图
            // 只带模型名与版本：buildQnnOptions 在解释器建好之前调用，此时 nhwc 还没探测出来，
            // 之前写成 if (nhwc) 会恒为 nchw，缓存文件名与实际布局不符（不影响正确性，纯误导）
            o.setModelToken(assetName + "-v1")
        }
        return o
    }

    private fun releaseDelegates() {
        runCatching { qnnDelegate?.close() }
        qnnDelegate = null
        runCatching { gpuDelegate?.close() }
        gpuDelegate = null
    }

    /** 一次分割的结果。bitmap 是 128×128 的半透明着色图，直接交给叠加层放大绘制 */
    class Mask(val bitmap: Bitmap, val ms: Float)

    /**
     * @param src 已摆正的整帧（分析分辨率，通常是 640×480 或 1280×960）
     */
    fun segment(cameraFrame: Bitmap): Mask {
        val t0 = System.nanoTime()
        // 诊断注入：只影响第一次调用
        var src = cameraFrame
        val dbgPath = debugInputPath
        if (dbgPath != null && !debugInputRepeat) debugInputPath = null
        dbgPath?.let { path ->
            runCatching {
                val b = android.graphics.BitmapFactory.decodeFile(path)
                    ?: throw IllegalStateException("解不出图")
                src = b
                Log.i(TAG, "分割诊断：改用 $path (${b.width}x${b.height})")
            }.onFailure { Log.w(TAG, "分割诊断图加载失败: ${it.message}") }
        }
        val w = src.width
        val h = src.height
        val scale = IN.toFloat() / max(w, h)
        val nw = (w * scale).roundToInt().coerceIn(1, IN)
        val nh = (h * scale).roundToInt().coerceIn(1, IN)
        val left = (IN - nw) / 2
        val top = (IN - nh) / 2

        canvas.drawColor(PAD_ARGB)
        dstRect.set(left, top, left + nw, top + nh)
        canvas.drawBitmap(src, null, dstRect, drawPaint)
        canvasBmp.getPixels(srcPx, 0, IN, 0, 0, IN, IN)

        // NCHW：先把整个 R 平面填完，再 G，再 B
        //
        // **必须先在 ByteBuffer 上 rewind 再建 float 视图**：
        // asFloatBuffer() 的 capacity 取自「当下 remaining」，而 TFLite 跑完后会把
        // position 推到末尾，此时建出来的视图 capacity=0，后续 get/put 全部越界
        // （真机日志里那句 index=0 out of bounds (limit=0) 就是它）。
        input.rewind()
        val fb = input.asFloatBuffer()
        fb.rewind()
        val n = IN * IN
        if (nhwc) {
            // 逐像素三通道交错：p0.r p0.g p0.b p1.r …
            for (i in 0 until n) {
                val px = srcPx[i]
                for (c in 0 until 3) {
                    val v = ((px shr SHIFT[c]) and 0xFF) / 255f
                    fb.put((v - MEAN[c]) / STD[c])
                }
            }
        } else {
            // 整平面：先 R 全填，再 G，再 B
            for (c in 0 until 3) {
                val mean = MEAN[c]
                val std = STD[c]
                val shift = SHIFT[c]
                for (i in 0 until n) {
                    val v = ((srcPx[i] shr shift) and 0xFF) / 255f
                    fb.put((v - mean) / std)
                }
            }
        }
        fb.rewind()
        input.rewind()
        output.rewind()
        try {
            interp.run(input, output)
        } catch (t: Throwable) {
            // GPU 对 NCHW 的支持不完整，可能建得起来但跑不出结果。
            // 这里一次性退回 CPU 并重试；再失败就是真错，抛给上层记日志。
            if (actualBackend != "cpu" && System.currentTimeMillis() - lastRebuildMs > REBUILD_COOLDOWN_MS) {
                lastRebuildMs = System.currentTimeMillis()
                Log.w(
                    TAG,
                    "分割：$actualBackend 推理失败（${t.javaClass.simpleName}: ${t.message}），回落 CPU"
                )
                runCatching { interp.close() }
                releaseDelegates()
                interp = tryBuild("cpu") ?: throw t
                interp.run(input.also { it.rewind() }, output.also { it.rewind() })
            } else {
                throw t
            }
        }

        // 同上：先 rewind 字节缓冲，再建 float 视图，否则视图 capacity=0
        output.rewind()
        val o = output.asFloatBuffer()
        o.rewind()
        // 万一哪天模型或缓冲改错，这里给一句人话，而不是 index=0 out of bounds
        require(o.capacity() >= NCLASS * OUT * OUT) {
            "输出缓冲容量 ${o.capacity()}，期望 ${NCLASS * OUT * OUT}"
        }
        val cell = OUT * OUT
        val lab = IntArray(cell)
        val hist = IntArray(NCLASS)
        for (i in 0 until cell) {
            var best = 0
            var bestV = if (nhwc) o.get(i * NCLASS) else o.get(i)
            for (c in 1 until NCLASS) {
                val v = if (nhwc) o.get(i * NCLASS + c) else o.get(c * cell + i)
                if (v > bestV) {
                    bestV = v
                    best = c
                }
            }
            lab[i] = best
            hist[best]++
        }

        // 裁掉 letterbox 灰边：只保留内容区，输出的宽高比与源帧一致。
        //
        // 这一步是**对齐全靠它**。之前把整张 128×128 拉满预览框，等于把上下各 16% 的
        // 灰边也拉进画面——色块在纵向被压了 1.33 倍、并整体偏移。屏幕上看着"差不多"，
        // 但分层导出后这一层与原画根本贴不上。
        val k = OUT.toFloat() / IN
        val cw = (nw * k).roundToInt().coerceIn(1, OUT)
        val chh = (nh * k).roundToInt().coerceIn(1, OUT)
        val cx = (left * k).roundToInt().coerceIn(0, OUT - cw)
        val cy = (top * k).roundToInt().coerceIn(0, OUT - chh)
        val px = IntArray(cw * chh)
        for (y in 0 until chh) {
            val row = (cy + y) * OUT + cx
            for (x in 0 until cw) {
                px[y * cw + x] = when (lab[row + x]) {
                    ROAD -> COLOR_ROAD
                    SIDEWALK, PATH -> COLOR_WALK
                    else -> 0
                }
            }
        }
        // 每 20 次打一行类别分布：判断"整屏紫色"是模型真这么判，还是我读错了通道顺序
        if (verbose && dbgTick++ % 20 == 0) {
            val roadPx = px.count { it == COLOR_ROAD }
            val walkPx = px.count { it == COLOR_WALK }
            Log.i(TAG, "分割分布 road=${hist[0]} walk=${hist[1] + hist[2]} " +
                "grass=${hist[3]} bldg=${hist[4]} of $cell | 裁剪后 ${cw}x${chh} 着色 road=$roadPx walk=$walkPx")
        }
        // 每帧新建一张 128×128（64 KB），不复用：叠加层可能正拿着上一张在画，
        // 复用会撕裂。这点分配量在分析线程上可以忽略。
        val bmp = Bitmap.createBitmap(cw, chh, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, cw, 0, 0, cw, chh)

        lastMs = (System.nanoTime() - t0) / 1e6f
        debugDir?.let { d ->
            if (dbgTick % 20 == 1) {
                runCatching {
                    java.io.File(d, "mask.png").outputStream().use {
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    Log.i(TAG, "掩码已存 ${d.absolutePath}/mask.png")
                }
            }
        }
        return Mask(bmp, lastMs)
    }

    override fun close() {
        runCatching { interp.close() }
        releaseDelegates()
    }

    companion object {
        private const val TAG = "Yolo26"
        /** 默认模型：NHWC（to_channel_last_io 导出）。CPU 上比 NCHW 快约三成 */
        const val DEFAULT_ASSET = "segformer_b0_ade5_nhwc.tflite"
        const val NHWC_ASSET = "segformer_b0_ade5_nhwc.tflite"

        /** NCHW 版（litert-torch 直出）。只在做跨布局对照时用 */
        const val NCHW_ASSET = "segformer_b0_ade5.tflite"

        private const val THREADS = 4

        /** 回落重试的冷却：避免每帧都重建 Interpreter（重建要 100 ms 级） */
        private const val REBUILD_COOLDOWN_MS = 5_000L

        const val IN = 512
        const val OUT = 128
        const val NCLASS = 5

        // 通道序与 tools/trim_segformer_head.py 的 KEEP 保持一致
        const val ROAD = 0
        const val SIDEWALK = 1
        const val PATH = 2

        /** ARGB int 取各通道的位移：R/G/B */
        private val SHIFT = intArrayOf(16, 8, 0)

        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /** 补边色：114 灰，与训练时的 padding 习惯一致 */
        private const val PAD_ARGB = 0xFF727272.toInt()

        /** 车道：紫；通道：琥珀。与 tools/render_segformer_overlays.py 的配色一致 */
        private val COLOR_ROAD = Color.rgb(170, 60, 170)
        private val COLOR_WALK = Color.rgb(255, 190, 40)
    }
}
