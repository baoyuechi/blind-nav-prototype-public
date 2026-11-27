package com.example.yolo26n.probe

import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 落盘。原则：**原始字节不加工**。
 *
 * 深度存 `uint16 LE` 的原始 plane 字节（含 rowStride），而不是转成 float 或 float32 的米——
 * 一旦加工，离线复核时就分不清"是采集错了还是脚本错了"。0 值原样保留（0 = 无数据）。
 */
class ProbeRecorder(private val baseDir: File) {

    private var dir: File? = null
    private var meta: BufferedWriter? = null

    fun open(scene: String): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val d = File(baseDir, "arcore/$stamp-$scene")
        d.mkdirs()
        File(d, "depth").mkdirs()
        File(d, "color").mkdirs()
        dir = d
        meta = BufferedWriter(OutputStreamWriter(FileOutputStream(File(d, "meta.jsonl"), true)))
        Log.i(TAG, "落盘目录：${d.absolutePath}")
        return d
    }

    fun saveSession(json: String, name: String = "session.json") {
        val d = dir ?: return
        runCatching { File(d, name).writeText(json) }
            .onFailure { Log.w(TAG, "写 $name 失败：${it.javaClass.simpleName}") }
    }

    /** 彩色帧落盘。存 JPEG 而不是 PNG：探针只用来人工核对"深度当时看的是哪儿"，不需要无损 */
    fun saveColor(idx: Int, jpeg: ByteArray) {
        val d = dir ?: return
        runCatching {
            FileOutputStream(File(d, "color/${"%06d".format(idx)}.jpg")).use { it.write(jpeg) }
        }.onFailure { Log.w(TAG, "写彩色帧失败：${it.javaClass.simpleName}") }
    }

    fun writeMeta(line: String) {
        val w = meta ?: return
        runCatching { w.write(line); w.newLine(); w.flush() }
            .onFailure { Log.w(TAG, "写 meta 失败：${it.javaClass.simpleName}") }
    }

    fun saveDepth(
        idx: Int,
        bytes: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        format: Int
    ) {
        val d = dir ?: return
        runCatching {
            FileOutputStream(File(d, "depth/${"%06d".format(idx)}.bin")).use { it.write(bytes) }
            File(d, "depth/${"%06d".format(idx)}.json").writeText(
                """{"w":$width,"h":$height,"rowStride":$rowStride,"pixelStride":$pixelStride,"format":$format,"unit":"mm","zeroIsInvalid":true}"""
            )
        }.onFailure { Log.w(TAG, "写 depth 失败：${it.javaClass.simpleName}") }
    }

    fun close() {
        runCatching { meta?.flush(); meta?.close() }
        meta = null
    }

    private companion object {
        const val TAG = "ArProbe"
    }
}
