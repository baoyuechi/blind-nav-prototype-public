package com.example.yolo26n.audio

/**
 * 航向引导的对外契约。
 *
 * 为什么不复用 [CueSink] / [SpatialFocus]：`SpatialFocus` 是「障碍物在哪」——
 * 8 个字段（距离、横向、顶边高度、挂载高度…）对航向误差毫无意义，
 * 只能塞假值，以后必然有人读错。两个概念用两个接口，和 [CueSink] 里
 * 「`:audio` 自己定义契约、`:app` 做一次映射」的原则一致。
 */
enum class GuideState {
    /** 未启用 */
    DISARMED,

    /** 已启用但没有锁定参考航向（刚打开、刚清锁、或姿态不可信） */
    WAITING_LOCK,

    /** 锁定中且偏差在死区内 —— 静音，这是常态 */
    ON_LINE,

    /** 偏离死区，正在用蜂鸣引导修正 */
    VEER,

    /** 偏得太远，改为报警节奏而不是继续引导 */
    ALARM
}

/**
 * 一条引导提示。
 *
 * 与 [CuePolicy.Cue] 共用同一套引擎约定：`azimuthDeg` **左正右负**，
 * 正值 = 声像偏左 = 提示「往左修正」。
 */
data class GuideCue(
    val active: Boolean,
    val azimuthDeg: Float,
    val rateHz: Float,
    val gain: Float,
    val state: GuideState,
    val atMs: Long
) {
    companion object {
        fun idle(state: GuideState, atMs: Long): GuideCue =
            GuideCue(false, 0f, 1f, 0f, state, atMs)
    }
}

interface GuideSink {
    /**
     * 由引导线程以固定频率（10 Hz）调用。
     *
     * @param cue null = 主动熄火（关闭开关 / 解除武装 / 解锁）
     */
    fun onGuide(cue: GuideCue?)
}
