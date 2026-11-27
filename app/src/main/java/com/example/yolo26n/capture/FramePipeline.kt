package com.example.yolo26n.capture

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.example.yolo26n.Backend
import com.example.yolo26n.FrameResult
import com.example.yolo26n.ModelSpec
import com.example.yolo26n.SnapshotMeta
import com.example.yolo26n.SnapshotSaver
import com.example.yolo26n.Yolo26Detector
import java.util.concurrent.ExecutorService

/**
 * 帧处理管线：拿到 [Frame] 之后的一切——检测器生命周期、推理、判决、存图。
 *
 * 从 `MainActivity.analyze()` 拆出来，逻辑逐行等价。拆出来的意义是：
 * 这一层已经和采集栈无关了，ARCore 帧进来也走同一条路。
 *
 * 线程契约（与拆分前完全一致，**不要放松**）：
 * - 单实例检测器，只在 [executor] 的那一条线程上调用 `detect()` / 重建 / `close()`；
 *   [Yolo26Detector] 内部无锁，靠"单线程串行"保证正确。
 * - [process] 由帧源在自己的分析线程上调用（就是同一个 executor），因此处理是串行的。
 */
class FramePipeline(
    private val appContext: Context,
    private val executor: ExecutorService,
    private val spaceRunner: SpaceRunner,
    private val models: List<ModelSpec>,
    initialModelIndex: Int,
    private val initialBackendOverride: Backend?,
    private val forceGpu: Boolean,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        /** 一帧处理完，回 UI 线程更新叠加层与面板 */
        fun onAnalyzed(
            result: FrameResult,
            width: Int,
            height: Int,
            modelLabel: String,
            backend: Backend,
            spaceTexts: List<String>,
            /** 走廊分割色块；null = 本帧没跑或未启用 */
            mask: Bitmap?
        )

        /** 存图结束（成功或失败），调用方负责弹提示并恢复按钮 */
        fun onSnapshotFinished(message: String)
    }

    @Volatile
    var modelIndex: Int = initialModelIndex
        private set

    /** 后端正常运行期覆盖：命令行 A/B、以及 GPU 异常后自动降级 */
    @Volatile
    private var backendOverride: Backend? = initialBackendOverride

    @Volatile
    private var forceCpuRebuild = false

    /**
     * 走廊分割器。null = 未启用——不注入就一个字节都不会多花。
     * 生命周期由 MainActivity 持有（15 MB 模型，加载要 1 s 级，不要在帧回调里创建）。
     */
    @Volatile
    var segmenter: com.example.yolo26n.seg.Segmenter? = null

    @Volatile
    var segmentEnabled: Boolean = false

    /**
     * 两次分割之间的最小间隔（毫秒）。
     *
     * 不是"每 N 帧"——帧率本身会变，按时间控才稳。
     * 实测：CPU 328–406 ms、QNN/NPU 82–88 ms。取 300 ms 是让 NPU 跑到约 3 Hz，
     * 占空比 ~28%；segBusy 时直接跳过，不会排队。换回 CPU 时会自动降到 ~1 Hz。
     */
    @Volatile
    var segmentIntervalMs: Long = 300L

    /** 分割线程。它跑在独立线程上：秒级开销压进分析线程会把检测拖到 1 fps */
    private val segExec: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "seg-worker").apply { priority = Thread.NORM_PRIORITY - 1 }
        }

    @Volatile
    private var segBusy = false

    private var nextSegAtMs = 0L

    /**
     * 最近一次分割结果，由 seg 线程发布、UI 线程读取。
     *
     * 用"最新值"而不是"每帧回调"：分割 0.8 Hz、检测 4 Hz，两者本来就不同步。
     */
    @Volatile
    var latestMask: Bitmap? = null
        private set

    /**
     * 分层录制器。null = 没开。
     * 生命周期由 MainActivity 持有；写盘在它自己的线程上，跟不上就丢帧不排队。
     */
    @Volatile
    var recorder: LayerRecorder? = null

    @Volatile
    var lastSegmentMs: Float = 0f
        private set

    /** 分割实际用的后端（gpu/cpu），一起打日志便于现场判断有没有静默回落 */
    @Volatile
    var segBackendNote: String = "cpu"
        private set

    private var segTick = 0

    @Volatile
    private var detector: Yolo26Detector? = null

    @Volatile
    private var detectorModel = -1

    @Volatile
    private var detectorBackend = Backend.CPU

    @Volatile
    private var saveRequested = false

    /** 调试/脚本用：`--es save 1` 启动后自动存一张。只在分析线程读写 */
    private var autoSaveCountdown = 0

    /**
     * 分析线程自己的 fps 窗口（400 ms）。
     * 不能复用 UI 线程那个：它在 UI 线程每秒才算一次，而存图可能发生在第 0.8 秒，
     * 那时 fps 还是 0，写进 EXIF 就是一条废数据。这个窗口专供元数据用。
     */
    private var metaFrames = 0
    private var metaStart = 0L

    @Volatile
    private var analysisFps = 0f

    /** 切模型：重置后端覆盖，这样从 26n 切回 26s 时还能再试一次 GPU */
    fun setModel(idx: Int) {
        modelIndex = idx
        backendOverride = initialBackendOverride
        forceCpuRebuild = false
    }

    /** @return false 表示已有一个存图请求在排队，本次忽略（保持按钮行为与拆分前一致） */
    fun requestSave(): Boolean {
        if (saveRequested) return false
        saveRequested = true
        return true
    }

    fun scheduleAutoSave(frames: Int) {
        autoSaveCountdown = frames
    }

    /** 处理一帧。**本方法负责 close 传进来的 frame** */
    fun process(frame: Frame, conf: Float) {
        var activeBackend: Backend? = null
        try {
            val idx = modelIndex
            val backend = backendOverride ?: models[idx].backend
            var det = detector
            if (det == null || detectorModel != idx || detectorBackend != backend || forceCpuRebuild) {
                det?.close()
                forceCpuRebuild = false
                det = Yolo26Detector(appContext, models[idx], backend, forceGpu = forceGpu)
                detector = det
                detectorModel = idx
                detectorBackend = backend
            }
            activeBackend = det.actualBackend

            val upright = frame.bitmap
            val result = det.detect(upright, conf)
            val spaceTexts = spaceRunner.run(result, frame)

            // 分割异步派发，**不阻塞检测**：它慢一个数量级，同步跑会把 4 fps 拖到 1 fps
            maybeScheduleSegmentation(upright)
            val mask = if (segmentEnabled) latestMask else null

            // 分层录制：在帧被回收之前提交，内部会先复制一份
            recorder?.offer(
                upright, result.detections, spaceTexts, mask,
                spaceRunner.lastVerdict, System.currentTimeMillis()
            )

            // 端到端帧率：只用分析线程自己的时钟，这样存图时不会读到 UI 线程那个还没更新的 0
            metaFrames++
            val nowNs = System.nanoTime()
            if (metaStart == 0L) metaStart = nowNs
            val elNs = nowNs - metaStart
            if (elNs >= 400_000_000L) {
                analysisFps = metaFrames * 1e9f / elNs
                metaFrames = 0
                metaStart = nowNs
            }

            // 脚本化触发：倒数到 0 就当作按了一次「存图」
            if (autoSaveCountdown > 0) {
                autoSaveCountdown--
                if (autoSaveCountdown == 0) saveRequested = true
            }

            // 存图必须赶在 recycle 之前——合成要用这一帧的像素
            if (saveRequested) {
                saveRequested = false
                captureSnapshot(
                    frame, result, models[idx].label, det.actualBackend, spaceTexts, conf
                )
            }

            callbacks.onAnalyzed(
                result, upright.width, upright.height,
                models[idx].label, det.actualBackend, spaceTexts, mask
            )
        } catch (t: Throwable) {
            // 分析线程抛未捕获异常会静默死亡（预览冻结、日志断流）。
            // 兜住并把后端强制切回 CPU，下一帧自动重建——避免设备/驱动差异把画面永久冻住。
            Log.e(TAG, "analyze 异常，下一帧强制按 CPU 重建：${t.javaClass.simpleName}: ${t.message}", t)
            if (activeBackend == Backend.GPU) {
                backendOverride = Backend.CPU
                forceCpuRebuild = true
            }
            // 异常路径也可能把存图请求吞掉，别让按钮一直停在 disabled
            if (saveRequested) {
                saveRequested = false
                callbacks.onSnapshotFinished("")
            }
        } finally {
            frame.close()
        }
    }

    /**
     * 合成「原始帧 + 框」并保存，同时把模型/芯片/实时指标写进 EXIF。
     * 跑在分析线程上，会吃掉一帧。
     */
    private fun captureSnapshot(
        frame: Frame,
        result: FrameResult,
        modelLabel: String,
        backend: Backend,
        spaceTexts: List<String>,
        conf: Float
    ) {
        val meta = SnapshotMeta(
            modelLabel = modelLabel,
            backend = backend.name.lowercase(),
            // 窗口还没攒够时（前 400 ms）退回纯推理吞吐，至少不是 0
            fps = if (analysisFps > 0f) analysisFps
            else 1000f / (result.preMs + result.inferMs + result.postMs).coerceAtLeast(1f),
            conf = conf,
            preMs = result.preMs,
            inferMs = result.inferMs,
            postMs = result.postMs,
            detections = result.detections.size,
            width = frame.bitmap.width,
            height = frame.bitmap.height
        )
        val msg = try {
            val where = SnapshotSaver.save(
                appContext, frame.bitmap, result.detections, meta, spaceTexts
            )
            Log.i(TAG, "snapshot saved: $where | ${meta.summary} | soc=$socTag")
            "已保存 ${result.detections.size} 个框\n$where"
        } catch (t: Throwable) {
            Log.e(TAG, "snapshot failed", t)
            "保存失败：${t.message ?: t.javaClass.simpleName}"
        }
        callbacks.onSnapshotFinished(msg)
    }

    /**
     * 关闭。顺序是硬约束：
     * 先排队、再停机——close 一定排在手头那一帧之后，且在同一分析线程执行。
     * 不能用 awaitTermination 赌时间——GPU 冷启动首帧可能编译 1–2 s，超时后强关会在
     * interpreter.run() 还在 native 里跑的时候释放句柄，直接 SIGSEGV。
     */
    fun close() {
        recorder?.stop()
        try {
            // 在任务真正执行时读取 detector，覆盖"销毁时正在重建模型"的情况
            executor.execute { detector?.close() }
        } catch (ignored: Throwable) {
            // 执行器已关闭，交给 GC；宁可泄漏也不要崩
        }
        executor.shutdown()
    }

    /**
     * 派发一次分割（如果到点了、且上一次还没跑完）。
     *
     * 关键点：给工作线程的是**位图副本**。`upright` 归 Frame 所有，
     * run() 返回后会被回收，跨线程直接持有会读到已释放的内存。
     */
    private fun maybeScheduleSegmentation(frame: Bitmap) {
        val seg = segmenter ?: return
        if (!segmentEnabled || segBusy) return
        val now = System.currentTimeMillis()
        if (now < nextSegAtMs) return
        val copy = runCatching { frame.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
        segBusy = true
        nextSegAtMs = now + segmentIntervalMs
        segExec.execute {
            try {
                val m = seg.segment(copy)
                latestMask = m.bitmap
                lastSegmentMs = m.ms
                segBackendNote = seg.actualBackend
            } catch (t: Throwable) {
                // 失败绝不影响检测：色块留在上一帧，最多是"旧一点"
                Log.w(TAG, "分割失败：${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { copy.recycle() }
                segBusy = false
            }
        }
    }

    /**
     * 在**分割线程**上创建 Segmenter。
     *
     * GPU delegate 的 GL 上下文与创建它的线程绑定。之前在分析线程 new、却在 seg 线程
     * invoke，结果是相机管线直接停摆（无异常、CPU 3%）。所以创建与推理必须在同一线程。
     */
    fun loadSegmenterAsync(
        factory: () -> com.example.yolo26n.seg.Segmenter?,
        onDone: (com.example.yolo26n.seg.Segmenter?, Long) -> Unit
    ) {
        val t0 = System.currentTimeMillis()
        segExec.execute {
            val s = try {
                factory()
            } catch (t: Throwable) {
                Log.e(TAG, "分割模型加载失败：${t.javaClass.simpleName}: ${t.message}", t)
                null
            }
            val cost = System.currentTimeMillis() - t0
            if (s != null) segmenter = s
            android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(s, cost) }
        }
    }

    /** 关掉分割线程（MainActivity.onDestroy 调用） */
    fun shutdownSegmentation() {
        segmentEnabled = false
        segExec.shutdown()
        latestMask = null
    }

    /** 只给日志用的一句话芯片标识，真正的芯片信息由 SnapshotMeta 写进 EXIF */
    private val socTag: String
        get() = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            "${android.os.Build.SOC_MANUFACTURER}/${android.os.Build.SOC_MODEL}"
        } else {
            android.os.Build.HARDWARE
        }

    private companion object {
        const val TAG = "Yolo26"
    }
}
