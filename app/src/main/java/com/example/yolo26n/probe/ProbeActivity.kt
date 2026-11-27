package com.example.yolo26n.probe

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.ar.core.ArCoreApk
import java.io.File

/**
 * G0 冒烟用的最小宿主：只回答三个问题——能不能装/开、深度支不支持、走起来有没有数据。
 *
 * 屏幕上显示状态是刻意的：这台机器取 log 方便，但"当场能看见"能省掉一轮排查。
 */
class ProbeActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private lateinit var previewView: android.widget.ImageView
    private var glThread: ArCoreGlThread? = null
    private var recorder: ProbeRecorder? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startProbe()
            } else {
                setStatus("没有相机权限，无法继续")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()
        statusView = TextView(this).apply {
            textSize = 12f
            setPadding(pad, pad, pad, pad)
            setTextIsSelectable(true)
        }
        // 预览占屏面主体、状态字压在下方：探针不是产品，唯一目的是"让人能对准"
        previewView = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.START
                addView(
                    previewView,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.72f
                    )
                )
                addView(statusView, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.28f
                ))
            }
        )

        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) startProbe() else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun startProbe() {
        setStatus("检查 ARCore 可用性…")
        // checkAvailability 会绑定 GMS 服务，主线程调用可能 ANR —— 必须放后台线程
        Thread {
            val availability = awaitAvailability()
            Log.i(TAG, "availability=$availability")
            runOnUiThread { setStatus("availability=$availability") }

            if (availability != ArCoreApk.Availability.SUPPORTED_INSTALLED) {
                Log.e(TAG, "ARCore 不可用：$availability")
                runOnUiThread {
                    setStatus(
                        "ARCore 不可用：$availability\n" +
                            "SUPPORTED_NOT_INSTALLED=需要装 Google Play Services for AR\n" +
                            "UNSUPPORTED_DEVICE_NOT_CAPABLE=机型不在白名单"
                    )
                }
                return@Thread
            }

            val base = getExternalFilesDir(null) ?: filesDir
            val rec = ProbeRecorder(base)
            val dir = rec.open(scene = intent.getStringExtra("scene") ?: "smoke")
            recorder = rec
            runOnUiThread { setStatus("采集中 → ${dir.absolutePath}") }

            val t = ArCoreGlThread(
                appContext = applicationContext,
                displayRotation = { currentRotation() },
                displaySize = { currentDisplaySize() },
                recorder = rec,
                onStatus = { msg -> Log.i(TAG, msg); runOnUiThread { appendStatus(msg) } },
                onPreview = { bmp -> runOnUiThread { previewView.setImageBitmap(bmp) } }
            )
            glThread = t
            t.start()
        }.start()
    }

    /** checkAvailability 会先返回 UNKNOWN_CHECKING，需要轮询到稳定值 */
    private fun awaitAvailability(): ArCoreApk.Availability {
        val apk = ArCoreApk.getInstance()
        var last: ArCoreApk.Availability = ArCoreApk.Availability.UNKNOWN_CHECKING
        for (i in 0 until 25) {
            last = runCatching { apk.checkAvailability(this) }
                .getOrElse { ArCoreApk.Availability.UNKNOWN_ERROR }
            if (last != ArCoreApk.Availability.UNKNOWN_CHECKING &&
                last != ArCoreApk.Availability.UNKNOWN_TIMED_OUT
            ) {
                return last
            }
            Thread.sleep(200)
        }
        return last
    }

    private fun currentRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: 0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }

    private fun currentDisplaySize(): IntArray =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            intArrayOf(b.width(), b.height())
        } else {
            val m = resources.displayMetrics
            intArrayOf(m.widthPixels, m.heightPixels)
        }

    private fun setStatus(text: String) {
        statusView.text = text
    }

    private fun appendStatus(text: String) {
        statusView.append("\n$text")
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { glThread?.requestStop() }
        runCatching { glThread?.awaitStop(2000) }
        glThread = null
        runCatching { recorder?.close() }
        recorder = null
        Log.i(TAG, "ProbeActivity 结束，数据目录：${getExternalFilesDir(null)?.absolutePath}")
    }

    private companion object {
        const val TAG = "ArProbe"
    }
}
