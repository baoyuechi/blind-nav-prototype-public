package com.example.yolo26n.audio

import android.util.Log

/**
 * JNI 声明与**安全加载**。
 *
 * 这里绝不能用 `object { init { System.loadLibrary(...) } }`（hrtfdemo 那样写）：
 * 在非 arm64 设备或 native 缺失时，那会变成进程级 `UnsatisfiedLinkError`，直接闪退。
 * 必须由调用方显式 [load] 并检查返回值——失败只是"空间音频不可用"，不能影响主功能。
 */
object SpatialAudioNative {

    private const val TAG = "SpatialAudio"
    private const val LIB = "hrtf_audio"

    @Volatile
    private var loaded = false

    @Volatile
    private var loadError: String? = null

    @Synchronized
    fun load(): Boolean {
        if (loaded) return true
        if (loadError != null) return false
        return try {
            System.loadLibrary(LIB)
            loaded = true
            true
        } catch (t: Throwable) {
            loadError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "loadLibrary($LIB) 失败，空间音频禁用：$loadError")
            false
        }
    }

    fun loadError(): String? = loadError

    // ---- 7 个主入口 ----

    /** @return 非零句柄；0 = 失败（表缺失/头校验不过/引擎创建失败） */
    external fun nativeCreate(sampleRate: Int, frameSize: Int, table: ByteArray): Long

    /** @return 0 = ok，-1 = 无句柄，-2 = 开流失败 */
    external fun nativeStart(handle: Long): Int

    external fun nativeStop(handle: Long)

    external fun nativeDestroy(handle: Long)

    /**
     * 一次调用 = 一次原子 publish（seqlock 单写）。
     * 不要拆成多次调用：那会出现"频率已升档、方位还是上一帧"的错位拍。
     */
    external fun nativeUpdate(
        handle: Long,
        active: Boolean,
        azimuthDeg: Float,
        elevationDeg: Float,
        distanceM: Float,
        rateHz: Float,
        gain: Float
    )

    /** @return [sampleRate, framesPerCallback, backendId, lastError, ticks, xruns] */
    external fun nativeStatus(handle: Long): IntArray

    /** @return 每条 tick 4 个 float：[tMs, dtMs, az, el]，最多 64 条 */
    external fun nativeDrainTicks(handle: Long): FloatArray

    // ---- 自检 ----

    external fun nativeProbe(): String

    external fun nativeBackendEnum(): Int
}
