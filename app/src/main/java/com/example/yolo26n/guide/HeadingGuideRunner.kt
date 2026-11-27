package com.example.yolo26n.guide

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.example.yolo26n.ImuPitch
import com.example.yolo26n.Speaker
import com.example.yolo26n.audio.GuideCue
import com.example.yolo26n.audio.GuidePolicy
import com.example.yolo26n.audio.GuideSink
import com.example.yolo26n.audio.GuideState
import java.util.Locale
import kotlin.math.abs

/**
 * 航向引导的调度器。**独立线程、独立于相机帧率**——相机停了、黑屏了、进入后台，
 * 引导照常工作。这是它能被单独验证、也能在演示之外独立存在的原因。
 *
 * ## 什么时候出声
 *
 * 只在**正在走**的时候。站着不动时把偏差当作 0 处理：此时的重力方向抖动、
 * 转身查看、掏手机都会造成大偏差，报出来只会变成"设备在乱叫"。
 *
 * ## 与障碍通道的关系
 *
 * 本类不做仲裁，只把 cue 交给 [GuideSink]（`SpatialAudio`），由 `CueArbiter` 决定让路。
 * 障碍永远优先，这条不在这里讨论。
 */
class HeadingGuideRunner(
    private val imu: ImuPitch,
    private val sink: GuideSink,
    private val speaker: Speaker? = null,
    private val csv: GuideCsvLogger? = null,
    private val periodMs: Long = 100L,
    private val policy: GuidePolicy = GuidePolicy()
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    var armed: Boolean = false
        private set

    /** 给状态面板用的一行摘要 */
    @Volatile
    var statusLine: String = "guide: 关"
        private set

    private var lastAlarmState = false

    fun start() {
        if (thread != null) return
        val t = HandlerThread("guide").apply { start() }
        thread = t
        handler = Handler(t.looper)
        handler?.postDelayed(tick, periodMs)
        Log.i(TAG, "guide 线程已启动，周期 ${periodMs}ms")
    }

    fun stop() {
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        handler = null
        armed = false
        policy.reset()
        sink.onGuide(null)
        statusLine = "guide: 关"
    }

    fun arm(on: Boolean) {
        if (on == armed) return
        armed = on
        if (on) {
            statusLine = "guide: 待锁"
            csv?.log(row(0L, "arm", null, null))
            Log.i(TAG, "guide 已武装，等待锁定")
        } else {
            policy.reset()
            sink.onGuide(null)
            statusLine = "guide: 关"
            csv?.log(row(0L, "disarm", null, null))
            Log.i(TAG, "guide 已解除")
        }
    }

    /** @return false = 此刻不可锁（正在转弯 / 姿态不可信 / 样本不足） */
    fun relock(): Boolean {
        val ok = imu.lockHeading()
        csv?.log(row(0L, if (ok) "lock" else "lock_reject", null, null))
        if (ok) {
            Log.i(
                TAG,
                String.format(Locale.US, "guide 锁定 hdg=%.1f（err 归零）", imu.yawDeg)
            )
        } else {
            Log.w(TAG, "guide 锁定被拒：yawValid=${imu.yawValid} rate=${imu.yawRateDegPerSec}")
        }
        return ok
    }

    fun unlock() {
        imu.clearHeadingLock()
        csv?.log(row(0L, "unlock", null, null))
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (armed) step(now)
            handler?.postDelayed(this, periodMs)
        }
    }

    private fun step(now: Long) {
        val errRaw = imu.headingErrDeg()
        val valid = imu.yawValid
        val walking = imu.walking

        // 站着不动 → 当作无偏差（静音），而不是当作"偏得很厉害"
        val errForPolicy: Float? = when {
            !valid || errRaw == null -> null
            !walking -> 0f
            else -> errRaw
        }

        val cue = policy.update(errForPolicy, now)
        sink.onGuide(cue)

        // 报警震动：只在"进入报警"这一刻给一次，不要每帧都震
        val alarmNow = cue.state == GuideState.ALARM
        if (alarmNow != lastAlarmState) {
            // 事件行与 tick 共用列结构，事后分析脚本按 ev 过滤即可
            csv?.log(row(now, if (alarmNow) "alarm_on" else "alarm_off", cue, errForPolicy))
            if (alarmNow) speaker?.guideAlarmPulse()
            lastAlarmState = alarmNow
        }

        statusLine = when {
            !armed -> "guide: 关"
            errForPolicy == null -> "guide: 待锁"
            cue.state == GuideState.ALARM -> String.format(
                Locale.US, "guide: 报警 %+.0f°", errForPolicy
            )
            cue.state == GuideState.VEER -> String.format(
                Locale.US, "guide: 偏 %+.0f°", errForPolicy
            )
            else -> "guide: 锁"
        }

        csv?.log(row(now, "tick", cue, errForPolicy))
    }

    private fun row(nowMs: Long, ev: String, cue: GuideCue?, err: Float?): String {
        val t = if (nowMs == 0L) SystemClock.elapsedRealtime() else nowMs
        val lock = imu.headingLockDeg
        val sb = StringBuilder(96)
        sb.append(t).append(',')
            .append(ev).append(',')
            .append(fmt(imu.rawYawDeg)).append(',')
            .append(fmt(imu.yawDeg)).append(',')
            .append(if (lock == null) "" else fmt(lock)).append(',')
            .append(if (err == null) "" else fmt(err)).append(',')
            .append(cue?.let { fmt(it.azimuthDeg) } ?: "").append(',')
            .append(cue?.let { fmt(it.rateHz) } ?: "").append(',')
            .append(cue?.let { fmt(it.gain) } ?: "").append(',')
            .append(cue?.state?.name ?: "-").append(',')
            .append(fmt(imu.yawRateDegPerSec)).append(',')
            .append(if (imu.yawValid) 1 else 0).append(',')
            .append(fmt(imu.pitchDeg)).append(',')
            .append(fmt(imu.jitterDeg)).append(',')
            .append(fmt(imu.gaitStd)).append(',')
            .append(if (imu.walking) 1 else 0)
        return sb.toString()
    }

    private fun fmt(v: Float): String =
        if (!v.isFinite()) "" else String.format(Locale.US, "%.1f", v)

    private companion object {
        const val TAG = "Yolo26"
    }
}
