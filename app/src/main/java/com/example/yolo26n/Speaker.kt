package com.example.yolo26n

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibrationAttributes
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.yolo26n.space.Announcement
import com.example.yolo26n.space.Severity
import java.util.Locale

/**
 * 把判决结果真正"说出去"：TTS + 震动。
 *
 * 这一层之前的产品价值是 0——框画在一块视障用户看不见的屏上。
 * 所以这里的设计目标不是"能发声"，而是**在真实步行环境里能被听见、不被忽略、不烦人**。
 *
 * 四个关键决定：
 *
 * 1. **震动与语音并行，不是二选一。** 耳机没戴、风噪、TTS 引擎还没初始化好时，
 *    震动是唯一一定生效的通道。STOP 用长震（500 ms），CAUTION 用双短震，
 *    INFO 不震——不震才是"这条可以忽略"的信号。
 *
 * 2. **STOP 用 QUEUE_FLUSH，其余用 QUEUE_ADD。** 「停」必须打断正在说的话；
 *    而「左侧有障碍物」排在后面说就行。搞反了会导致前方有危险时 TTS 还在念上一条。
 *
 * 3. **音频属性用 USAGE_ASSISTANCE_ACCESSIBILITY。** 这样它走无障碍音量通道，
 *    而不是媒体音量（用户可能在听音乐，媒体音量被调低过），也不受静音模式里
 *    媒体流被静音的影响。
 *
 * 4. **初始化期间只留最新一条。** TTS 引擎首次初始化要 200–800 ms，
 *    这期间排队等播的报告等能播时早就过期了——排一堆只会变成噪音。
 */
class Speaker(private val context: Context, private val silent: Boolean = false) {

    private var tts: TextToSpeech? = null
    private var ready = false

    /** 初始化期间暂存的最新一条（后来的覆盖前面的） */
    private var pending: Announcement? = null

    private val vibrator: Vibrator? = run {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    /** 每次播报的回调，给日志/UI 用。参数是实际说出的句子 */
    var onSpoken: ((String) -> Unit)? = null

    /**
     * 航向引导的报警震动。
     *
     * 直接复用 STOP 的 500 ms 长震：那条路径已经真机验证过必须带
     * `USAGE_ACCESSIBILITY`（否则被"触感强度=OFF"吃掉且不报错），不再另写一份。
     */
    fun guideAlarmPulse() {
        if (silent) return
        buzz(VibrationEffect.createOneShot(500L, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /**
     * TTS 是否正在说话。给空间音频做 −6 dB ducking 用：
     * 语音期间方向信息恰恰最重要，所以**不静音** tick，只压一点。
     */
    @Volatile
    var speaking: Boolean = false
        private set

    /** 是否已经试过"指定引擎"这条回退路径，避免无限重试 */
    private var triedFallback = false

    fun start() {
        if (silent) {
            Log.i(TAG, "语音与震动已禁用（--ez silent true）")
            return
        }
        if (vibrator?.hasVibrator() != true) {
            Log.w(TAG, "本机无震动马达：只剩语音通道")
        }
        checkAccessibilityVolume()
        tts = TextToSpeech(context, ::onInit)
    }

    /** 无障碍音量是否被调到几乎听不见——真机实测这台机器是本流 1/15、媒体流 0/150 */
    var volumeTooLow = false
        private set

    /**
     * 进程内提示音。
     *
     * 为什么在 TTS 之外还要有它：真机实测发现两条独立的失效路径——
     * 1. 这台 HyperOS 没把任何 TTS 引擎设为默认（初始化直接 -1）；
     * 2. 就算指定引擎成功，日志里每 8 s 一条
     *    `AudioHardening background playback would be muted for com.xiaomi.mibrain.speech`
     *    ——系统把第三方 TTS 引擎的播放当成后台播放静音了。
     *
     * ToneGenerator 走的是**本进程**的音频，因此既不受"引擎是否装/是否被选为默认"影响，
     * 也不受"第三方后台播放被静音"影响。延迟还低（<20 ms，而 TTS 光起播就要几百毫秒）。
     * 对一个"漏报=事故"的设备，这条冗余通道是必要的，不是锦上添花。
     */
    private val toneGen: ToneGenerator? = runCatching {
        ToneGenerator(AudioManager.STREAM_MUSIC, 85)
    }.getOrNull()

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 音频焦点：像导航 App 那样申请，让系统知道"这条声音必须出去" */
    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val focusRequest: AudioFocusRequest? = if (Build.VERSION.SDK_INT >= 26) {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { }
            .build()
    } else null

    /**
     * 开机自检音量。真机实测这台机器媒体音量是 0/150——代码全对、就是听不见，
     * 而日志里一片正常。对一个"漏报=事故"的设备，这种情况必须留下可见痕迹，
     * 否则"设备坏了"和"音量没开"在用户看来完全一样。
     *
     * 只报警不代改：改用户音量是侵入行为，而且用户可能是有意为之（例如开会）。
     * 但**必须留下可见痕迹**，否则"设备坏了"和"音量没开"看起来一模一样。
     */
    private fun checkAccessibilityVolume() {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            volumeTooLow = vol <= 1
            if (volumeTooLow) {
                Log.w(TAG, "媒体音量只有 $vol/$max：语音与提示音都听不见，请按音量键调高")
            } else {
                Log.i(TAG, "媒体音量 $vol/$max")
            }
        }
    }

    /**
     * TTS 初始化回调。
     *
     * 这里有一次真实的坑：小米 13（HyperOS）**装了** TTS 引擎（`com.xiaomi.mibrain.speech`），
     * 但 `settings get secure tts_default_synth` 是 `null`，于是用默认构造器初始化直接返回 -1。
     * 这不是"没有引擎"，而是"没选引擎"，所以必须回退到显式枚举引擎重试——
     * 否则在这种机器上语音通道会永久失效，而日志里只留一句"初始化失败"，极难归因。
     */
    private fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS && configure(tts)) {
            ready = true
            Log.i(TAG, "TTS 就绪：中文可用，rate=$TTS_RATE")
            pending?.let {
                pending = null
                announce(it)
            }
            return
        }
        if (!triedFallback) {
            triedFallback = true
            val engine = firstTtsEngine()
            Log.w(TAG, "默认 TTS 引擎不可用（status=$status），改用 $engine 重试")
            tts?.shutdown()
            tts = if (engine != null) TextToSpeech(context, ::onInit, engine)
            else TextToSpeech(context, ::onInit)
            return
        }
        // 没有引擎时不能静默失败——用户只会觉得"设备坏了"
        Log.e(TAG, "TTS 不可用（status=$status），退化为只震动")
        ready = false
    }

    /** 配置语言/音量通道/语速；返回 false 表示中文不可用 */
    private fun configure(t: TextToSpeech?): Boolean {
        if (t == null) return false
        val lang = t.setLanguage(Locale.SIMPLIFIED_CHINESE)
        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.e(TAG, "TTS 缺少中文语音包（$lang）")
            return false
        }
        t.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        // 稍微压一点语速：紧急短句用正常语速常常被听错，宁可慢一点点
        t.setSpeechRate(TTS_RATE)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                speaking = true
            }

            override fun onDone(utteranceId: String?) {
                speaking = false
            }
            @Deprecated("基类要求实现")
            override fun onError(utteranceId: String?) {
                speaking = false
                Log.w(TAG, "TTS 播报失败 id=$utteranceId")
            }
        })
        return true
    }

    /** 系统里第一个声明了 TTS_SERVICE 的引擎；没有就返回 null */
    private fun firstTtsEngine(): String? = runCatching {
        context.packageManager
            .queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
            .firstNotNullOfOrNull { it.serviceInfo?.packageName }
    }.getOrNull()

    fun stop() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
        pending = null
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { toneGen?.release() }
        if (Build.VERSION.SDK_INT >= 26) focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
    }

    /**
     * 播一条判决。可以在分析线程调用（TTS / Vibrator 都是线程安全的）。
     */
    fun announce(a: Announcement) {
        if (silent) return

        // 震动先发：它不依赖任何异步初始化，延迟最低
        vibrate(a.severity)
        // 提示音紧随其后：进程内音频，TTS 被静音时它是唯一还可能响的东西
        earcon(a.severity)

        if (!ready) {
            pending = a
            Log.i(TAG, "TTS 未就绪，暂存一条（震动与提示音已发出）：${a.text}")
            return
        }
        // 先要焦点再说话：HyperOS 会把"没有焦点的播放"当成后台播放静音
        audioManager?.let { am ->
            if (Build.VERSION.SDK_INT >= 26) focusRequest?.let { am.requestAudioFocus(it) }
        }
        val mode = if (a.severity == Severity.STOP) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val r = tts?.speak(a.text, mode, null, "yolo26-${a.atMs}")
        if (r == TextToSpeech.ERROR) {
            Log.w(TAG, "speak 返回 ERROR：${a.text}")
        } else {
            onSpoken?.invoke(a.text)
        }
    }

    /**
     * 三档提示音。用**节奏**区分而不是音高：骨传导和口袋里的手机对音高不敏感，
     * 但对"几声、多快"极其敏感——三声急促 = 停，两声 = 注意，没有 = 可忽略。
     * 这与震动模式一一对应，两个通道说同一件事，用户学一次就会。
     */
    private fun earcon(severity: Severity) {
        val tg = toneGen ?: return
        val count: Int
        val tone: Int
        when (severity) {
            Severity.STOP -> { count = 3; tone = ToneGenerator.TONE_PROP_BEEP2 }
            Severity.CAUTION -> { count = 2; tone = ToneGenerator.TONE_PROP_BEEP }
            Severity.INFO -> return
        }
        repeat(count) { i ->
            mainHandler.postDelayed({
                runCatching { tg.startTone(tone, 70) }
            }, i * 150L)
        }
    }

    /**
     * 三档震动模式。用**节奏**区分而不是强度：骨传导/口袋里的手机对强度差异不敏感，
     * 但对"长短节奏"很敏感——这跟盲人用手杖敲击辨距离是同一个道理。
     *
     * **必须显式指定 USAGE_ACCESSIBILITY**：真机实测这台机器的振动强度设置是
     * `TOUCH = OFF`、`IME = OFF`，不带 usage 的 `vibrate(effect)` 走默认分类，
     * 会被这些设置直接吃掉——表现为"代码执行成功、马达没动"，而且不报任何错。
     * 无障碍通道（TalkBack 用的那个）强度是 MEDIUM，不会被用户的触感设置关掉。
     */
    private fun vibrate(severity: Severity) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        val effect = when (severity) {
            // 长震 500 ms：必须让人立刻停步
            Severity.STOP -> VibrationEffect.createOneShot(500L, VibrationEffect.DEFAULT_AMPLITUDE)
            // 双短震：注意，但不用停
            Severity.CAUTION -> VibrationEffect.createWaveform(
                longArrayOf(0, 120, 120, 120),
                intArrayOf(0, 180, 0, 180),
                -1
            )
            // 不震：这是"可以忽略"的信号，震了就变成噪音
            Severity.INFO -> return
        }
        buzz(effect)
    }

    /**
     * 三短震：引导锁定失败（正在转弯 / 姿态不可信）。
     *
     * 为什么必须给反馈：锁不上时如果静默，用户会以为"已经在引导了"——
     * 这是本项目一贯反对的静默失败（见 TTS 那轮的教训）。
     */
    fun guideLockFailed() {
        if (silent) return
        buzz(
            VibrationEffect.createWaveform(
                longArrayOf(0, 80, 80, 80, 80, 80),
                intArrayOf(0, 160, 0, 160, 0, 160),
                -1
            )
        )
    }

    private fun buzz(effect: VibrationEffect) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ACCESSIBILITY)
                    .build()
                v.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(effect, AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .build())
            }
        }.onFailure { Log.w(TAG, "震动失败：${it.javaClass.simpleName}") }
    }

    private companion object {
        const val TAG = "Yolo26"

        /** 正常语速在紧急短句上容易听错；0.9 倍更清楚，代价几乎可以忽略 */
        const val TTS_RATE = 0.9f
    }
}
