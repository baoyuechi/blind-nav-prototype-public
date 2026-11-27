package com.example.yolo26n.capture

import android.os.SystemClock
import android.util.Log
import com.example.yolo26n.FrameResult
import com.example.yolo26n.ImuPitch
import com.example.yolo26n.Speaker
import com.example.yolo26n.audio.CueLevel
import com.example.yolo26n.audio.CueSink
import com.example.yolo26n.audio.SpatialFocus
import com.example.yolo26n.space.CameraModel
import com.example.yolo26n.space.CrowdWitness
import com.example.yolo26n.space.LaneWitness
import com.example.yolo26n.space.ObstacleProjector
import com.example.yolo26n.space.SpaceAssessor
import com.example.yolo26n.space.SpaceCandidate
import java.util.Locale

/**
 * 空间判决入口：检测框 → 米制候选 → 判决 → 播报。
 *
 * 从 `MainActivity.runSpacePipeline()` 原样搬出，唯一改动是**内参不再自己算**——
 * 现在由帧源放进 [Frame.intrinsics] 里。这样 ARCore 帧也能走同一条判决链路：
 * 它的内参来自 `frame.camera.imageIntrinsics`，而 CameraX 的来自焦距+传感器尺寸，
 * 上游不同，下游一致。
 *
 * 判决器有状态（播报节流），必须跨帧复用；重建相机时 [reset]。
 */
class SpaceRunner(
    private val imu: ImuPitch,
    private val speaker: Speaker,
    /** 镜头光心离地高度（米）。可用 `--ef height 1.42` 覆盖，挂脖实测 1.25–1.45 */
    @Volatile
    var mountHeightM: Float = 1.35f,
    /**
     * 空间提示通道。null 表示未启用——所有调用都变 no-op，不影响语音/震动/叠加层。
     * 默认值让所有既有调用点不用改。
     */
    private val audio: CueSink? = null
) {

    private val assessor = SpaceAssessor()

    /**
     * 车道侵入判决。**只出日志与状态行，暂不接入发声通路**——
     * 判据本身（[LaneWitness]）还没在真实车流上验证过，先确认它的假阳性率，
     * 再决定是否给它声音。直接接语音会让「人行道边上有车流」变成报警疲劳。
     */
    private val laneWitness = LaneWitness()

    /**
     * 人流见证：用「别人在哪儿走」反推此刻能走的路在哪儿。
     * 与 [laneWitness] 同样的策略——**只出日志与状态行，不接发声**。
     */
    private val crowdWitness = CrowdWitness()

    /** 车道侵入状态行，给 HUD 用；null = 不在车道上 */
    @Volatile
    var laneState: String? = null
        private set

    /** 人流参考状态行；null = 没有可用的人流参考（人太少 / 不成带 / 冷却中） */
    @Volatile
    var crowdState: String? = null
        private set

    /**
     * 演示计数行。单位是"一次决定"：每秒最多一句话，所以两个数同量纲、可直接比。
     * 展台上的用法：走完一段念一次，观众自己听差值。
     */
    val statLine: String
        get() = "判决 ${assessor.decisionCount} · 播报 ${assessor.announcedCount}"

    /** 只清计数，不动判决状态（换镜头/切模型不该擦掉观众的对照数字） */
    fun resetStats() = assessor.resetStats()

    /** 最近一次判决的摘要，挂在屏幕统计面板最后一行 */
    @Volatile
    var lastVerdict: String = "—"
        private set

    /** 空间层日志节流：判决本身每次命中都打，状态行 1 s 一条 */
    private var lastSpaceLogAt = 0L

    fun reset() {
        assessor.reset()
        laneWitness.reset()
        crowdWitness.reset()
        laneState = null
        crowdState = null
        lastVerdict = "—"
    }

    /**
     * @return 与 detections 等长的距离文本，供叠加层显示
     */
    fun run(result: FrameResult, frame: Frame): List<String> {
        // 拿不到内参就没有米制距离。这时给空串（叠加层显示 `—`），不给假数字。
        val intrinsics = frame.intrinsics
        if (intrinsics == null) {
            // 必须显式熄火：否则空间提示会一直响着上一帧的方向，
            // 看起来像"设备在乱指"，是最坏的一种失效。
            audio?.onFocus(null)
            return List(result.detections.size) { "" }
        }

        val cam = CameraModel(
            intrinsics = intrinsics,
            mountHeightM = mountHeightM,
            pitchDeg = imu.pitchDeg
        )
        val projected: List<SpaceCandidate?> = ObstacleProjector.project(
            result.detections, frame.bitmap.width, frame.bitmap.height, cam
        )
        val nowMs = SystemClock.elapsedRealtime()
        val stable = imu.isStable()
        val compact = ObstacleProjector.compact(projected)   // 原来算了两遍，提到变量

        // 车道侵入：判的是「用户自己站在哪」，不是「前方有什么」。
        // 它与 assessor 并行、互不干扰，也不影响 spatial 提示。
        val laneHit = laneWitness.update(compact, nowMs)
        laneState = laneHit?.let {
            String.format(Locale.US, "车道内 s%.1f x%+.1f", it.distanceM, it.lateralM)
        }
        if (laneHit != null && laneHit.speak) {
            Log.i(
                TAG,
                "车道侵入 ${laneWitness.textOf(laneHit)} | 持续 ${nowMs - laneHit.sinceMs}ms" +
                    " | s=${String.format(Locale.US, "%.1f", laneHit.distanceM)}" +
                    " x=${String.format(Locale.US, "%+.1f", laneHit.lateralM)}"
            )
        }

        // 人流：与车道判据同一形态。注意密度即使不成带也会更新——
        // 将来要做的「人群里别每两秒喊一句前方有人」依赖它。
        val flow = crowdWitness.update(compact, nowMs)
        crowdState = flow?.let {
            String.format(
                Locale.US, "人流 %s 中心%+.1f 我%+.1f n=%d",
                it.density.name, it.centerM, it.offsetM, it.count
            )
        } ?: crowdWitness.density.takeIf { it != CrowdWitness.Density.SPARSE }?.let {
            String.format(Locale.US, "人流 %s（不成带）", it.name)
        }
        if (flow != null && flow.speak) {
            Log.i(
                TAG,
                "人流偏出 ${crowdWitness.textOf(flow)} | 带中心" +
                    String.format(Locale.US, "%+.1f", flow.centerM) +
                    " 半宽${String.format(Locale.US, "%.2f", flow.halfWidthM)}" +
                    " n=${flow.count} 密度=${flow.density}"
            )
        }

        // precise 只在 IMU 稳得住时给 true：抖动大时米数不可信，但该报还是要报
        val ann = assessor.assess(compact, nowMs, stable)

        // 空间提示：**不看 ann**。语音沉默不等于听觉沉默——assess() 返回 null
        // 有三种原因（没危险 / 已经说过 / 节流窗口内），后两种必须继续 tick。
        // 所以这里只看"最重要的那个危险"，它与 ann 用的是同一个 candidate。
        val best = assessor.pickMostSevere(compact)
        audio?.onFocus(
            best?.let { a ->
                SpatialFocus(
                    level = a.severity.toCueLevel(),
                    distanceM = a.candidate.distanceM,
                    safeDistanceM = a.candidate.safeDistanceM,
                    lateralM = a.candidate.lateralM,
                    topHeightM = a.candidate.topHeightM,
                    mountHeightM = mountHeightM,
                    precise = stable,
                    atMs = nowMs
                )
            }
        )

        if (ann != null) {
            // 判决命中：这条是产品真正「说出口」的东西，必须能事后逐条复查
            Log.i(TAG, "播报 [${ann.severity}] ${ann.text} | 依据: ${ann.reason}")
            lastVerdict = ann.text
            speaker.announce(ann)
        }

        if (nowMs - lastSpaceLogAt >= 1_000) {
            lastSpaceLogAt = nowMs
            Log.i(
                TAG,
                "space ${imu.describe()} div=${String.format(Locale.US, "%.1f", imu.divergenceDeg())}°" +
                    " stable=$stable | n=${compact.size}" +
                    " | ${ObstacleProjector.summarize(projected)}"
            )
            if (ann == null) lastVerdict = "—"
        }
        return projected.map { ObstacleProjector.overlayText(it) }
    }

    /** 判决层的 Severity 映射到音频层的 CueLevel（:audio 不能反向依赖 :app，所以只能这样转） */
    private fun com.example.yolo26n.space.Severity.toCueLevel(): CueLevel = when (this) {
        com.example.yolo26n.space.Severity.STOP -> CueLevel.STOP
        com.example.yolo26n.space.Severity.CAUTION -> CueLevel.CAUTION
        com.example.yolo26n.space.Severity.INFO -> CueLevel.INFO
    }

    private companion object {
        const val TAG = "Yolo26"
    }
}
