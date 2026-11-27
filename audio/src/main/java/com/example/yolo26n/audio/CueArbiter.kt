package com.example.yolo26n.audio

/**
 * 障碍提示与航向引导的**单一裁决点**。
 *
 * ## 为什么需要它
 *
 * 现在有两条通路会往同一个引擎槽里下发参数：分析线程（6 Hz，障碍）与
 * 引导线程（10 Hz，航向）。而 native 侧的 `CueParams` 是 seqlock **单写者**假设
 * （`tick_source.h` 顶部注释），两个线程各自 publish 会毁掉 `epochCounter_`。
 * 所以必须有一个地方决定「这一帧归谁」，并且所有下发都走同一把锁。
 *
 * ## 规则（写死，不做"智能"）
 *
 * - **障碍永远优先**，包括引导处于 ALARM 时。障碍通道是演示主线，不能因为新功能被推迟。
 * - 障碍熄火后 `obstacleHoldMs`（沿用 `CuePolicy.holdMs` 的 400 ms）内仍归障碍，
 *   防止 OFF 抖动时引导插进来抢占。
 * - 引导有 **TTL**：超过 `guideTtlMs` 没有新 cue 就判过期。引导线程被 GC 卡住或被杀时，
 *   宁可静音也不能让一个过期的方向一直响——"设备在乱指"比"不说话"危险得多。
 */
class CueArbiter(
    private val obstacleHoldMs: Long = 400L,
    private val guideTtlMs: Long = 250L
) {
    enum class Owner { NONE, OBSTACLE, GUIDE }

    var owner: Owner = Owner.NONE
        private set

    // 用 MIN_VALUE/4 而不是 MIN_VALUE：`now - MIN_VALUE` 会整型溢出变成负数，
    // 表现为"启动后所有引导都被判为过期"。这是 2026-11-01 在 SpaceAssessor 上踩过的坑。
    private var lastObstacleActiveMs = NEG_INF
    private var lastGuideMs = NEG_INF

    /** 分析线程每帧调用；active = 障碍 cue 当前是否在响 */
    fun onObstacle(active: Boolean, nowMs: Long) {
        if (active) {
            lastObstacleActiveMs = nowMs
            owner = Owner.OBSTACLE
        } else if (owner == Owner.OBSTACLE && nowMs - lastObstacleActiveMs >= obstacleHoldMs) {
            owner = Owner.NONE
        }
    }

    /**
     * @return 是否允许下发这条引导 cue。false = 让路（调用方不要 push）
     */
    fun allowGuide(cue: GuideCue?, nowMs: Long): Boolean {
        if (cue == null) return false
        if (nowMs - lastObstacleActiveMs < obstacleHoldMs) return false
        owner = Owner.GUIDE
        lastGuideMs = nowMs
        return true
    }

    /** 引导主动释放通道（解除武装 / 关闭）。不动障碍的历史计时 */
    fun releaseGuide() {
        if (owner == Owner.GUIDE) owner = Owner.NONE
    }

    /** 引导通路是否已经过期（需要强制熄火） */
    fun guideStale(nowMs: Long): Boolean =
        owner == Owner.GUIDE && nowMs - lastGuideMs > guideTtlMs

    fun reset() {
        owner = Owner.NONE
        lastObstacleActiveMs = NEG_INF
        lastGuideMs = NEG_INF
    }

    private companion object {
        val NEG_INF = Long.MIN_VALUE / 4
    }
}
