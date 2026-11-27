package com.example.yolo26n

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import kotlin.random.Random
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.example.yolo26n.audio.SpatialAudio
import com.example.yolo26n.capture.AnalysisRate
import com.example.yolo26n.capture.CameraXFrameSource
import com.example.yolo26n.capture.Frame
import com.example.yolo26n.capture.FramePipeline
import com.example.yolo26n.capture.FrameSource
import com.example.yolo26n.capture.SourceConfig
import com.example.yolo26n.seg.Segmenter
import com.example.yolo26n.capture.SourceError
import com.example.yolo26n.capture.SpaceRunner
import com.example.yolo26n.guide.GuideCsvLogger
import com.example.yolo26n.guide.HeadingGuideRunner
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 界面 + 装配。
 *
 * 2026-11-22 起，相机与推理都搬到了 `capture/`：这里只负责
 * ① UI 与黑屏省电 ② 把帧源、管线、判决器接起来 ③ 把结果画到屏幕上。
 *
 * 这样做的直接原因是 ARCore：一个相机同时只能有一个 client，而 ARCore 与 CameraX
 * 不能共存。把"怎么拿到帧"切出去之后，换采集栈就只是换一个 [FrameSource] 实现。
 */
class MainActivity : ComponentActivity(), FrameSource.Listener {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var statsText: TextView
    private lateinit var lensButton: Button
    private lateinit var confButton: Button
    private lateinit var modelButton: Button
    private lateinit var saveButton: Button

    private var useUltrawide = false

    /** 前置摄像头。所有机型都有，比"切超广角"更适合当按钮 */
    /** 本机是否真的能切到超广角。onBound 时按后摄数量决定，决定按钮是否可点 */
    private var ultrawideAvailable = false

    /**
     * 阈值扫过的实测区间：误报集中在 0.29–0.34，正确的小目标检测分布在 0.27–0.41，
     * 两段重叠 → 0.35 是唯一能砍掉全部已知误报、又留住 0.36/0.38 正确框的分界点。
     * 这只能降低噪声，改不了"塑料凳被判成 suitcase 0.82"这种高置信错判。
     */
    private val confSteps = floatArrayOf(0.25f, 0.35f, 0.50f, 0.65f)

    /** UI 线程改、分析线程读（要写进 EXIF 的 conf），加 volatile 保证读到的是同一个值 */
    @Volatile
    private var confIndex = 1

    /** 推理串行化：单线程，天然对相机背压，不会堆积帧。帧源与管线共用这一条线程 */
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    /**
     * 模型选择要跨「横竖屏切换 / 熄屏 / 重启应用」保留，所以存盘而不是只放内存。
     * 存 label 而不是下标：MODELS 的顺序调整过（26s 现在排第一），下标会错位。
     */
    private val prefs by lazy { getSharedPreferences("yolo26", MODE_PRIVATE) }

    /* ---------- 采集与处理 ---------- */

    private lateinit var source: FrameSource
    private lateinit var pipeline: FramePipeline
    private lateinit var spaceRunner: SpaceRunner

    /** 俯仰角来源。挂脖场景下它是距离精度的天花板，见 ImuPitch 类注释 */
    private lateinit var imu: ImuPitch

    /** TTS + 震动。判决结果如果不"说出去"，前面所有层对使用者都是不可见的 */
    private lateinit var speaker: Speaker

    /** 空间提示通道；null = 未启用或降级，所有调用变 no-op */
    private var spatialAudio: SpatialAudio? = null

    /** 物理子相机 id（`--es physical 2`）；null = 不指定，走逻辑相机默认镜头 */
    private var physicalCameraId: String? = null

    /* ---------- 航向引导（veering，默认关闭） ---------- */

    private lateinit var guideButton: Button

    /** null = 未启用（默认）。启用条件是 guide=true 且空间音频可用 */
    private var guideRunner: HeadingGuideRunner? = null

    /** 走廊分割。null = 还没加载（开关第一次打开时在后台线程加载） */
    @Volatile
    private var segmenter: Segmenter? = null
    private var segEnabled = false
    private var segIntervalMs = 1200L

    /** 分割后端：qnn(HTP/NPU) / gpu / cpu。--es segbe 可覆盖；任何失败自动回落 cpu */
    private var segBackend = "qnn"

    /** 模型布局：nchw / nhwc。--es segmodel nhwc 可独立指定，用来做同文件跨后端对照 */
    private var segModel = "" 
    private var segButton: Button? = null
    private var lastMask: android.graphics.Bitmap? = null
    private var guideCsv: GuideCsvLogger? = null
    private var guideEnabled = false

    /* ---------- 低功耗黑屏（挂脖使用） ---------- */

    private lateinit var lowPowerLayer: View
    private lateinit var statusBadge: TextView
    private lateinit var counterText: TextView

    /** 分层录制器；null = 本次运行还没开过 */
    private var recorder: com.example.yolo26n.capture.LayerRecorder? = null
    private var recButton: Button? = null

    @Volatile
    private var lowPower = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val enterLowPowerTask = Runnable { enterLowPowerMode() }

    /** 上一次挪徽标的时间；0 表示还没摆过 */
    private var badgeShiftAtMs = 0L

    /** 最近一次出帧时间，给黑屏看门狗用 */
    @Volatile
    private var lastFrameAtMs = 0L

    /**
     * 黑屏看门狗：解绑预览在个别机型上可能把整个 session 停掉，分析流跟着断。
     * 一旦发现黑屏后不再出帧，就恢复预览并**停用自动黑屏**——
     * 宁可多耗电，也不能让它在黑屏状态下瞎掉。
     */
    private var lowPowerDisabled = false

    /**
     * 自动熄屏开关，**默认关闭**。
     *
     * 之前是"静置 8 s 自动黑屏"，演示/调试时经常在讲解中突然黑掉；改成显式开关，
     * 关着就完全不排调度。命令行 --ez screenoff true 可开机即开。
     */
    private var autoScreenOff = false

    private var screenButton: Button? = null
    private val lowPowerWatchdog = Runnable {
        if (!lowPower) return@Runnable
        if (System.currentTimeMillis() - lastFrameAtMs > 2_500) {
            Log.w(TAG, "黑屏后 2.5s 无分析帧：该机型解绑预览会连累分析，恢复预览并停用自动黑屏")
            lowPowerDisabled = true
            exitLowPowerMode()
            Toast.makeText(this, "该机型不支持纯黑屏，已保留预览", Toast.LENGTH_LONG).show()
        }
    }

    private var frames = 0
    private var windowStart = 0L

    /** UI 线程每秒更新、分析线程取来写进 EXIF，所以要 volatile */
    @Volatile
    private var fps = 0f

    /**
     * 分析节流目标帧率。
     *
     * 实测：26s@640 在 GPU 上 infer 80 ms，相机能给到约 12 FPS，程序把这 12 帧全吃了，
     * 进程稳定占用 40% 单核——注意这不全是推理，大头是每帧固定的 YUV→ARGB→FloatBuffer 转换。
     * 而这份负载对使用者没有对应收益：步行速度 1.2 m/s，6 FPS 时相邻两帧间只前进 20 cm。
     * 所以直接按比例砍：目标帧率越低，CPU/GPU 占空比越低，续航越长。
     *
     * 可用 `--ei fps N` 覆盖，便于实测对比。
     */
    @Volatile
    private var targetFps = 6

    /** 分析流宽度（4:3）。--ei anres 覆盖，默认 640 */
    private var analysisWidth = 640

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                throw IllegalStateException("CAMERA 权限被拒绝，本 Demo 没有其他输入源，直接退出")
            }
            startCamera()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.previewView)
        // 容器故意比内容略窄（见 AspectRatioFrameLayout），所以要用 FILL_CENTER 才填满；
        // 裁掉的那一点由叠加层同一套公式算进去，框与色块仍然对齐
        previewView.scaleType = androidx.camera.view.PreviewView.ScaleType.FILL_CENTER
        overlay = findViewById(R.id.overlay)
        statsText = findViewById(R.id.statsText)
        lensButton = findViewById(R.id.lensButton)
        logCameraCapabilities()
        confButton = findViewById(R.id.confButton)
        modelButton = findViewById(R.id.modelButton)
        saveButton = findViewById(R.id.saveButton)
        guideButton = findViewById(R.id.guideButton)
        segButton = findViewById(R.id.segButton)

        /* ---------- 判决层与输出 ---------- */

        // 挂脖高度直接决定所有距离的绝对尺度，必须可标定：--ef height 1.42
        val heightOverride = intent.getFloatExtra("height", 0f).takeIf { it > 0.3f }
        if (heightOverride != null) Log.i(TAG, "挂载高度覆盖为 $heightOverride m")

        imu = ImuPitch(this).apply { start() }
        // 语音 + 震动默认关闭：调试期间 TTS 会打断日志阅读，而且这台机器媒体音量为 0，
        // 验证不了任何东西。需要时加 --ez voice true 打开（代码保留，见 Speaker）。
        val voiceOn = intent.getBooleanExtra("voice", false)
        speaker = Speaker(this, silent = !voiceOn)
        speaker.start()

        Log.i(TAG, "语音/震动：${if (voiceOn) "启用（--ez voice true）" else "已关闭（加 --ez voice true 启用）"}")

        // 空间音频默认关闭（与 voice 一致）：它需要 HRTF 表 + 双耳耳机，属于实验通道。
        // 打开方式：--ez spatial true（可选 --ez tickinfo true 让 INFO 档也出声）
        val spatialOn = intent.getBooleanExtra("spatial", false)
        if (spatialOn) {
            spatialAudio = SpatialAudio.create(
                applicationContext,
                SpatialAudio.Config(tickInfo = intent.getBooleanExtra("tickinfo", false))
            )
            if (spatialAudio == null) {
                Log.w(TAG, "空间音频不可用（缺表 / native 加载失败），主链路不受影响")
            } else if (!spatialAudio!!.start()) {
                Log.w(TAG, "空间音频开流失败，已降级为静默")
            } else {
                Log.i(TAG, "空间音频已启动（$SPATIAL_HINT）")
            }
        } else {
            Log.i(TAG, "空间音频已关闭（加 --ez spatial true 启用）")
        }

        // ---- 航向引导：默认关闭。必须同时满足 guide=true 且空间音频可用 ----
        // 缺 HRTF 表时 spatialAudio 为 null，此时若还显示按钮，用户会以为"在引导"而其实没声音——
        // 静默失败是本项目反复踩过的坑，所以这里宁可让按钮不出现。
        guideEnabled = intent.getBooleanExtra("guide", false)
        if (guideEnabled && spatialAudio == null) {
            guideEnabled = false
            Log.w(TAG, "guide: 未启用（需要同时 --ez spatial true，且已 push HRTF 表）")
        }
        if (guideEnabled) {
            guideCsv = GuideCsvLogger(applicationContext).also {
                if (!it.open()) Log.w(TAG, "guide: CSV 不可用，只打 logcat")
            }
            guideRunner = HeadingGuideRunner(imu, spatialAudio!!, speaker, guideCsv).apply {
                start()
            }
            guideButton.visibility = View.VISIBLE
            guideButton.text = "guide: 关"
            Log.i(TAG, "guide 通道：已允许（短按武装并锁定，长按重锁）")
        } else {
            Log.i(TAG, "guide 通道：关闭（加 --ez guide true 启用）")
        }

        spaceRunner = SpaceRunner(imu, speaker, heightOverride ?: 1.35f, spatialAudio)

        /* ---------- 采集栈 ---------- */

        // 省电：--ei fps N 覆盖分析帧率，便于实测不同目标下的功耗与延迟
        intent.getIntExtra("fps", 0).takeIf { it > 0 }?.let {
            targetFps = it.coerceIn(1, 15)
            Log.i(TAG, "分析帧率覆盖为 $targetFps FPS")
        }
        // 自适应分析帧率：--ez rate true，帧率随步态/转身在 6–12 之间连续变化。
        // 与 --ei fps 互斥——显式固定值优先，否则「我想固定在 6」会被悄悄改掉。
        // 默认关闭：演示基线必须与 demo-261128-safe 逐行一致。
        // 分析流宽度：--ei anres 1280 试更高分辨率（默认 640）。4:3 不变，只是像素更多
        intent.getStringExtra("segmodel")?.takeIf { it in setOf("nchw", "nhwc") }?.let {
            segModel = it
            Log.i(TAG, "分割模型布局覆盖为 $it")
        }
        intent.getStringExtra("segbe")?.takeIf { it in setOf("qnn", "gpu", "cpu") }?.let {
            segBackend = it
            Log.i(TAG, "分割后端覆盖为 $it")
        }
        intent.getIntExtra("segms", 0).takeIf { it in 200..10000 }?.let {
            segIntervalMs = it.toLong()
            Log.i(TAG, "分割最小间隔覆盖为 ${it}ms")
        }
        analysisWidth = intent.getIntExtra("anres", 0)
            .takeIf { it >= 320 }
            ?.let { if (it % 4 == 0) it else (it / 4) * 4 }
            ?: 640
        if (analysisWidth != 640) Log.i(TAG, "分析分辨率覆盖为 ${analysisWidth}x${analysisWidth * 3 / 4}")

        val rateRequested = intent.getBooleanExtra("rate", false)
        val adaptiveRate = rateRequested && intent.getIntExtra("fps", 0) <= 0

        // 自动熄屏默认关；--ez screenoff true 开机即开，--ez keepon true 强制禁用
        // 启动即用超广角（调试/对比用；正常靠右上角按钮切）
        useUltrawide = intent.getBooleanExtra("ultrawide", false)
        if (useUltrawide) Log.i(TAG, "启动即用超广角（--ez ultrawide true）")

        autoScreenOff = intent.getBooleanExtra("screenoff", false)
        if (autoScreenOff) Log.i(TAG, "自动熄屏：开（--ez screenoff true）")
        if (intent.getBooleanExtra("keepon", false)) {
            lowPowerDisabled = true
            Log.i(TAG, "自动黑屏已禁用（--ez keepon true）")
        }

        // 后端：命令行可临时覆盖（A/B 对比用），否则完全由 ModelSpec 决定
        val initialBackendOverride = when (val be = intent.getStringExtra("backend")) {
            null -> null
            "cpu" -> Backend.CPU
            "gpu" -> Backend.GPU
            else -> {
                Log.w(TAG, "未知 backend=$be，可选：cpu / gpu")
                null
            }
        }

        // 模型优先级：命令行 > 上次的选择 > 默认（MODELS[0] = 26s-640/GPU）
        val fromIntent = intent.getStringExtra("model")
        val intentIdx = if (fromIntent == null) -1 else MODELS.indexOfFirst { it.label == fromIntent }
        if (fromIntent != null && intentIdx < 0) {
            Log.w(TAG, "未知 model=$fromIntent，可选：${MODELS.map { it.label }}")
        }
        val savedIdx = MODELS.indexOfFirst { it.label == prefs.getString(KEY_MODEL, null) }
        val startIdx = when {
            intentIdx >= 0 -> intentIdx
            savedIdx >= 0 -> savedIdx
            else -> 0
        }
        modelButton.text = MODELS[startIdx].label
        Log.i(TAG, "启动模型=${MODELS[startIdx].label}（来源=${when {
            intentIdx >= 0 -> "intent"
            savedIdx >= 0 -> "上次选择"
            else -> "默认"
        }}）")

        pipeline = FramePipeline(
            appContext = applicationContext,
            executor = analysisExecutor,
            spaceRunner = spaceRunner,
            models = MODELS,
            initialModelIndex = startIdx,
            initialBackendOverride = initialBackendOverride,
            forceGpu = intent.getBooleanExtra("forcegpu", false),
            callbacks = object : FramePipeline.Callbacks {
                override fun onAnalyzed(
                    result: FrameResult,
                    width: Int,
                    height: Int,
                    modelLabel: String,
                    backend: Backend,
                    spaceTexts: List<String>,
                    mask: android.graphics.Bitmap?
                ) {
                    // 管线在分析线程上回调；叠加层与统计面板必须回 UI 线程改（与拆分前一致）
                    runOnUiThread { onFrame(result, width, height, modelLabel, backend, spaceTexts, mask) }
                }

                override fun onSnapshotFinished(message: String) {
                    runOnUiThread {
                        if (message.isNotEmpty()) {
                            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                        }
                        saveButton.isEnabled = true
                    }
                }
            }
        )

        // 脚本化留证：am start --es save 1 → 启动后自动存一张，等价于点一次「存图」
        // 14 帧（GPU 下约 1.4 s）是为了让 400 ms 的 fps 窗口先攒出有效值
        if (intent.getBooleanExtra("save", false)) {
            pipeline.scheduleAutoSave(14)
            Log.i(TAG, "已排期自动存图：14 帧后触发")
        }

        physicalCameraId = intent.getStringExtra("physical")
        physicalCameraId?.let { Log.i(TAG, "物理相机覆盖：physical=$it（厂商可拒绝，拒绝时不报错）") }
        source = CameraXFrameSource(this, previewView, analysisExecutor).also { cx ->
            if (adaptiveRate) {
                // 运动量只有 IMU 知道，帧源拿不到传感器，所以在这里注入
                cx.motionSource = { AnalysisRate.motionLevel(imu.gaitStd, imu.yawRateDegPerSec) }
                Log.i(TAG, "分析帧率：自适应 6–12 FPS（步态/转身驱动，采集上限 ${CAPTURE_FPS} FPS）")
            } else if (rateRequested) {
                Log.w(TAG, "rate 与 fps 同时给出，按固定 $targetFps FPS 执行")
            }
        }

        /* ---------- 交互 ---------- */

        lensButton.setOnClickListener {
            if (!ultrawideAvailable) return@setOnClickListener
            useUltrawide = !useUltrawide
            updateLensButton()
            startCamera()
            scheduleLowPower()
        }

        recButton = findViewById(R.id.recButton)
        recButton?.setOnClickListener {
            val dir = getExternalFilesDir(null) ?: filesDir
            val r = recorder
            if (r == null || !r.running) {
                val nr = com.example.yolo26n.capture.LayerRecorder(dir)
                try {
                    val session = nr.start()
                    recorder = nr
                    pipeline.recorder = nr
                    recButton?.text = "录制：开 0"
                    Toast.makeText(this, "开始分层录制", Toast.LENGTH_SHORT).show()
                    Log.i(TAG, "分层录制目录：${session.absolutePath}")
                } catch (t: Throwable) {
                    Log.e(TAG, "录制启动失败：${t.javaClass.simpleName}: ${t.message}", t)
                    Toast.makeText(this, "录制启动失败", Toast.LENGTH_LONG).show()
                }
            } else {
                r.stop()
                pipeline.recorder = null
                recButton?.text = "录制：关"
                Toast.makeText(this, "已保存 ${r.written} 帧（丢弃 ${r.dropped}）", Toast.LENGTH_LONG).show()
            }
        }

        screenButton = findViewById(R.id.screenButton)
        screenButton?.setOnClickListener {
            autoScreenOff = !autoScreenOff
            updateScreenButton()
            if (autoScreenOff) {
                scheduleLowPower()
            } else {
                // 关掉开关时如果正黑着，立刻恢复；否则用户会以为按钮坏了
                uiHandler.removeCallbacks(enterLowPowerTask)
                if (lowPower) exitLowPowerMode()
            }
            Log.i(TAG, "自动熄屏：${if (autoScreenOff) "开" else "关"}")
        }
        updateScreenButton()
        confButton.setOnClickListener {
            confIndex = (confIndex + 1) % confSteps.size
            confButton.text = String.format(Locale.US, "conf %.2f", confSteps[confIndex])
            scheduleLowPower()
        }
        confButton.text = String.format(Locale.US, "conf %.2f", confSteps[confIndex])
        saveButton.setOnClickListener {
            // 只置标志，真正的合成/写盘放在下一帧的分析线程上，避免主线程做 1 MB 的位图操作
            if (pipeline.requestSave()) saveButton.isEnabled = false
            scheduleLowPower()
        }
        modelButton.setOnClickListener {
            setModel((pipeline.modelIndex + 1) % MODELS.size)
        }
        guideButton.setOnClickListener {
            val r = guideRunner ?: return@setOnClickListener
            val next = !r.armed
            r.arm(next)
            // 武装即锁当前朝向：少按一次，且"刚站直时按下"本来就是最自然的锁定时机
            if (next) {
                if (!r.relock()) {
                    speaker.guideLockFailed()
                    r.arm(false)
                }
            }
            updateGuideButton()
            scheduleLowPower()
        }
        guideButton.setOnLongClickListener {
            val r = guideRunner ?: return@setOnLongClickListener false
            if (!r.relock()) speaker.guideLockFailed()
            updateGuideButton()
            true
        }

        // 走廊分割：默认关。模型 15 MB，第一次打开时在分析线程后台加载，
        // 期间分析线程被占用约 1 s（检测暂停、预览不冻）；加载完自动开始出图。
        segButton?.setOnClickListener {
            Log.i(TAG, "分割按钮点击：segEnabled=$segEnabled hasSegmenter=${segmenter != null}")
            if (segEnabled) disableSegmentation() else enableSegmentation()
        }

        // 命令行开关：--ez seg true 启动即开。除了省去点按，也便于 A/B 对比
        // （同一段路分别带/不带分割各走一遍，看 seg 耗时与 FPS 的差）
        if (intent.getBooleanExtra("seg", false)) {
            Log.i(TAG, "命令行要求启动即开分割")
            segButton?.post { enableSegmentation() }
        }

        // 低功耗黑屏：点任意位置退出（挂脖时手能够到胸前）
        counterText = findViewById(R.id.counterText)
        // 长按清零：下一段演示前不重启 App 也能重新计数。用长按而不是单击，
        // 避免讲解时手滑把数字清掉
        counterText.setOnLongClickListener {
            spaceRunner.resetStats()
            counterText.text = spaceRunner.statLine
        recorder?.takeIf { it.running }?.let { recButton?.text = "录制：开 ${it.written}" }
            Toast.makeText(this, "计数已清零", Toast.LENGTH_SHORT).show()
            true
        }

        lowPowerLayer = findViewById(R.id.lowPowerLayer)
        statusBadge = findViewById(R.id.statusBadge)
        lowPowerLayer.setOnClickListener {
            // 引导已武装时，黑屏状态下单击整屏 = 重新锁定。
            // 走路中要重锁，不可能去点右上角那个 12sp 的按钮——整屏是唯一够得着的目标。
            val r = guideRunner
            if (r != null && r.armed) {
                if (!r.relock()) speaker.guideLockFailed()
                updateGuideButton()
                // 保持黑屏，不退出
            } else {
                exitLowPowerMode()
            }
        }
        lowPowerLayer.setOnLongClickListener {
            // 长按始终退出黑屏（回到按钮与统计面板）
            if (lowPower) exitLowPowerMode()
            true
        }

        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) startCamera() else permissionLauncher.launch(Manifest.permission.CAMERA)

        // 挂脖场景：起来后先给人几秒调整位置，然后自动黑屏
        scheduleLowPower()
    }

    /* ---------- 帧源回调 ---------- */

    override fun onFrame(frame: Frame) {
        // 管线负责 close 这一帧；这里只决定当前置信度阈值
        pipeline.process(frame, confSteps[confIndex])
    }

    /**
     * 旋转不重建 Activity（见 AndroidManifest 的 configChanges），所以这里的活是：
     * 把新方向告诉 CameraX，并让 4:3 容器按新宽高比重新量一次。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val rot = previewView.display?.rotation ?: android.view.Surface.ROTATION_0
        (source as? CameraXFrameSource)?.onDisplayRotationChanged(rot)
        findViewById<View>(R.id.viewport)?.requestLayout()
        Log.i(TAG, "配置变化：rotation=$rot，视口重新布局；分割=${segEnabled} 熄屏=${autoScreenOff} 超广角=${useUltrawide}")
    }

    override fun onBound(backCameraCount: Int, ultrawideAvailableFromSource: Boolean) {
        ultrawideAvailable = ultrawideAvailableFromSource
        if (!ultrawideAvailable) useUltrawide = false
        lensButton.isEnabled = ultrawideAvailable
        updateLensButton()
        // 相机重建后判决器要复位，否则上一颗镜头的节流状态会带过来
        spaceRunner.reset()
        Log.i(TAG, "相机已绑定，空间层复位；h=${spaceRunner.mountHeightM}m")
    }

    override fun onError(error: SourceError) {
        // 静默失败对这类设备是最糟的失效模式：用户会以为"前方安全"
        Log.e(TAG, "帧源错误：$error")
        Toast.makeText(this, "相机不可用（$error）", Toast.LENGTH_LONG).show()
    }

    private fun startCamera() {
        source.configure(
            SourceConfig(
                targetFps = targetFps,
                ultrawide = useUltrawide,
                captureFps = CAPTURE_FPS,
                analysisWidth = analysisWidth,
                // 物理子相机：--es physical 2 之类。仅调试用——厂商可能拒绝且不报错，
                // 所以默认 null 走原路径。
                physicalCameraId = physicalCameraId
            )
        )
        source.start(this)
    }

    /** 切模型：落盘 + 重置后端覆盖，这样从 26n 切回 26s 时还能再试一次 GPU */
    private fun setModel(idx: Int) {
        pipeline.setModel(idx)
        modelButton.text = MODELS[idx].label
        prefs.edit().putString(KEY_MODEL, MODELS[idx].label).apply()
        Log.i(TAG, "切模型 -> ${MODELS[idx].label}")
        scheduleLowPower()
    }

    /* ---------- 低功耗黑屏（挂脖使用） ---------- */

    /**
     * 整屏纯黑，只留一个状态徽标。
     *
     * 为什么不是「调低亮度」：OLED 上 #FF000000 的像素完全不发光，大面积黑才是真省电；
     * 调亮度只影响亮点（徽标这么点面积可忽略），对黑区没有额外收益。
     *
     * 为什么必须 `previewView.visibility = GONE` 而不能只盖一层黑：
     * PreviewView 默认实现是 SurfaceView，位于应用窗口**下面**，普通 View 盖不住它，
     * 而且它仍在每帧渲染并参与合成。隐藏才会真正停掉这条渲染通路。
     * 相机采集与分析不受影响——UseCase 绑定还在，我们只是不显示它。
     */
    private fun enterLowPowerMode() {
        if (lowPower) return
        lowPower = true
        uiHandler.removeCallbacks(enterLowPowerTask)
        previewView.visibility = View.GONE
        overlay.visibility = View.GONE
        setControlsVisible(false)
        lowPowerLayer.visibility = View.VISIBLE
        badgeShiftAtMs = 0L // 进来先摆一次，别固定在同一处

        // 真正省电的一步：把预览 use case 从 session 里摘掉。
        // 之后相机只为分析流采集，不再输出预览帧、也不再做显示合成。
        source.setPreviewEnabled(false)

        uiHandler.postDelayed(lowPowerWatchdog, 3_000L)
        Log.i(TAG, "进入低功耗黑屏（预览已解绑，采集与分析继续）")
    }

    private fun exitLowPowerMode() {
        if (!lowPower) return
        lowPower = false
        uiHandler.removeCallbacks(lowPowerWatchdog)
        lowPowerLayer.visibility = View.GONE
        previewView.visibility = View.VISIBLE
        overlay.visibility = View.VISIBLE
        setControlsVisible(true)

        source.setPreviewEnabled(true)

        scheduleLowPower()
        Log.i(TAG, "退出低功耗黑屏")
    }

    /** 无操作 [LOW_POWER_DELAY_MS] 后自动进入；任何一次点按都会重新计时 */
    private fun scheduleLowPower() {
        uiHandler.removeCallbacks(enterLowPowerTask)
        if (!autoScreenOff) return      // 开关关着：一次都不排
        if (lowPowerDisabled) return    // 看门狗判定过这台机型不行，就别再试
        uiHandler.postDelayed(enterLowPowerTask, LOW_POWER_DELAY_MS)
    }

    /**
     * 打印每颗相机的朝向、焦距、物理子相机。
     *
     * 只在需要判断"能不能切超广角"时看：厂商常把超广角藏在逻辑相机后面，
     * 只能通过 LOGICAL_MULTI_CAMERA 的 physical ids 访问。
     */
    private fun logCameraCapabilities() {
        runCatching {
            val cm = getSystemService(android.hardware.camera2.CameraManager::class.java)
            val ids = cm.cameraIdList
            Log.i(TAG, "公开相机 ${ids.size} 颗：${ids.joinToString()}")
            for (id in ids) {
                val ch = cm.getCameraCharacteristics(id)
                val facing = when (ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)) {
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "后"
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "前"
                    else -> "外"
                }
                val focal = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.joinToString(",") ?: "?"
                val phys = if (android.os.Build.VERSION.SDK_INT >= 29) {
                    ch.physicalCameraIds.joinToString(",").ifEmpty { "无" }
                } else "n/a"
                Log.i(TAG, "  相机 $id 朝向=$facing 焦距=[$focal] 物理子相机=[$phys]")
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    for (pid in ch.physicalCameraIds) {
                        runCatching {
                            val pc = cm.getCameraCharacteristics(pid)
                            val pf = pc.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                                ?.joinToString(",") ?: "?"
                            Log.i(TAG, "     └ 物理 $pid 焦距=[$pf]")
                        }
                    }
                }
            }
        }.onFailure { Log.w(TAG, "相机能力枚举失败：${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun updateLensButton() {
        lensButton.text = when {
            !ultrawideAvailable -> "镜头：无超广角"
            useUltrawide -> "镜头：超广角"
            else -> "镜头：主摄"
        }
    }

    private fun updateScreenButton() {
        screenButton?.text = if (autoScreenOff) "熄屏：开" else "熄屏：关"
    }

    /** 开分割。已加载过的直接挂上，否则在分析线程后台加载（约 100 ms，实测 97 ms） */
    private fun enableSegmentation() {
        if (segEnabled) return
        val existing = segmenter
        if (existing != null) {
            segEnabled = true
            pipeline.segmenter = existing
            pipeline.segmentEnabled = true
            pipeline.segmentIntervalMs = segIntervalMs
            updateSegButton()
            return
        }
        segButton?.text = "分割：加载中…"
        segButton?.isEnabled = false
        // 创建与推理都必须在同一个线程：GPU delegate 的 GL 上下文绑定创建线程，
        // 跨线程 invoke 会让相机管线直接停摆（实测：无异常，分析帧归零）
        pipeline.loadSegmenterAsync(
            factory = {
                Segmenter(
                    applicationContext,
                    // 默认用 NHWC：CPU 上比 NCHW 快三成（布局重写去掉了 transpose），
                    // 也是唯一有可能上 GPU 的版本
                    asset = if (segModel == "nchw") Segmenter.NCHW_ASSET
                    else Segmenter.NHWC_ASSET,
                    backend = segBackend
                )
            }
        ) { s, cost ->
            segButton?.isEnabled = true
            if (s == null) {
                segButton?.text = "分割：不可用"
                Toast.makeText(this, "分割模型加载失败", Toast.LENGTH_LONG).show()
                return@loadSegmenterAsync
            }
            segmenter = s
            intent.getStringExtra("segimg")?.let {
                s.debugInputPath = it
                s.debugInputRepeat = intent.getBooleanExtra("segloop", false)
                Log.i(TAG, "分割诊断图：$it（重复=${s.debugInputRepeat}）")
            }
            if (intent.getBooleanExtra("segdump", false)) {
                s.verbose = true
                s.debugDir = getExternalFilesDir(null)
                Log.i(TAG, "分割掩码将转储到 ${s.debugDir}")
            }
            pipeline.segmenter = s
            pipeline.segmentEnabled = true
            pipeline.segmentIntervalMs = segIntervalMs
            segEnabled = true
            Log.i(TAG, "分割已启用，加载耗时 ${cost}ms")
            updateSegButton()
        }
    }

    private fun disableSegmentation() {
        segEnabled = false
        pipeline.segmentEnabled = false
        lastMask = null
        overlay.update(emptyList(), 4, 3, emptyList(), null)
        updateSegButton()
    }

    private fun updateSegButton() {
        val b = segButton ?: return
        b.text = when {
            segEnabled -> "分割：开 %.0fms".format(pipeline.lastSegmentMs)
            segmenter != null -> "分割：关（已加载）"
            else -> "分割：关"
        }
    }

    private fun updateGuideButton() {
        val r = guideRunner ?: return
        guideButton.text = r.statusLine
    }

    private fun setControlsVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        lensButton.visibility = v
        modelButton.visibility = v
        confButton.visibility = v
        saveButton.visibility = v
        // 引导按钮只在总开关打开时才谈显隐，否则一直是 GONE
        if (guideEnabled) guideButton.visibility = v
        segButton?.visibility = v
        screenButton?.visibility = v
        recButton?.visibility = v
        statsText.visibility = v
    }

    /**
     * 徽标内容 + 防烧屏微移。
     *
     * 每 [BADGE_SHIFT_MS] 把徽标挪到 ±12dp / ±8dp 内的随机位置：父容器是纯黑，
     * 挪走后旧位置仍然是黑的，等效于「换一批像素点亮」，避免同一组像素长期常亮留下残影。
     * 用平移而不是改字号/内容，是因为文字宽度会变、看起来像在跳。
     */
    private fun updateBadge(modelLabel: String, result: FrameResult) {
        statusBadge.text = String.format(
            Locale.US, "%s  %.1ffps  %d", modelLabel, fps, result.detections.size
        )
        val now = System.currentTimeMillis()
        if (badgeShiftAtMs != 0L && now - badgeShiftAtMs < BADGE_SHIFT_MS) return
        badgeShiftAtMs = now
        val dp = resources.displayMetrics.density
        statusBadge.translationX = (Random.nextFloat() * 2f - 1f) * 12f * dp
        statusBadge.translationY = (Random.nextFloat() * 2f - 1f) * 8f * dp
    }

    private fun onFrame(
        result: FrameResult,
        srcWidth: Int,
        srcHeight: Int,
        modelLabel: String,
        backend: Backend,
        spaceTexts: List<String>,
        mask: android.graphics.Bitmap? = null
    ) {
        // mask 为 null（未启用 / 本帧跳过）时沿用上一张，避免色块闪烁
        if (mask != null) lastMask = mask
        overlay.update(
            result.detections, srcWidth, srcHeight, spaceTexts,
            if (segEnabled) lastMask else null
        )
        lastFrameAtMs = System.currentTimeMillis()

        frames++
        val now = System.nanoTime()
        if (windowStart == 0L) windowStart = now
        val elapsed = now - windowStart
        if (elapsed >= 1_000_000_000L) {
            fps = frames * 1e9f / elapsed
            frames = 0
            windowStart = now
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "fps=%.1f be=%s conf=%.2f pre=%.1fms infer=%.1fms post=%.1fms dets=%d seg=%s",
                    fps,
                    backend.name.lowercase(),
                    confSteps[confIndex], result.preMs, result.inferMs, result.postMs,
                    result.detections.size,
                    // 分割耗时与后端：实测时只看这一行就够，不用点开按钮
                    if (segEnabled) "%.0fms/%s".format(pipeline.lastSegmentMs, pipeline.segBackendNote)
                    else "off"
                )
            )
        }

        statsText.text = String.format(
            Locale.US,
            "%s/%s\nFPS %.1f\ndets %d\nconf %.2f\npre   %.1f ms\ninfer %.1f ms\npost  %.1f ms\nseg   %.0f ms\npitch %.1f°\n%s",
            modelLabel,
            backend.name.lowercase(),
            fps, result.detections.size, confSteps[confIndex],
            result.preMs, result.inferMs, result.postMs,
            if (segEnabled) pipeline.lastSegmentMs else 0f,
            imu.pitchDeg, spaceRunner.lastVerdict
        )

        counterText.text = spaceRunner.statLine
        recorder?.takeIf { it.running }?.let { recButton?.text = "录制：开 ${it.written}" }

        // 引导状态 1 Hz 刷新（引导线程内部 10 Hz，但按钮文本没必要跟着抖）
        if (guideEnabled) updateGuideButton()
        if (segEnabled) updateSegButton()

        // 黑屏时只维护那一个徽标（含防烧屏微移）
        if (lowPower) updateBadge(modelLabel, result)
    }

    override fun onDestroy() {
        super.onDestroy()
        pipeline.shutdownSegmentation()
        recorder?.takeIf { it.running }?.stop()
        segmenter?.close()
        segmenter = null
        imu.stop()
        guideRunner?.stop()
        guideRunner = null
        guideCsv?.close()
        guideCsv = null
        speaker.stop()
        spatialAudio?.close()
        spatialAudio = null
        // 定时任务持有 Activity 引用，不摘掉会让它活到超时
        uiHandler.removeCallbacks(enterLowPowerTask)
        uiHandler.removeCallbacks(lowPowerWatchdog)
        // 先停源（不再有新帧），再关管线。管线内部会把手头的帧处理完再关检测器。
        runCatching { source.stop() }
        pipeline.close()
    }

    private companion object {
        const val SPATIAL_HINT = "push hrtf_table.bin 到 files/ 后可用"
        const val TAG = "Yolo26"

        /** 存模型 label（不是下标），见 prefs 字段注释 */
        const val KEY_MODEL = "model_label"

        /**
         * 相机采集帧率上限。分析与预览共用同一条 AE 帧率（同一个 camera），
         * 所以 15 FPS 对两边同时生效——预览会略"顿"，但这一页对视障用户本来就不看。
         */
        const val CAPTURE_FPS = 15

        /** 无操作多久后自动黑屏。留给挂脖后调整手机位置的时间 */
        const val LOW_POWER_DELAY_MS = 8_000L

        /** 徽标多久挪一次，防 OLED 残影 */
        const val BADGE_SHIFT_MS = 20_000L
    }
}
