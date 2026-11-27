package com.example.yolo26n

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把「原始帧 + 检测框」合成成一张干净图，连同现场元数据一起保存。
 *
 * 为什么不直接截屏：截屏会把统计面板、按钮、状态栏一起拍进去，而这张图的用途是当证据/复查材料，
 * 带 UI 反而碍事。这里从分析流的 Bitmap 重新合成，天然不含任何 UI——
 * 和屏幕显示的唯一差别是不做 FILL_CENTER 裁剪（整帧完整保留），框的位置按同一套 [BoxRenderer] 绘制。
 *
 * 元数据走 EXIF（见 [SnapshotMeta]），写在中转文件上再按字节复制到目标位置，
 * 这样 APP1 段完整保留，既不用碰 MediaStore 的可写 fd，也不受存储位置影响。
 *
 * 保存在调用方线程（分析线程）同步执行：编码+写盘约 20–60 ms，会吃掉一帧，
 * 但这是用户主动触发的一次性动作，不值得为它引入异步队列。
 */
internal object SnapshotSaver {

    /** 保存成功返回给人看的位置描述，失败抛异常由调用方提示。 */
    fun save(
        context: Context,
        upright: Bitmap,
        detections: List<Detection>,
        meta: SnapshotMeta,
        spaceTexts: List<String> = emptyList()
    ): String {
        val shot = render(upright, detections, spaceTexts)
        val tmp = File(context.cacheDir, "snapshot_${meta.timestampMs}.jpg")
        try {
            FileOutputStream(tmp).use { out ->
                if (!shot.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    throw IOException("JPEG 编码失败")
                }
            }
            // 在中转文件上写 EXIF，随后按字节复制，元数据自然跟过去
            meta.writeTo(ExifInterface(tmp.absolutePath))

            val name = fileName(meta.timestampMs)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveToGallery(context, tmp, name)
            } else {
                // API 26–28 写相册需要 WRITE_EXTERNAL_STORAGE，为免引入权限流程，
                // 直接落到应用外部目录（卸载前一直在，adb pull 方便）
                saveToAppDir(context, tmp, name)
            }
        } finally {
            if (!shot.isRecycled) shot.recycle()
            tmp.delete()
        }
    }

    /** 原帧打底 + 整帧映射画框，不带任何 UI。 */
    private fun render(
        upright: Bitmap,
        detections: List<Detection>,
        spaceTexts: List<String>
    ): Bitmap {
        val out = Bitmap.createBitmap(upright.width, upright.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(upright, 0f, 0f, null)

        // 以 640 宽为基准缩放描边/字号，与屏幕上 640×480 分析流的视觉比例一致
        val k = out.width / 640f
        BoxRenderer().draw(
            canvas, detections,
            offX = 0f, offY = 0f,
            scaleX = out.width.toFloat(), scaleY = out.height.toFloat(),
            strokePx = 3f * k, textPx = 11f * k,
            // 米制距离也画进留证图：事后复核时"框对不对"和"距离算得对不对"要一起看
            suffixes = spaceTexts
        )
        return out
    }

    private fun fileName(ts: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
        return "yolo26_$stamp.jpg"
    }

    private fun saveToGallery(context: Context, src: File, name: String): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Yolo26")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore 拒绝插入（存储空间或权限问题）")

        resolver.openOutputStream(uri)?.use { out ->
            src.inputStream().use { it.copyTo(out) }
        } ?: throw IOException("无法打开输出流")

        // 清除 pending，否则相册里看不到
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "相册 ${Environment.DIRECTORY_PICTURES}/Yolo26/$name"
    }

    private fun saveToAppDir(context: Context, src: File, name: String): String {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
            ?: context.filesDir
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建目录 ${dir.path}")
        val file = File(dir, name)
        src.copyTo(file, overwrite = true)
        return file.absolutePath
    }
}
