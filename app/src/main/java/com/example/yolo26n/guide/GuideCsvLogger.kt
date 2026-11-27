package com.example.yolo26n.guide

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 引导通路的落盘记录。**必须独立线程**——写文件绝不能落在传感器回调或分析线程上，
 * 否则一次卡顿会同时毁掉航向与检测（`fps=` 与 `pre_/infer=` 会一起抖）。
 *
 * 队列满时**丢弃并计数**，不做阻塞等待：丢一行日志比卡住主链路可接受得多。
 * 丢弃数会进 1 Hz 汇总行，事后能看出来数据是否可信。
 */
class GuideCsvLogger(
    // 必须 private val：Kotlin 的主构造参数不加 val/var 时只在初始化块可见，
    // 在 open() 这种成员函数里引用会编译失败
    private val context: Context
) {
    private val queue = ArrayBlockingQueue<String>(256)
    private var worker: Thread? = null
    private var writer: BufferedWriter? = null

    @Volatile
    private var running = false

    @Volatile
    var dropped: Int = 0
        private set

    var file: File? = null
        private set

    fun open(): Boolean {
        if (running) return true
        val dir = File(context.getExternalFilesDir(null), "guide")
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.w(TAG, "建目录失败：${dir.absolutePath}")
            return false
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val f = File(dir, "guide_$stamp.csv")
        file = f
        return try {
            writer = BufferedWriter(FileWriter(f, true), 8192)
            writer?.write(HEADER)
            writer?.newLine()
            running = true
            worker = Thread({
                var lastFlush = System.currentTimeMillis()
                while (running || queue.isNotEmpty()) {
                    val line = queue.poll(500, TimeUnit.MILLISECONDS)
                    if (line != null) {
                        try {
                            writer?.write(line)
                            writer?.newLine()
                        } catch (t: Throwable) {
                            Log.w(TAG, "写 CSV 失败：${t.javaClass.simpleName}")
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastFlush > 1_000) {
                        runCatching { writer?.flush() }
                        lastFlush = now
                    }
                }
                runCatching { writer?.flush() }
                runCatching { writer?.close() }
                writer = null
            }, "guide-csv").apply { isDaemon = true; start() }
            Log.i(TAG, "CSV：${f.absolutePath}")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "打开 CSV 失败：${t.javaClass.simpleName}")
            false
        }
    }

    fun log(line: String) {
        if (!running) return
        if (!queue.offer(line)) dropped++
    }

    fun close() {
        running = false
        worker?.join(1_500)
        worker = null
    }

    companion object {
        private const val TAG = "Yolo26"

        /** 列定义与 `verification/guide-l2-*.md` 的分析脚本一一对应，改动必须同步 */
        const val HEADER =
            "t_ms,ev,hdg_raw,hdg_f,lock,err,az,rate,gain,state,yaw_rate,yaw_ok,pitch,jitter,gait,walk,obs_lvl,arb"
    }
}
