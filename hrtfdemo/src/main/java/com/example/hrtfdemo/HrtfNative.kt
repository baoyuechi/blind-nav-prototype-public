package com.example.hrtfdemo

/**
 * JNI 薄层：只负责把 UI 参数与 SOFA 字节灌给 native SDK，不承载任何业务逻辑。
 * 与 hrtf_jni.cpp 中的 Java_com_example_hrtfdemo_HrtfNative_* 一一对应。
 */
object HrtfNative {

    init {
        System.loadLibrary("hrtf_jni")
    }

        /**
     * @param backend 0=原始 HRIR 卷积(默认，保留 ITD) 1=Steam Audio SOFA 2=Steam Audio 内置 HRTF
     */
    external fun nativeCreate(
        sampleRate: Int,
        frameSize: Int,
        sofa: ByteArray?,
        table: ByteArray?,
        backend: Int
    ): Long

    external fun nativeStart(handle: Long): Int
    external fun nativeStop(handle: Long)
    external fun nativeDestroy(handle: Long)
    external fun nativeReset(handle: Long)

    external fun nativeSetSource(
        handle: Long,
        azimuthDeg: Float,
        elevationDeg: Float,
        distanceM: Float
    )

    /** 第一阶段传恒等朝向 (0,0,0)；SDK 已实现完整旋转，只是不接传感器。 */
    external fun nativeSetOrientation(
        handle: Long,
        yawDeg: Float,
        pitchDeg: Float,
        rollDeg: Float
    )

    /** 0 = 干声 bypass，1 = 完全空间化。 */
    external fun nativeSetBlend(handle: Long, blend: Float)

    /** 0=sine 1=pink noise 2=pulse。 */
    external fun nativeSetSourceType(handle: Long, type: Int)

    /**
     * 耳平面校准。
     * @param biasDeg       仰角偏置（度），恒为增量，正值=抬高
     * @param followSource  false = 锁到耳平面（忽略仰角输入，只渲染 bias）
     * @param tiltDb        7.5 kHz peaking 谱高度微调，±6 dB，0=旁路
     */
    external fun nativeSetCalibration(
        handle: Long,
        biasDeg: Float,
        followSource: Boolean,
        tiltDb: Float
    )

    /** [bias, follow(0/1), tilt, elMin, elMax]：后者是当前后端真正覆盖的仰角范围。 */
    external fun nativeGetCalibration(handle: Long): FloatArray

    /** [sampleRate, framesPerCallback, backendId, lastError]。 */
    external fun nativeGetStatus(handle: Long): IntArray
}
