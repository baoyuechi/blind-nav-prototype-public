package com.example.yolo26n.capture

import java.io.Closeable

/**
 * 帧源。
 *
 * 存在的唯一理由：**把"相机怎么打开"从"拿到帧之后做什么"里切出来**。
 * 一个相机同时只能有一个 client，所以 ARCore 与 CameraX 不能共存；
 * 但只要下游只认 [Frame]，换采集栈就只是换一个实现。
 *
 * 三条契约，实现方必须遵守：
 * 1. [start] 之后，按配置的帧率在**自己的线程**回调 [Listener.onFrame]；
 *    回调是串行的（同一时刻只有一帧在处理），下游可以放心持有单实例检测器。
 * 2. 交给监听者的 [Frame] 由监听者负责 close；**被丢弃的帧由源自己 close**
 *    （例如节流丢掉的帧）。漏关一帧就会让管线饿死。
 * 3. [stop] 返回后不再有新回调。
 */
interface FrameSource : Closeable {

    val kind: SourceKind

    val capabilities: SourceCapabilities

    /** 在 [start] 之前调用；运行中调用不保证立即生效（实现可以下帧生效） */
    fun configure(config: SourceConfig)

    fun start(listener: Listener)

    /**
     * 解绑相机/结束会话。与 [close] 的区别：[stop] 之后还能再次 [start]（切镜头就是这条路），
     * [close] 是终态。
     */
    fun stop()

    /**
     * 黑屏省电：停掉预览这条渲染通路，采集与分析继续。
     *
     * CameraX 实现是真的 `unbind(previewUseCase)`——这是发光面积 92% → 0.35% 的来源。
     * 返回 false 表示该来源没有可解绑的预览（例如未来的 ARCore 实现）。
     */
    fun setPreviewEnabled(enabled: Boolean): Boolean

    interface Listener {
        /** 一帧可用。实现方已按 [SourceConfig.targetFps] 丢过帧，这里收到的是"要处理"的帧 */
        fun onFrame(frame: Frame)

        /**
         * 相机绑定完成。
         *
         * @param backCameraCount 后置摄像头个数
         * @param ultrawideAvailable 本机是否真的能切到超广角（独立子相机或逻辑相机的物理子相机）
         */
        fun onBound(backCameraCount: Int, ultrawideAvailable: Boolean)

        /** 无法恢复的错误。调用方应给出可感知的提示（震动/日志），不要静默 */
        fun onError(error: SourceError)
    }
}
