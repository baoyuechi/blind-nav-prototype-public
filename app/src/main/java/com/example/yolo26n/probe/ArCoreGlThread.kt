package com.example.yolo26n.probe

import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import java.util.Locale

/**
 * ARCore 的采集循环。所有 GL/ARCore 调用都在这条线程上。
 *
 * 为什么 `Session` 也在这条线程创建：`update()` 需要 current 的 GL 上下文
 * （否则 `MissingGlContextException`），把 Session、EGL、update 放在同一条线程上，
 * 就不存在"上下文在 A 线程、调用在 B 线程"这类只有真机才炸的问题。
 *
 * 采集只做三件事：取帧、统计、落盘。**不做任何算法**——探针是仪器，不是组件。
 */
class ArCoreGlThread(
    private val appContext: Context,
    private val displayRotation: () -> Int,
    private val displaySize: () -> IntArray,
    private val recorder: ProbeRecorder,
    private val onStatus: (String) -> Unit,
    /** 低频预览：没有画面就是盲拍，取景错了白走一趟。约 5 fps 足够对准 */
    private val onPreview: ((android.graphics.Bitmap) -> Unit)? = null
) {

    private val thread = HandlerThread("arcore-gl")
    private var handler: Handler? = null

    @Volatile
    private var running = false

    @Volatile
    private var started = false

    fun start() {
        thread.start()
        handler = Handler(thread.looper)
        handler?.post { loop() }
    }

    /**
     * 请求停止。**不阻塞**：`close()` 要几秒，必须在后台线程完成。
     * 返回后由调用方决定是否 join。
     */
    fun requestStop() {
        running = false
    }

    fun awaitStop(timeoutMs: Long) {
        runCatching { thread.quitSafely(); thread.join(timeoutMs) }
        if (thread.isAlive) Log.w(TAG, "GL 线程 ${timeoutMs}ms 未退出，放弃等待（不阻塞主线程）")
    }

    private fun loop() {
        val egl = EglCore(TAG)
        if (!egl.init()) {
            onStatus("EGL 初始化失败")
            return
        }
        onStatus("GL 就绪：${egl.glVersion}")

        var session: Session? = null
        try {
            val s = Session(appContext)
            session = s
            val cfg = s.config

            // 深度默认是关的，必须显式开；开之前先问支不支持
            val depthSupported = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
            if (depthSupported) {
                cfg.depthMode = Config.DepthMode.AUTOMATIC
            }
            s.configure(cfg)

            val (w, h) = displaySize().let { it[0] to it[1] }
            s.setDisplayGeometry(displayRotation(), w, h)

            // 关键一步：ARCore 的相机帧以外部纹理的形式送入，`update()` 前必须先告诉它纹理名，
            // 否则抛 TextureNotSetException（第一次跑就撞上了，见 15:23:30 那条）。
            // 探针不显示画面，所以只建纹理、不写 shader——但纹理必须真的存在且当前绑定。
            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[0])
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
            )
            val texErr = GLES20.glGetError()
            if (texErr != GLES20.GL_NO_ERROR) {
                Log.w(TAG, "建纹理报错 0x${Integer.toHexString(texErr)}（继续，可能仍能用）")
            }
            s.setCameraTextureName(texIds[0])

            s.resume()

            val cameraConfig = runCatching { s.cameraConfig }.getOrNull()
            val camDesc = buildString {
                append("depthSupported=$depthSupported")
                cameraConfig?.let {
                    append(" fpsRange=${it.fpsRange}")
                    append(" depthSensorUsage=${it.depthSensorUsage}")
                    append(" imageSize=${it.imageSize}")
                    append(" textureSize=${it.textureSize}")
                }
            }
            onStatus("Session 已启动：$camDesc")

            recorder.saveSession(
                """
                {
                  "device": "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                  "soc": "${android.os.Build.SOC_MODEL}",
                  "android": "${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})",
                  "arCoreApkVersion": "${arCoreApkVersion()}",
                  "depthSupported": $depthSupported,
                  "display": {"rotation": ${displayRotation()}, "w": $w, "h": $h},
                  "cameraConfig": "${camDesc.replace("\"", "'")}",
                  "startedAtMs": ${System.currentTimeMillis()}
                }
                """.trimIndent()
            )

            running = true
            started = true
            var frameIdx = 0
            var depthOk = 0
            var noDepth = 0
            var loggedColor = false

            while (running) {
                val tUpdate = SystemClock.elapsedRealtimeNanos()
                val frame = s.update()
                val updateMs = (SystemClock.elapsedRealtimeNanos() - tUpdate) / 1e6

                // timestamp == 0 表示还没拿到真正的相机帧（启动阶段常见）
                if (frame.timestamp == 0L) continue
                frameIdx++

                val cam = frame.camera
                val tracking = cam.trackingState
                val pose = cam.pose
                val intr = cam.imageIntrinsics
                val focal = intr.focalLength
                val pp = intr.principalPoint
                val imgDim = intr.imageDimensions

                // 第一帧：把内参落盘。离线分析要靠它把"第 37 行"换算成"几米"，
                // 只写进日志是不够的——日志会被冲掉，而 depth/*.bin 要能独立复算。
                if (!loggedColor) {
                    recorder.saveSession(
                        String.format(
                            Locale.US,
                            """{"imageWidth":%d,"imageHeight":%d,"fx":%.4f,"fy":%.4f,"cx":%.4f,"cy":%.4f,
                               "depthUnit":"mm","depthZeroIsInvalid":true,
                               "note":"fx/fy/cx/cy 按 ARCore imageDimensions 像素口径；深度值为主轴 z 投影，非射线长度"}""",
                            imgDim[0], imgDim[1], focal[0], focal[1], pp[0], pp[1]
                        ),
                        "camera.json"
                    )
                    onStatus(
                        "内参 f=(${focal[0]},${focal[1]}) c=(${pp[0]},${pp[1]}) " +
                            "dim=(${imgDim[0]},${imgDim[1]})"
                    )
                    loggedColor = true
                }

                // 彩色帧：每 30 帧存一张。没有它，事后无法判断深度当时看的是什么
                // （"这 0.17 m 的阶跃是台阶还是桌沿"只能靠眼睛核）
                val needSave = frameIdx % 30 == 0
                val needPreview = onPreview != null && frameIdx % 6 == 0
                if (needSave || needPreview) {
                    grabColorJpeg(frame)?.let { jpeg ->
                        if (needSave) recorder.saveColor(frameIdx, jpeg)
                        if (needPreview) runCatching {
                            android.graphics.BitmapFactory
                                .decodeByteArray(jpeg, 0, jpeg.size)
                                ?.let { bmp -> onPreview?.invoke(bmp) }
                        }
                    }
                }

                var depthDesc = "none"
                var validRatio = 0f
                var p05 = 0
                var p50 = 0
                var p95 = 0
                var dw = 0
                var dh = 0

                val tAcq = SystemClock.elapsedRealtimeNanos()
                val depth = try {
                    frame.acquireDepthImage16Bits()
                } catch (e: NotYetAvailableException) {
                    null
                } catch (t: Throwable) {
                    Log.w(TAG, "取深度异常：${t.javaClass.simpleName}: ${t.message}")
                    null
                }
                val acqMs = (SystemClock.elapsedRealtimeNanos() - tAcq) / 1e6

                if (depth != null) {
                    depthOk++
                    try {
                        val plane = depth.planes[0]
                        dw = depth.width
                        dh = depth.height
                        val buf = plane.buffer
                        val dup = buf.duplicate()
                        dup.rewind()
                        val bytes = ByteArray(dup.remaining())
                        dup.get(bytes)

                        // 统计（采样，避免每帧全量遍历）：0 = 无数据，必须排除后再算分位
                        val step = 2
                        val samples = ArrayList<Int>(dw / step * dh / step)
                        var zeros = 0
                        var total = 0
                        var y = 0
                        while (y < dh) {
                            var x = 0
                            while (x < dw) {
                                val off = y * plane.rowStride + x * plane.pixelStride
                                if (off + 1 < bytes.size) {
                                    val mm = (bytes[off].toInt() and 0xFF) or
                                        ((bytes[off + 1].toInt() and 0xFF) shl 8)
                                    total++
                                    if (mm == 0) zeros++ else samples.add(mm)
                                }
                                x += step
                            }
                            y += step
                        }
                        validRatio = if (total == 0) 0f else (total - zeros).toFloat() / total
                        if (samples.isNotEmpty()) {
                            samples.sort()
                            p05 = samples[(samples.size * 0.05).toInt().coerceIn(0, samples.size - 1)]
                            p50 = samples[(samples.size * 0.50).toInt().coerceIn(0, samples.size - 1)]
                            p95 = samples[(samples.size * 0.95).toInt().coerceIn(0, samples.size - 1)]
                        }
                        depthDesc = "${dw}x$dh rs=${plane.rowStride} ps=${plane.pixelStride}"

                        // 稀疏落盘：每 10 帧存一份原始字节
                        if (frameIdx % 10 == 0) {
                            recorder.saveDepth(
                                frameIdx, bytes, dw, dh,
                                plane.rowStride, plane.pixelStride, depth.format
                            )
                        }

                        recorder.writeMeta(
                            String.format(Locale.US,
                                """{"idx":%d,"ts":%d,"tracking":"%s","validRatio":%.3f,"zP05":%d,"zP50":%d,"zP95":%d,"dw":%d,"dh":%d,"pose":[%.3f,%.3f,%.3f],"quat":[%.3f,%.3f,%.3f,%.3f],"updateMs":%.1f,"acqMs":%.1f}""",
                                frameIdx, frame.timestamp, tracking, validRatio,
                                p05, p50, p95, dw, dh,
                                pose.translation[0], pose.translation[1], pose.translation[2],
                                pose.rotationQuaternion[0], pose.rotationQuaternion[1],
                                pose.rotationQuaternion[2], pose.rotationQuaternion[3],
                                updateMs, acqMs
                            )
                        )
                    } finally {
                        depth.close() // 必须关：Image 池很小，漏一帧就饿死
                    }
                } else {
                    noDepth++
                }

                // 日志：每 15 帧一条，避免刷屏掩盖真正的错误
                if (frameIdx % 15 == 0) {
                    onStatus(
                        String.format(Locale.US,
                            "#%d %s depth=%s valid=%.2f z50=%dmm | 有深度 %d 帧 / 无 %d 帧 | update %.0fms",
                            frameIdx, tracking, depthDesc, validRatio, p50, depthOk, noDepth, updateMs
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "ARCore 循环异常：${t.javaClass.simpleName}: ${t.message}", t)
            onStatus("循环异常：${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { session?.pause() }
            runCatching { session?.close() }
            egl.release()
            recorder.close()
            onStatus("已停止并释放")
        }
    }

    /** 把 ARCore 的 YUV_420_888 转成 NV21 再压 JPEG。只用于人工核对，不参与任何计算 */
    private fun grabColorJpeg(frame: com.google.ar.core.Frame): ByteArray? {
        var img: android.media.Image? = null
        try {
            img = frame.acquireCameraImage()
            val w = img.width
            val h = img.height
            val nv21 = ByteArray(w * h * 3 / 2)
            val y = img.planes[0]
            val u = img.planes[1]
            val v = img.planes[2]
            var pos = 0
            val yBuf = y.buffer
            for (row in 0 until h) {
                yBuf.position(row * y.rowStride)
                yBuf.get(nv21, pos, w)
                pos += w
            }
            val vBuf = v.buffer
            val uBuf = u.buffer
            for (row in 0 until h / 2) {
                for (col in 0 until w / 2) {
                    val o = row * u.rowStride + col * u.pixelStride
                    nv21[pos++] = vBuf.get(o)   // NV21 是 VU 交织
                    nv21[pos++] = uBuf.get(o)
                }
            }
            val out = java.io.ByteArrayOutputStream()
            android.graphics.YuvImage(
                nv21, android.graphics.ImageFormat.NV21, w, h, null
            ).compressToJpeg(android.graphics.Rect(0, 0, w, h), 85, out)
            return out.toByteArray()
        } catch (t: Throwable) {
            Log.w(TAG, "取彩色帧失败：${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            runCatching { img?.close() }
        }
    }

    private fun arCoreApkVersion(): String = runCatching {
        val info = appContext.packageManager.getPackageInfo("com.google.ar.core", 0)
        info.versionName ?: "?"
    }.getOrDefault("not installed")

    private companion object {
        const val TAG = "ArProbe"
    }
}
