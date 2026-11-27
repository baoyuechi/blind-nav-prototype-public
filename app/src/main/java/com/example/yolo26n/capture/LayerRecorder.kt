package com.example.yolo26n.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import com.example.yolo26n.BoxRenderer
import com.example.yolo26n.Detection
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 分层录制：把同一帧拆成三张图分别存盘，给后期单独控制每层的显隐与透明度。
 *
 * ## 为什么要分层
 *
 * 合成在一起之后再拆不开。剪片时真正想要的往往是「原画正常、框半透明、分割层淡入」，
 * 而烧死的 JPEG 只能整层一起调。
 *
 * ## 目录结构
 *
 * ```
 * <外部目录>/rec/20261127_141530/
 *   plate/000001.jpg   原画（无任何叠加），质量 92
 *   boxes/000001.png   透明底：检测框 + 类别 + 米制距离
 *   seg/000001.png     透明底：只含 road(紫)/walkable(琥珀) 色块
 *   frames.csv         时间轴：idx,dt_ms,wall_ms,dets,verdict,seg
 *   README.txt         给剪辑软件看的说明
 * ```
 *
 * 三层同尺寸、同帧号、同一景别（分析流的摆正图），直接拖进时间线叠三条轨道即可。
 *
 * ## 时间轴为什么不均匀
 *
 * 分析流 5–6 fps，且帧间隔在抖（自适应帧率还会变）。所以 CSV 里记的是**每帧真实
 * 相对时刻** [dt_ms]，合成时必须按它给每张图定持续时间——按固定 200 ms 铺，
 * 音画会慢慢错开。
 *
 * ## 线程与丢帧
 *
 * 写盘在独立线程，编码三张图约 20–40 ms。跟不上就**丢帧并记数**，不排队：
 * 排队会让录制越拖越久，最后落后现实好几秒。丢掉的帧在 csv 里就是一段空缺，
 * 但时间戳是真实的，剪出来不会变速。
 */
class LayerRecorder(private val root: File) {

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "layer-recorder").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private val busy = AtomicBoolean(false)

    @Volatile
    var running: Boolean = false
        private set

    /** 本次录制的目录；start 之前为 null */
    @Volatile
    var sessionDir: File? = null
        private set

    /** 已写出的帧数（不含丢弃的） */
    @Volatile
    var written: Int = 0
        private set

    /** 因写盘跟不上而丢弃的帧数 */
    @Volatile
    var dropped: Int = 0
        private set

    private var startWallMs = 0L
    private var csv: FileOutputStream? = null

    /** 已写到第几个槽位（0 基）；-1 表示还没写过 */
    private var lastSlot = -1
    private var lastName: String? = null

    /**
     * 帧号。**与槽位解耦**：槽位只用来算时间，帧号从 1 连续递增。
     * 这样即使录制在 300 ms 后才开始（相机热启动），序列也从 000001 起，
     * 剪辑软件导入图片序列时不会因为起点不是 1 而报错。
     */
    private var seq = 0

    /** 补帧数（为了时间轴均匀而复制的帧） */
    @Volatile
    var duplicated: Int = 0
        private set

    fun start(): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(root, "rec/$stamp")
        for (sub in listOf("plate", "boxes", "seg")) {
            val d = File(dir, sub)
            if (!d.exists() && !d.mkdirs()) throw IOException("无法创建 ${d.path}")
        }
        sessionDir = dir
        written = 0
        dropped = 0
        duplicated = 0
        lastSlot = -1
        lastName = null
        seq = 0
        startWallMs = System.currentTimeMillis()
        csv = FileOutputStream(File(dir, "frames.csv")).apply {
            write("idx,dt_ms,wall_ms,dets,verdict,seg,dup\n".toByteArray())
        }
        File(dir, "README.txt").writeText(
            """
            分层录制素材，每帧三张图，文件名同帧号：

              plate/NNNNNN.jpg  原画，无任何叠加
              boxes/NNNNNN.png  透明底：检测框 + 类别 + 米制距离
              seg/NNNNNN.png    透明底：仅道路分割色块（紫=车道，琥珀=可走）

            用法：三层同尺寸、同一景别，按帧号对齐，各放一条轨道。
            boxes 层一般 100% 不透明；seg 层建议 35%–55%，可做淡入。

            时间轴：已按 **10 fps 均匀化**（每帧 100 ms），直接按 10 fps 导入即可，
            不需要再对时间。分析流实测 5–6.5 fps 且间隔在抖，缺的槽位用上一帧
            复制补齐（只复制字节、不重新编码），所以序列长度等于真实时长。

            frames.csv 每行一帧：
              idx     帧号（与文件名一致）
              dt_ms   该帧在时间轴上的毫秒位置
              dets    检测数；dup=1 的行为 -1（见下）
              verdict 当时的判决文字
              seg     该帧是否有分割层
              dup     1 = 补帧（内容复制自上一帧，不是新数据）

            帧是分析流（通常 640×480）而非 1080p——这是刻意的：
            叠加坐标只在这个分辨率下与原画严格对应。
            """.trimIndent()
        )
        running = true
        Log.i(TAG, "分层录制开始 → ${dir.absolutePath}")
        return dir
    }

    fun stop() {
        running = false
        runCatching { csv?.flush(); csv?.close() }
        csv = null
        Log.i(TAG, "分层录制结束：已写 $written 帧，丢弃 $dropped 帧 → ${sessionDir?.absolutePath}")
    }

    /**
     * 提交一帧。**调用方保证 bitmap 在本方法返回前不被回收**——内部会先复制。
     *
     * @param mask 已是内容区裁好的分割色块图（透明底），null 表示本帧没有
     */
    fun offer(
        upright: Bitmap,
        detections: List<Detection>,
        spaceTexts: List<String>,
        mask: Bitmap?,
        verdict: String?,
        nowMs: Long
    ) {
        if (!running) return
        if (!busy.compareAndSet(false, true)) {
            dropped++
            return
        }
        // 复制：upright 归 Frame 所有，process() 返回后就会被回收
        val plate = runCatching { upright.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        if (plate == null) {
            busy.set(false)
            dropped++
            return
        }
        exec.execute {
            try {
                writeFrame(plate, detections, spaceTexts, mask, verdict, nowMs)
                written++
            } catch (t: Throwable) {
                Log.w(TAG, "录制写盘失败：${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { plate.recycle() }
                busy.set(false)
            }
        }
    }

    private fun writeFrame(
        plate: Bitmap,
        detections: List<Detection>,
        spaceTexts: List<String>,
        mask: Bitmap?,
        verdict: String?,
        nowMs: Long
    ) {
        val dir = sessionDir ?: return
        // 均匀时间轴：把这帧放进它在时间上的槽位，缺的槽用上一帧复制补齐。
        // 剪辑软件按固定帧率导入时，只有这样长度才对得上真实时长。
        val slot = ((nowMs - startWallMs) / SLOT_MS).toInt()
        if (slot <= lastSlot) return          // 同一槽内已有帧，保留先到的
        for (gap in (lastSlot + 1) until slot) {
            val prev = lastName ?: break
            seq++
            val nm = String.format(Locale.US, "%06d", seq)
            if (copyLayers(dir, prev, nm)) {
                duplicated++
                // 补帧的元数据属于"上一帧"，这里不冒充本帧：dets=-1、verdict=同前
                csvRow(seq, (gap * SLOT_MS).toInt(), dup = true, dets = -1,
                    verdict = "同前", seg = mask != null)
            }
        }

        seq++
        val name = String.format(Locale.US, "%06d", seq)
        val w = plate.width
        val h = plate.height

        // 1) 原画
        FileOutputStream(File(dir, "plate/$name.jpg")).use {
            plate.compress(Bitmap.CompressFormat.JPEG, 92, it)
        }

        // 2) 框层：透明底，只画框与文字
        val boxes = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val k = w / 640f
            BoxRenderer().draw(
                Canvas(boxes), detections,
                offX = 0f, offY = 0f,
                scaleX = w.toFloat(), scaleY = h.toFloat(),
                strokePx = 3f * k, textPx = 11f * k,
                suffixes = spaceTexts
            )
            FileOutputStream(File(dir, "boxes/$name.png")).use {
                boxes.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            boxes.recycle()
        }

        // 3) 分割层：透明底。没有掩码时也写一张全透明的，
        //    这样帧号不会断——剪辑软件对缺帧的序列处理很不友好
        val seg = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            if (mask != null) {
                Canvas(seg).drawBitmap(
                    mask, null,
                    android.graphics.Rect(0, 0, w, h),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                )
            }
            FileOutputStream(File(dir, "seg/$name.png")).use {
                seg.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            seg.recycle()
        }

        csvRow(seq, (slot * SLOT_MS).toInt(), dup = false, dets = detections.size,
            verdict = verdict, seg = mask != null)
        lastSlot = slot
        lastName = name
    }

    /** 给补帧用：把上一组三层文件按字节复制成新帧号（不重新编码） */
    private fun copyLayers(dir: File, from: String, to: String): Boolean = runCatching {
        File(dir, "plate/$from.jpg").copyTo(File(dir, "plate/$to.jpg"), overwrite = true)
        File(dir, "boxes/$from.png").copyTo(File(dir, "boxes/$to.png"), overwrite = true)
        File(dir, "seg/$from.png").copyTo(File(dir, "seg/$to.png"), overwrite = true)
        true
    }.getOrElse { false }

    private fun csvRow(idx: Int, dtMs: Int, dup: Boolean, dets: Int, verdict: String?, seg: Boolean) {
        runCatching {
            val row = "$idx,$dtMs,$dtMs,$dets,${(verdict ?: "").replace(',', '，')}," +
                "${if (seg) 1 else 0},${if (dup) 1 else 0}\n"
            csv?.write(row.toByteArray())
        }
    }

    private companion object {
        const val TAG = "Yolo26"

        /**
         * 时间轴槽位长度。取 100 ms（10 fps）而不是 200 ms：
         * 分析流实测 5–6.5 fps（间隔 154–200 ms），200 ms 会把一部分真帧挤掉，
         * 100 ms 能容纳全部真帧，多出来的槽用复制补齐。
         */
        const val SLOT_MS = 100L
    }
}
