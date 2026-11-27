package com.example.yolo26n

import android.os.Build
import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 写进 JPEG 元数据的一帧「现场记录」。
 *
 * 为什么放 EXIF 而不是画在图上：图上画字会遮挡像素，而这批图的用途是分析检测质量——
 * 想看的是框和物体，不是水印。放进 EXIF 后，用 Pillow / exiftool 一行就能批量读出来做统计，
 * 图本身保持干净。
 *
 * 字段分三类：
 *   1. 模型侧：用的哪个模型、跑在哪个后端
 *   2. 芯片侧：SoC 厂牌型号、设备型号、系统版本（同一模型在不同设备上的表现差异主要来自这里）
 *   3. 实时数据：fps / conf / 三段耗时 / 框数 —— 都是保存那一刻的真实值，不是平均值
 */
data class SnapshotMeta(
    val modelLabel: String,
    val backend: String,
    val fps: Float,
    val conf: Float,
    val preMs: Float,
    val inferMs: Float,
    val postMs: Float,
    val detections: Int,
    val width: Int,
    val height: Int,
    val timestampMs: Long = System.currentTimeMillis()
) {

    /** 一行摘要，放 EXIF 的 ImageDescription，肉眼/文件管理器里直接能看 */
    val summary: String
        get() = String.format(
            Locale.US,
            "%s/%s fps=%.1f infer=%.1fms pre=%.1f post=%.1f dets=%d conf=%.2f",
            modelLabel, backend, fps, inferMs, preMs, postMs, detections, conf
        )

    /** 结构化版本，放 UserComment，供脚本批量解析 */
    fun toJson(): String = JSONObject().apply {
        put("model", modelLabel)
        put("backend", backend)
        put("fps", round1(fps))
        put("conf", conf)
        put("pre_ms", round1(preMs))
        put("infer_ms", round1(inferMs))
        put("post_ms", round1(postMs))
        put("detections", detections)
        put("width", width)
        put("height", height)
        put("soc_manufacturer", socManufacturer)
        put("soc_model", socModel)
        put("device", Build.MODEL)
        put("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        put("timestamp_ms", timestampMs)
        put("timestamp", isoTime())
    }.toString()

    /**
     * 落到 EXIF。MAKE/MODEL 故意用来装 SoC 而不是厂商——
     * 这份记录关心的是「跑在什么芯片上」，不是「谁家的手机壳」。
     */
    fun writeTo(exif: ExifInterface) {
        exif.setAttribute(ExifInterface.TAG_MAKE, "$socManufacturer $socModel".trim())
        exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "YOLO26 assistive demo")
        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, summary)
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, toJson())
        // EXIF 的时间格式是固定的，不能用 Locale 默认
        exif.setAttribute(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        )
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        exif.saveAttributes()
    }

    private fun isoTime() =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(timestampMs))

    /**
     * Float 直接 toDouble 会带上二进制尾巴（3.2f → 3.200000047683716）：
     * 先格式化成一位小数的字符串再转，JSON 里才是干净的 3.2。
     */
    private fun round1(v: Float): Double = String.format(Locale.US, "%.1f", v).toDouble()
}

/** Build.SOC_* 是 API 31 才有的，低版本退到 hardware 名（如 "qcom" / "sm8550"） */
private val socManufacturer: String
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Build.SOC_MANUFACTURER.takeIf { it.isNotBlank() } ?: Build.MANUFACTURER
    } else {
        Build.MANUFACTURER
    }

private val socModel: String
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Build.SOC_MODEL.takeIf { it.isNotBlank() } ?: Build.HARDWARE
    } else {
        Build.HARDWARE
    }
