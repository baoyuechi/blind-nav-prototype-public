package com.example.arcoreprobe

import android.content.Context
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
    private val onStatus: (String) -> Unit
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

            recorder.writeSession(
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

                // 彩色图只取一次尺寸：用来判断深度图是否被裁剪
                if (!loggedColor) {
                    runCatching {
                        frame.acquireCameraImage().use { img ->
                            onStatus(
                                "彩色图 ${img.width}x${img.height} fmt=${img.format} " +
                                    "intrinsics f=(${focal[0]},${focal[1]}) c=(${pp[0]},${pp[1]}) " +
                                    "dim=(${imgDim[0]},${imgDim[1]})"
                            )
                        }
                    }.onFailure { Log.w(TAG, "取彩色图失败：${it.javaClass.simpleName}") }
                    loggedColor = true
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

    private fun arCoreApkVersion(): String = runCatching {
        val info = appContext.packageManager.getPackageInfo("com.google.ar.core", 0)
        info.versionName ?: "?"
    }.getOrDefault("not installed")

    private companion object {
        const val TAG = "ArProbe"
    }
}
