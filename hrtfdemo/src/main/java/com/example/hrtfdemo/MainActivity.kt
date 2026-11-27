package com.example.hrtfdemo

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.io.IOException

/**
 * 第一阶段实验台 UI。
 *
 * 这不是产品，也不含业务逻辑：只把「极坐标 + SOFA + 音源类型」灌给 hrtf-engine SDK，
 * 用 Oboe 在真机上做人工听音验证。详见 hrtfdemo/README.md。
 */
class MainActivity : Activity() {

    companion object {
        private const val SAMPLE_RATE = 48000
        private const val FRAME_SIZE = 512
        private const val SOFA_ASSET = "MIT_KEMAR_normal_pinna.sofa"
        private const val TABLE_ASSET = "hrtf_table.bin"
        private const val CAL_PREFS = "hrtf_cal"
        private const val KEY_BIAS = "biasDeg"
        private const val KEY_LOCK = "lockToEarPlane"
    }

    private var handle: Long = 0L
    private var playing = false
    private var uiReady = false
    private var lastHrtfPos = 0
    private var sofaBytes: ByteArray? = null
    private var tableBytes: ByteArray? = null

    private lateinit var seekAz: SeekBar
    private lateinit var seekEl: SeekBar
    private lateinit var seekDist: SeekBar
    private lateinit var seekBias: SeekBar
    private lateinit var tvAz: TextView
    private lateinit var tvEl: TextView
    private lateinit var tvDist: TextView
    private lateinit var tvBias: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvVolumeWarn: TextView
    private lateinit var spSource: Spinner
    private lateinit var spHrtf: Spinner
    private lateinit var swBypass: Switch
    private lateinit var swLock: Switch

    private val handler = Handler(Looper.getMainLooper())
    private val statusTask = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 500L)
        }
    }

    private fun azimuthDeg() = (seekAz.progress - 180).toFloat()
    private fun elevationDeg() = (seekEl.progress - 90).toFloat()
    private fun distanceM() = (seekDist.progress + 1) / 10.0f

    /** 仰角偏置：滑块 0..40 映射到 −20..+20 度。 */
    private fun biasDeg() = (seekBias.progress - 20).toFloat()

    /** 实际会被渲染的仰角 —— 锁定后与仰角输入无关，必须显示出来。 */
    private fun effectiveElevationDeg(): Float =
        if (swLock.isChecked) biasDeg()
        else (elevationDeg() + biasDeg()).coerceIn(-90f, 90f)

    private fun loadCalibration() {
        val sp = getSharedPreferences(CAL_PREFS, MODE_PRIVATE)
        seekBias.progress = sp.getInt(KEY_BIAS, 20)
        swLock.isChecked = sp.getBoolean(KEY_LOCK, true)
        tvBias.text = "%+.0f°".format(biasDeg())
    }

    private fun saveCalibration() {
        getSharedPreferences(CAL_PREFS, MODE_PRIVATE).edit()
            .putInt(KEY_BIAS, seekBias.progress)
            .putBoolean(KEY_LOCK, swLock.isChecked)
            .apply()
    }

    private fun pushCalibration() {
        if (handle == 0L) return
        HrtfNative.nativeSetCalibration(handle, biasDeg(), !swLock.isChecked, 0.0f)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 保持前台：部分 ROM（尤其 HyperOS / MIUI）会静音后台播放
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        seekAz = findViewById(R.id.seekAz)
        seekEl = findViewById(R.id.seekEl)
        seekDist = findViewById(R.id.seekDist)
        seekBias = findViewById(R.id.seekBias)
        tvAz = findViewById(R.id.tvAz)
        tvEl = findViewById(R.id.tvEl)
        tvDist = findViewById(R.id.tvDist)
        tvBias = findViewById(R.id.tvBias)
        tvStatus = findViewById(R.id.tvStatus)
        tvVolumeWarn = findViewById(R.id.tvVolumeWarn)
        spSource = findViewById(R.id.spSource)
        spHrtf = findViewById(R.id.spHrtf)
        swBypass = findViewById(R.id.swBypass)
        swLock = findViewById(R.id.swLock)

        sofaBytes = try {
            assets.open(SOFA_ASSET).use { it.readBytes() }
        } catch (e: IOException) {
            null
        }
        tableBytes = try {
            assets.open(TABLE_ASSET).use { it.readBytes() }
        } catch (e: IOException) {
            null
        }

        // 先恢复上次的校准值，再挂监听 —— 否则恢复过程会触发一堆无意义的下发。
        loadCalibration()
        setupSeekBars()
        setupSpinners()
        setupButtons()

        createEngine(backend = 0)
        uiReady = true
        handler.post(statusTask)
    }

    private fun setupSeekBars() {
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvAz.text = "%.0f°".format(azimuthDeg())
                tvEl.text = "%.0f°".format(elevationDeg())
                tvDist.text = "%.1f m".format(distanceM())
                tvBias.text = "%+.0f°".format(biasDeg())
                // 锁定时仰角输入不参与渲染，灰掉避免「拖了没反应被当成 bug」
                seekEl.isEnabled = !swLock.isChecked
                tvEl.alpha = if (swLock.isChecked) 0.35f else 1.0f

                if (handle != 0L) {
                    HrtfNative.nativeSetSource(handle, azimuthDeg(), elevationDeg(), distanceM())
                    pushCalibration()
                    saveCalibration()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        seekAz.setOnSeekBarChangeListener(listener)
        seekEl.setOnSeekBarChangeListener(listener)
        seekDist.setOnSeekBarChangeListener(listener)
        seekBias.setOnSeekBarChangeListener(listener)
        listener.onProgressChanged(null, 0, false)
    }

    private fun setupSpinners() {
        spSource.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, pos: Int, id: Long) {
                if (handle != 0L) HrtfNative.nativeSetSourceType(handle, pos)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        spHrtf.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, pos: Int, id: Long) {
                if (!uiReady || pos == lastHrtfPos) return
                lastHrtfPos = pos
                recreateEngine(backend = pos)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupButtons() {
        findViewById<Button>(R.id.btnStart).setOnClickListener { startPlayback() }
        findViewById<Button>(R.id.btnStop).setOnClickListener { stopPlayback() }
        swBypass.setOnCheckedChangeListener { _, checked ->
            if (handle != 0L) {
                HrtfNative.nativeSetBlend(handle, if (checked) 0.0f else 1.0f)
            }
        }
        swLock.setOnCheckedChangeListener { _, _ ->
            seekEl.isEnabled = !swLock.isChecked
            tvEl.alpha = if (swLock.isChecked) 0.35f else 1.0f
            if (handle != 0L) {
                pushCalibration()
                saveCalibration()
            }
        }
    }

    /** backend: 0=原始HRIR卷积(默认) 1=Steam Audio SOFA 2=Steam Audio 内置 HRTF */
    private fun createEngine(backend: Int) {
        val sofa = if (backend == 1) sofaBytes else null
        val table = if (backend == 0) tableBytes else null
        if (backend == 0 && table == null) {
            tvStatus.text = "错误：assets 中找不到 $TABLE_ASSET，请切换到其他内核。"
            return
        }
        if (backend == 1 && sofa == null) {
            tvStatus.text = "错误：assets 中找不到 $SOFA_ASSET，请切换到其他内核。"
            return
        }
        handle = HrtfNative.nativeCreate(SAMPLE_RATE, FRAME_SIZE, sofa, table, backend)
        if (handle == 0L) {
            tvStatus.text = "错误：引擎创建失败（详见 logcat HrtfJni）。"
            return
        }
        applyAllParams()
    }

    private fun recreateEngine(backend: Int) {
        val wasPlaying = playing
        stopPlayback()
        if (handle != 0L) {
            HrtfNative.nativeDestroy(handle)
            handle = 0L
        }
        createEngine(backend)
        if (wasPlaying && handle != 0L) startPlayback()
    }

    private fun applyAllParams() {
        if (handle == 0L) return
        HrtfNative.nativeSetSource(handle, azimuthDeg(), elevationDeg(), distanceM())
        HrtfNative.nativeSetOrientation(handle, 0.0f, 0.0f, 0.0f) // 第一阶段恒等朝向
        HrtfNative.nativeSetBlend(handle, if (swBypass.isChecked) 0.0f else 1.0f)
        HrtfNative.nativeSetSourceType(handle, spSource.selectedItemPosition)
        // 重建引擎后必须补发校准值，否则新引擎回到 bias=0 且不再跟随源仰角
        pushCalibration()
    }

    private fun startPlayback() {
        if (handle == 0L || playing) return
        val rc = HrtfNative.nativeStart(handle)
        playing = (rc == 0)
        if (!playing) tvStatus.text = "打开音频流失败，rc=$rc（详见 logcat HrtfJni）"
    }

    private fun stopPlayback() {
        if (handle == 0L) return
        HrtfNative.nativeStop(handle)
        playing = false
    }

    /** 仿照旧项目 Speaker.kt 的开机音量自检：只报警，不改音量。 */
    private fun refreshStatus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val cur = try { am.getStreamVolume(AudioManager.STREAM_MUSIC) } catch (e: Exception) { -1 }
        val max = try { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } catch (e: Exception) { -1 }
        tvVolumeWarn.visibility = if (cur <= 1) android.view.View.VISIBLE else android.view.View.GONE

        val s = if (handle != 0L) HrtfNative.nativeGetStatus(handle) else intArrayOf(0, 0, -1, -1)
        val cal = if (handle != 0L) HrtfNative.nativeGetCalibration(handle) else floatArrayOf(0f, 1f, 0f, -90f, 90f)
        val elEff = effectiveElevationDeg()
        val outOfRange = elEff < cal[3] - 0.5f || elEff > cal[4] + 0.5f
        val backend = when (s[2]) {
            0 -> "NullRenderer(host)"
            1 -> "Steam Audio · SOFA（ITD 被剥离）⚠️"
            2 -> "Steam Audio · 内置 HRTF ⚠️"
            3 -> "原始 HRIR 卷积（ITD 保留）✅"
            else -> "未初始化"
        }
        tvStatus.text = buildString {
            append("采样率: ").append(s[0]).append(" Hz\n")
            append("回调帧数: ").append(s[1]).append("\n")
            append("渲染后端: ").append(backend).append("\n")
            append("引擎错误码: ").append(s[3]).append("\n")
            append("媒体音量: ").append(cur).append("/").append(max).append("\n")
            append("播放状态: ").append(if (playing) "播放中" else "已停止").append("\n")
            append("位置: az=").append("%.0f°".format(azimuthDeg()))
            append(" el输入=").append("%.0f°".format(elevationDeg()))
            append(" el渲染=").append("%.0f°".format(elEff))
            append(" r=").append("%.1fm".format(distanceM())).append("\n")
            append("校准: bias=").append("%+.0f°".format(biasDeg()))
            append(" lock=").append(if (swLock.isChecked) "ON" else "off")
            append(" 覆盖=").append("%.0f..%.0f°".format(cal[3], cal[4]))
            if (outOfRange) append("\n⚠️ 渲染仰角超出表覆盖范围，已静默钳位，此偏置未按预期生效")
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(statusTask)
        stopPlayback()
        if (handle != 0L) {
            HrtfNative.nativeDestroy(handle)
            handle = 0L
        }
        super.onDestroy()
    }
}
