package com.example.yolo26n.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * `hrtf_table.bin` 头校验。
 *
 * 为什么在 Kotlin 侧先校验：native 侧校验失败只会让 `nativeCreate` 返回 0，
 * 而"引擎没起来"和"library 没加载"在日志上长得很像，是最难查的一类失效。
 * 先在这里把原因说清楚，日志才有用。
 *
 * 格式（与 `hrtf-engine/tools/export_hrtf_table.py` 一致）：
 * ```
 * magic[8]  = "HRTFTBL1"
 * u32 version, numPos, numTaps, numChannels, sampleRate, reserved
 * f32 dirs[numPos*3]              // 单位方向，+X right / +Y up / -Z ahead
 * f32 ir[numPos*2*numTaps]        // [pos][channel(L,R)][tap]
 * ```
 */
object HrtfTable {

    private val MAGIC = "HRTFTBL1".toByteArray(Charsets.US_ASCII)
    const val REQUIRED_SAMPLE_RATE = 48_000

    /** @return null 表示通过；否则是给人看的原因 */
    fun validate(bytes: ByteArray): String? {
        if (bytes.size < 32) return "头都不够 32 字节（size=${bytes.size}）"
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) return "magic 不匹配（不是 HRTFTBL1）"
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(8)
        val version = bb.int
        val numPos = bb.int
        val numTaps = bb.int
        val channels = bb.int
        val sampleRate = bb.int
        bb.int // reserved

        if (version != 1) return "version=$version，只支持 1"
        if (channels != 2) return "channels=$channels，只支持双耳"
        if (sampleRate != REQUIRED_SAMPLE_RATE) {
            return "sampleRate=$sampleRate，需要 $REQUIRED_SAMPLE_RATE（本轮不做重采样）"
        }
        if (numPos <= 0 || numTaps <= 0) return "numPos=$numPos numTaps=$numTaps 非法"

        val need = 32L + numPos.toLong() * 12L + numPos.toLong() * 2L * numTaps * 4L
        if (bytes.size.toLong() < need) {
            return "长度不足：需要 $need 字节，实际 ${bytes.size}"
        }
        return null
    }

    fun describe(bytes: ByteArray): String {
        if (bytes.size < 32) return "size=${bytes.size}"
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(8)
        bb.int
        val numPos = bb.int
        val numTaps = bb.int
        bb.int
        val sr = bb.int
        return "${numPos}dir/${numTaps}taps/${sr}Hz/${bytes.size / 1024}KB"
    }
}
