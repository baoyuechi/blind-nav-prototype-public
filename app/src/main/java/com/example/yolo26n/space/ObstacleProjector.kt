package com.example.yolo26n.space

import com.example.yolo26n.Detection
import kotlin.math.abs

/**
 * 这个类正常离地有多高（米）。**不是**类别白名单，是物理属性：底边能不能当接地线用。
 *
 * 为什么非要有这个：地面反投影默认「框底边 = 物体与地面的接触点」。
 * 人、车、路缘石成立；但护栏的底横杆离地 0.4–0.6 m，底边射线会继续往下打到更远的地面，
 * 于是算出来的距离**系统性偏远**——1.5 m 的护栏会被报成 2.3 m。
 * 这是"把危险说远"的错，方向最危险，所以对这类物体要额外给一个保守下界。
 *
 * 用**逐类的高度值**而不是统一的 0.9 m：统一值等于假设"所有东西底边都悬空 0.9 m"，
 * 真机实测下来把 4.1 m 外的椅子也判成 STOP，直接变成报警疲劳机器（2026-11-01）。
 * 物理上正确的做法是每类给一个典型离地高度，只有它自己那个值才对得上。
 */
private data class ClassInfo(val label: String, val liftM: Float)

/**
 * 检测结果 → 米制候选。这一层只做单位换算和几何，不做任何判决。
 *
 * 设计上有一个刻意的取舍：**类别只影响措辞，不影响判决**。
 * 原因见 README 7 节——四次语义方案失败后已经确认，分类器在护栏/台阶上不可信；
 * 但它对"那里有个东西"的召回是好的（26s 在同场景 A/B 里从没空帧）。
 * 所以把"存在性"交给检测器，把"语义"交给几何。
 */
object ObstacleProjector {

    /**
     * 检测结果 → 米制候选。**返回值与入参一一对应**（投影不出来的位置是 null），
     * 这样调用方能把距离回填到对应的框上做叠加显示，不会因排序而错位。
     */
    fun project(
        detections: List<Detection>,
        frameWidth: Int,
        frameHeight: Int,
        cam: CameraModel
    ): List<SpaceCandidate?> {
        val out = ArrayList<SpaceCandidate?>(detections.size)
        for (d in detections) {
            val left = d.x1 * frameWidth
            val right = d.x2 * frameWidth
            val bottom = d.y2 * frameHeight

            val ground = GroundProjection.projectBox(left, d.y1 * frameHeight, right, bottom, cam)
            // 丢掉两类无意义的投影：贴地（<5 cm，多半是框自己压到画面底边）
            // 和超远（>12 m，靠近地平线时距离会指数发散，真机实测出现过 29.6 m）
            if (ground == null || ground.distanceM <= 0.05f || ground.distanceM > MAX_RANGE_M) {
                out.add(null)
                continue
            }

            val info = infoOf(d.cls)
            val topHeight = GroundProjection.heightAboveGround(d.y1 * frameHeight, ground.distanceM, cam)

            // 保守下界：假设底边悬空 info.liftM 米。悬空越高 → 近端越近。
            // 系数 (h−L)/h 来自 s ∝ (h−y)：同一个像素行，物体越高，真实距离越近。
            val safeDist = if (info.liftM > 0f) {
                val k = ((cam.mountHeightM - info.liftM) / cam.mountHeightM).coerceIn(0.05f, 1f)
                ground.distanceM * k
            } else {
                ground.distanceM
            }

            out.add(
                SpaceCandidate(
                    label = info.label,
                    distanceM = ground.distanceM,
                    lateralM = ground.lateralM,
                    topHeightM = topHeight,
                    score = d.score,
                    safeDistanceM = safeDist,
                    cls = d.cls
                )
            )
        }
        return out
    }

    /** 丢掉投影失败的项，给 [SpaceAssessor] 用（它只需要能用的那些） */
    fun compact(projected: List<SpaceCandidate?>): List<SpaceCandidate> =
        projected.filterNotNull().sortedBy { it.safeDistanceM }

    /**
     * 有效距离上限。超过这个距离的框不参与判决——不是为了省算力，是因为
     * 靠近地平线时 `s = h/K` 对像素位置极度敏感，框底边差 2 px 就能算出 30 m，
     * 这种数字既不能播报也会污染统计。12 m 已经远超本项目任何阈值。
     */
    private const val MAX_RANGE_M = 12f

    /**
     * COCO 类 → (中文称呼, 底边典型离地高度)。
     *
     * 离地高度是这个物体的**物理属性**，不是可信度打分：
     * 长椅底边在 0.45 m（座面下的横档），桌子底边在 0.7 m（桌沿），
     * 人和车是真的踩在地上，所以是 0。
     *
     * 表里没有的类给 0.6 m——既不是 0（会把护栏算准、但它其实是悬空的），
     * 也不是 0.9（那是"所有东西都当栏杆"，实测会过度报警）。
     * 称呼只是措辞，写错了不影响判决。
     */
    private fun infoOf(cls: Int): ClassInfo = when (cls) {
        0 -> ClassInfo("有人", 0f)
        1 -> ClassInfo("自行车", 0f)
        2 -> ClassInfo("汽车", 0f)
        3 -> ClassInfo("摩托车", 0f)
        5, 7 -> ClassInfo("大型车辆", 0f)
        11 -> ClassInfo("停车标志杆", 0f)
        13 -> ClassInfo("长椅", 0.45f)
        15, 16, 17, 18, 19 -> ClassInfo("动物", 0f)
        27 -> ClassInfo("行李", 0f)
        28 -> ClassInfo("行李箱", 0f)
        56 -> ClassInfo("椅子", 0.45f)
        57 -> ClassInfo("沙发", 0.35f)
        58 -> ClassInfo("花盆", 0f)
        59 -> ClassInfo("床", 0.35f)
        60 -> ClassInfo("桌子", 0.70f)
        else -> ClassInfo("障碍物", 0.60f)
    }

    /**
     * 给日志用的一行摘要：`s距离/x横向/t顶边高度`。
     *
     * 特意带上 t：它是**唯一能用常识校验的量**——站立的人 t 应该在 1.6–1.75 m，
     * 门框 t 约 2.0 m。如果一个人算出来 t=3 m，说明 h（挂载高度）或俯仰角错了，
     * 而这时距离也一定错。这比"距离看起来像不像"可靠得多，因为人脑对米数的直觉
     * 在 74° 广角下极不准（真机实测时我自己判错过 2 倍）。
     */
    fun summarize(projected: List<SpaceCandidate?>): String =
        compact(projected).take(3).joinToString(" ") {
            String.format(java.util.Locale.US, "s%.1f/x%.1f/t%.1f", it.distanceM, it.lateralM, it.topHeightM)
        }

    /**
     * 叠加到框上的一行短文本。
     *
     * 底边悬空的物体给**区间**（`1.4-2.5m`）而不是单值：接地投影给出的是上界，
     * 减去悬空量给出的是下界，真实距离几乎一定在两者之间。
     * 真机实测（2026-11-01）里，桌面上的笔记本按接地算 2.5 m、实际约 1.1 m——
     * 只显示 2.5 m 会让人以为整条链路错了，显示区间才看得出"误差来自悬空，不是公式"。
     */
    fun overlayText(c: SpaceCandidate?): String {
        if (c == null) return ""
        val side = String.format(java.util.Locale.US, "%s%.1f", if (c.lateralM < 0f) "L" else "R", abs(c.lateralM))
        return if (c.safeDistanceM < c.distanceM * 0.95f) {
            String.format(java.util.Locale.US, "%.1f-%.1fm %s", c.safeDistanceM, c.distanceM, side)
        } else {
            String.format(java.util.Locale.US, "%.1fm %s", c.distanceM, side)
        }
    }

    /** 横向偏移的绝对值是否在路径内——UI 上色、日志判断都用它 */
    fun inPath(c: SpaceCandidate, halfWidthM: Float = 0.4f): Boolean = abs(c.lateralM) <= halfWidthM
}
