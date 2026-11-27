package com.example.yolo26n.audio

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.File
import java.util.Locale

/**
 * 空间音频的唯一公开入口。
 *
 * 所有失败都不抛异常，只返回 null / 置 `available=false`：
 * 空间音频不可用时，语音、震动、叠加层必须一切照旧。这是硬要求——
 * 一个辅助设备因为"音频增强没起来"而崩掉，比没有音频增强糟糕一万倍。
 */
class SpatialAudio private constructor(
    private val handle: Long,
    private val policy: CuePolicy
) : CueSink, GuideSink, Closeable {

    data class Config(
        val tickGain: Float = 0.30f,
        /** INFO 档是否也 tick（默认关） */
        val tickInfo: Boolean = false
    )

    data class Status(
        val backendId: Int,
        val framesPerCallback: Int,
        val ticks: Int,
        val xruns: Int,
        val lastError: Int,
        /** 左声道能量（定点 ×1e9），用于算 ILD */
        val energyL: Int = 0,
        /** 右声道能量（定点 ×1e9） */
        val energyR: Int = 0
    ) {
        /** 只有 kSofaDirect（原始 HRIR 卷积）且无错误才算健康 */
        val healthy: Boolean get() = backendId == BACKEND_SOFA_DIRECT && lastError == 0

        /**
         * 双耳声级差（dB，右减左）。
         *
         * 这是层 A 的客观判据：正数 = 右耳更响 = 声源在**右**，负数 = 在左。
         * 用能量比而不是相信"我听起来像左边"——单声道外放、耳机戴反都会骗过耳朵。
         * 数字与 HRTF 表自洽：az=±90° 时约 ±11.8 dB（见 export_hrtf_table 的 ILD 打印）。
         */
        val ildDb: Float
            get() {
                if (energyL <= 0 || energyR <= 0) return 0f
                return 10f * kotlin.math.log10(energyR.toFloat() / energyL.toFloat())
            }
    }

    @Volatile
    var available: Boolean = true
        private set

    /** 供上层在语音播放期间做 −6 dB ducking；不要用来静音 tick */
    @Volatile
    var duck: Boolean = false

    private var muted = false

    /** 障碍 / 引导的单一裁决点。两个线程都会调 push()，那是对 native 的单写者假设负责 */
    private val arbiter = CueArbiter()

    /** 最近一条 cue 归属，给日志与 CSV 用 */
    @Volatile
    var lastOwner: String = "none"
        private set

    @Volatile
    var lastGuideState: GuideState = GuideState.DISARMED
        private set
    private var closed = false

    fun start(): Boolean {
        if (closed || !available) return false
        val rc = SpatialAudioNative.nativeStart(handle)
        if (rc != 0) {
            available = false
            Log.w(TAG, "start failed rc=$rc，空间音频停用（语音/震动不受影响）")
            return false
        }
        Log.i(TAG, "started")
        return true
    }

    fun setMuted(m: Boolean) {
        muted = m
        if (m && !closed) {
            // 立刻熄火，不等下一帧
            policy.update(null, SystemClock.elapsedRealtime())
            push(CuePolicy.OFF)
        }
    }

    /** 1 Hz 调用：返回状态，并顺便把 tick 记录环排空打日志（唯一的客观验证通路） */
    fun pollStatus(): Status {
        if (closed || handle == 0L) return Status(-1, 0, 0, 0, -1)
        val arr = SpatialAudioNative.nativeStatus(handle)
        val st = Status(
            backendId = arr.getOrElse(2) { -1 },
            framesPerCallback = arr.getOrElse(1) { 0 },
            ticks = arr.getOrElse(4) { 0 },
            xruns = arr.getOrElse(5) { 0 },
            lastError = arr.getOrElse(3) { 0 },
            energyL = arr.getOrElse(6) { 0 },
            energyR = arr.getOrElse(7) { 0 }
        )
        drainTicks()
        return st
    }

    private fun drainTicks() {
        val raw = SpatialAudioNative.nativeDrainTicks(handle)
        if (raw.isEmpty()) return
        val n = raw.size / 4
        val sb = StringBuilder()
        for (i in 0 until n) {
            val dt = raw[i * 4 + 1]
            val az = raw[i * 4 + 2]
            val el = raw[i * 4 + 3]
            if (i > 0) sb.append(" | ")
            sb.append(String.format(Locale.US, "dt=%.1f az=%.1f el=%.1f", dt, az, el))
        }
        Log.i(TAG, "cue n=$n $sb")
    }

    /**
     * 只给仪表用：绕开 CuePolicy，直接把方位/频率灌给引擎。
     *
     * 目的不是产品功能，而是把"引擎 + tick + Oboe"这条链与"判决 → 换算"这条链**分开**验证。
     * 层 A 自检若失败，问题一定在音频链而不是几何换算。
     */
    fun debugSetRawCue(
        azimuthDeg: Float,
        elevationDeg: Float,
        distanceM: Float,
        rateHz: Float
    ) {
        if (closed || !available) return
        SpatialAudioNative.nativeUpdate(
            handle, true, azimuthDeg, elevationDeg, distanceM, rateHz, 0.35f
        )
    }

    /** 仪表用：立刻熄火 */
    fun debugSilence() {
        if (closed) return
        policy.update(null, SystemClock.elapsedRealtime())
        push(CuePolicy.OFF)
    }

    override fun onFocus(focus: SpatialFocus?) {
        if (closed || !available) return
        val now = focus?.atMs ?: SystemClock.elapsedRealtime()
        val cue = policy.update(focus, now)
        val gain = if (muted) 0f else if (duck) cue.gain * 0.5f else cue.gain
        arbiter.onObstacle(cue.active, now)
        if (cue.active) lastOwner = "obstacle"
        push(cue, gain)

        // 引导看门狗：引导线程若被 GC 卡住或被杀，它最后下发的那条 active 参数
        // 会一直留在 native 槽里继续响。过期的方向比没有方向危险得多（"设备在乱指"）。
        if (!cue.active && arbiter.guideStale(now)) {
            arbiter.releaseGuide()
            Log.w(TAG, "guide 过期（>250ms 无新 cue），已释放通道")
        }
    }

    override fun onGuide(cue: GuideCue?) {
        if (closed || !available) return
        if (cue == null) {
            // 解除武装 / 关闭：只在通道归自己时才熄火，别把障碍的 cue 打断
            if (arbiter.owner == CueArbiter.Owner.GUIDE) {
                arbiter.releaseGuide()
                push(CuePolicy.OFF)
                lastOwner = "none"
            }
            lastGuideState = GuideState.DISARMED
            return
        }
        lastGuideState = cue.state
        if (!arbiter.allowGuide(cue, cue.atMs)) {
            lastOwner = "obstacle"
            return
        }
        lastOwner = "guide"
        pushGuide(cue)
    }

    /**
     * 唯一的 native 下发口。加锁是因为障碍（分析线程）与引导（引导线程）都会调它，
     * 而 native 的 `CueParams` 槽是 seqlock 单写者假设（见 tick_source.h）。
     */
    @Synchronized
    private fun push(cue: CuePolicy.Cue, gain: Float = cue.gain) {
        SpatialAudioNative.nativeUpdate(
            handle, cue.active, cue.azimuthDeg, cue.elevationDeg,
            cue.distanceM, cue.rateHz, gain
        )
    }

    @Synchronized
    private fun pushGuide(cue: GuideCue) {
        SpatialAudioNative.nativeUpdate(
            handle,
            cue.active,
            cue.azimuthDeg,
            // 航向提示没有"高度"概念；el=0 让声像停在水平面，正是"往左/往右"的语义
            0f,
            1f,
            cue.rateHz,
            if (muted) 0f else cue.gain
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        policy.reset()
        arbiter.reset()
        runCatching { SpatialAudioNative.nativeStop(handle) }
        runCatching { SpatialAudioNative.nativeDestroy(handle) }
        available = false
        Log.i(TAG, "closed")
    }

    companion object {
        /**
         * 最近创建的实例。**只给调试轮询用**：层 B 要读的是主链路那个引擎的状态，
         * 而不是调试接收器自己另建一个（另建会变成两条 Oboe 流，日志互相污染——
         * 这个坑已经踩过一次：vol 广播顺手推了默认 cue，看起来像"判决在响"）。
         */
        @Volatile
        var activeInstance: SpatialAudio? = null
            private set

        private const val TAG = "SpatialAudio"
        const val SAMPLE_RATE = 48_000
        const val FRAME_SIZE = 512

        /** 引擎 backendId：3 = 原始 HRIR 卷积（kSofaDirect）。0=Null，1/2=Steam Audio */
        const val BACKEND_SOFA_DIRECT = 3

        const val TABLE_NAME = "hrtf_table.bin"

        /**
         * 创建。表从 **App 私有外部目录**读取，不打包进 APK：
         * MIT KEMAR 导出的 .bin 许可冲突（见 hrtf-engine/SELECTION.md），
         * 不得随包分发。用 `adb push` 灌到
         * `/sdcard/Android/data/<pkg>/files/hrtf_table.bin` 即可，无需任何权限。
         */
        fun create(
            context: Context,
            cfg: Config = Config(),
            /**
             * 是否登记为「主链路实例」。调试接收器自建的实例必须传 false：
             * 否则它会把主 App 的引擎从 activeInstance 上挤掉，导致轮询读到一个
             * 永远收不到 cue 的空引擎 —— 表现是 ticks 恒为 0，看起来像"判决没驱动音频"。
             */
            registerAsActive: Boolean = true
        ): SpatialAudio? {
            val t0 = SystemClock.elapsedRealtime()
            if (Build.SUPPORTED_64_BIT_ABIS.none { it == "arm64-v8a" }) {
                Log.w(TAG, "设备无 arm64-v8a，空间音频停用（native 只有这一个 ABI）")
                return null
            }
            if (!SpatialAudioNative.load()) {
                Log.w(TAG, "native 加载失败：${SpatialAudioNative.loadError()}")
                return null
            }
            val file = File(context.getExternalFilesDir(null), TABLE_NAME)
            if (!file.isFile) {
                Log.w(TAG, "缺少 HRTF 表：${file.absolutePath}（adb push 一份，见 README）")
                return null
            }
            val bytes = try {
                file.readBytes()
            } catch (t: Throwable) {
                Log.w(TAG, "读表失败：${t.javaClass.simpleName}")
                return null
            }
            HrtfTable.validate(bytes)?.let {
                Log.w(TAG, "表校验失败：$it")
                return null
            }
            val handle = try {
                SpatialAudioNative.nativeCreate(SAMPLE_RATE, FRAME_SIZE, bytes)
            } catch (t: Throwable) {
                Log.w(TAG, "nativeCreate 抛异常：${t.javaClass.simpleName}")
                return null
            }
            if (handle == 0L) {
                Log.w(TAG, "nativeCreate 返回 0（引擎创建失败）")
                return null
            }
            val policy = CuePolicy(CuePolicy.Config(tickGain = cfg.tickGain, tickInfo = cfg.tickInfo))
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "created in %d ms：%s backendEnum=%d",
                    SystemClock.elapsedRealtime() - t0,
                    HrtfTable.describe(bytes),
                    SpatialAudioNative.nativeBackendEnum()
                )
            )
            return SpatialAudio(handle, policy).also {
                if (registerAsActive) {
                    activeInstance = it
                    Log.i(TAG, "activeInstance 已登记（调试轮询读这一个，不另建引擎）")
                }
            }
        }
    }
}
