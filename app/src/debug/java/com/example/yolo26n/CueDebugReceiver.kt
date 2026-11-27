package com.example.yolo26n

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.yolo26n.audio.SpatialAudio

/**
 * 仅 debug 变体存在的仪表入口：绕开判决层，直接给空间音频灌固定参数。
 *
 * 供层 A 自检用：
 * ```
 * adb shell am broadcast -n com.example.yolo26n/.CueDebugReceiver \
 *   --ef az -30 --ef el 0 --ef dist 2 --ef rate 4
 * adb shell am broadcast -n com.example.yolo26n/.CueDebugReceiver --ez off true
 * ```
 * 这一步先把"Oboe 能不能开、音量通道对不对、耳机左右有没有戴反"三件事厘清，
 * 之后层 B 的九格才有意义。
 */
class CueDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext

        // --ei vol N：调媒体音量。**必须放在创建引擎之前**。
        // 这台机上 `cmd media_session volume --set` 与 `input keyevent` 都被系统拒，
        // 应用内 setStreamVolume(STREAM_MUSIC) 是唯一通路。
        if (intent.hasExtra("vol")) {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val target = intent.getIntExtra("vol", 30)
                .coerceIn(0, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            Log.i(
                TAG,
                "媒体音量 ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}" +
                    "/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}（不创建引擎）"
            )
            return
        }

        // --ez poll true：只读主链路那个引擎的状态并打 tick 记录，不创建任何东西。
        // 层 B 的客观判据走这里。
        if (intent.getBooleanExtra("poll", false)) {
            val target = SpatialAudio.activeInstance
            if (target == null) {
                Log.w(TAG, "poll：主链路没有活跃实例（主 App 是否带 --ez spatial true 启动？）")
                return
            }
            var k = 0
            val tail = object : Runnable {
                override fun run() {
                    val st = target.pollStatus()
                    Log.i(
                        TAG,
                        "层B 轮询#$k ticks=${st.ticks} xruns=${st.xruns} backend=${st.backendId} " +
                            "ILD=${String.format(java.util.Locale.US, "%.1f", st.ildDb)}dB(" +
                            (if (st.ildDb > 0.5f) "右" else if (st.ildDb < -0.5f) "左" else "居中") + ")"
                    )
                    k++
                    if (k < 10) handler.postDelayed(this, 1000)
                }
            }
            handler.removeCallbacksAndMessages(null)
            handler.postDelayed(tail, 1000)
            return
        }

        // registerAsActive = false：调试自建的实例不能顶掉主链路的登记位
        val audio = instance ?: SpatialAudio.create(app, registerAsActive = false)?.also {
            instance = it
            if (!it.start()) {
                Log.w(TAG, "层A：开流失败")
                instance = null
                return
            }
            Log.i(TAG, "层A：空间音频已启动")
        }
        if (audio == null) {
            Log.w(TAG, "层A：空间音频不可用（缺表或 native 失败）")
            return
        }

        if (intent.getBooleanExtra("off", false)) {
            audio.debugSilence()
            Log.i(TAG, "层A：silence")
            return
        }

        val az = intent.getFloatExtra("az", 0f)
        val el = intent.getFloatExtra("el", 0f)
        val dist = intent.getFloatExtra("dist", 2f)
        val rate = intent.getFloatExtra("rate", 4f)
        audio.debugSetRawCue(az, el, dist, rate)
        Log.i(TAG, "层A：az=$az el=$el dist=$dist rate=$rate")

        // 1 Hz 轮询 12 s：pollStatus() 会把 tick 记录环排空并打 dt/az/el。
        // 这是层 A 唯一的客观证据 —— 媒体音量为 0 时照样能看到 tick 在发，
        // 所以「没声音」和「没 tick」是两件事，必须分开验。
        handler.removeCallbacksAndMessages(null)
        var polls = 0
        val poll = object : Runnable {
            override fun run() {
                val st = audio.pollStatus()
                Log.i(
                    TAG,
                    "层A 轮询#$polls ticks=${st.ticks} xruns=${st.xruns} " +
                        "backend=${st.backendId} framesPerCallback=${st.framesPerCallback} " +
                        "ILD=${String.format(java.util.Locale.US, "%.1f", st.ildDb)}dB(" +
                        (if (st.ildDb > 0.5f) "右" else if (st.ildDb < -0.5f) "左" else "居中") + ")"
                )
                polls++
                if (polls < 12) handler.postDelayed(this, 1000) else {
                    audio.debugSilence()
                    Log.i(TAG, "层A：12 s 到，熄火")
                }
            }
        }
        handler.postDelayed(poll, 1000)
    }

    private companion object {
        const val TAG = "SpatialJni"
        val handler = Handler(Looper.getMainLooper())

        @Volatile
        var instance: SpatialAudio? = null
    }
}
