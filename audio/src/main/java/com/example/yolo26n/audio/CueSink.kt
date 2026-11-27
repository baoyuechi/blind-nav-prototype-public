package com.example.yolo26n.audio

/**
 * 判决层交给音频层的数据契约。
 *
 * 为什么 `:audio` 自己定义 [CueLevel] 而不复用 `space.Severity`：
 * 反过来依赖 `:app` 会让 45 条纯 Kotlin 单测的包结构被污染。`:app` 侧做一次
 * `when` 映射（3 行）比让库反向依赖应用层干净得多。
 */
enum class CueLevel(val rank: Int) {
    INFO(1), CAUTION(2), STOP(3)
}

data class SpatialFocus(
    val level: CueLevel,
    /** 按框底边接地估算的距离 */
    val distanceM: Float,
    /** 保守下界（悬空物体比 [distanceM] 近得多）；STOP 档用它 */
    val safeDistanceM: Float,
    /** 横向偏移，**右正左负**（与 GroundProjection 的约定一致） */
    val lateralM: Float,
    /** 顶边离地高度，用来估仰角 */
    val topHeightM: Float,
    /** 相机光心离地高度（同一帧的，别用默认值） */
    val mountHeightM: Float,
    /** IMU 是否稳定。只影响措辞，不影响方位 */
    val precise: Boolean,
    val atMs: Long
)

/** `:app` 只依赖这个接口，不依赖 [SpatialAudio] 的具体实现 */
interface CueSink {
    /** 分析线程调用，6 Hz。传 null 表示"本帧没有需要提示的目标" */
    fun onFocus(focus: SpatialFocus?)
}
