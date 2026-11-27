package com.example.yolo26n.space

/**
 * 严重度。三档的设计目的不是"分级好看"，而是对应三种**截然不同的用户动作**：
 * - [STOP]：立刻停步。必须能打断正在播报的其他内容。
 * - [CAUTION]：放慢、举杖探一下。可以等当前播报说完。
 * - [INFO]：知道就行，不改变动作（例如左手边有扶手）。**不震动**。
 */
enum class Severity(val rank: Int) {
    INFO(1), CAUTION(2), STOP(3)
}

/**
 * 一个已经完成反投影的候选障碍物——注意它**不含类别语义**。
 *
 * 这是绕开"类别表缺词"那四次失败的关键：判决只看几何（多远、偏多少、多高），
 * 所以分类器把护栏判成 `bench 0.24` 也不影响结论，甚至完全不认识也没关系。
 * [label] 只用来组织播报措辞，不参与判决。
 */
data class SpaceCandidate(
    /** 播报用的中文名词。可以是"障碍物"这种兜底词，不要求对应真实类别 */
    val label: String,
    /** 到该物体竖直面的水平距离（米），按"底边接地"算出来的估计值，用于播报 */
    val distanceM: Float,
    /** 横向偏移（米），右正左负 */
    val lateralM: Float,
    /** 顶边离地高度（米）。决定了它是"挡路的东西"还是"脚下的边" */
    val topHeightM: Float,
    /** 检测置信度，仅用于同档位排序，不参与阈值判决 */
    val score: Float = 1f,
    /**
     * 同 [distanceM] 的**保守下界**（米）。对底边可能悬空的物体（护栏、长椅靠背），
     * 真实距离可能比 [distanceM] 近得多，这里给的是"至少这么近"。
     * STOP 判决只用它——把危险说远是最糟的错法。
     * 默认等于 [distanceM]（接地物体不需要修正）。
     */
    val safeDistanceM: Float = distanceM,
    /**
     * 原始检测类别 ID（COCO）。**只给需要区分类别的少数判据用**（如 [LaneWitness] 只认车辆），
     * 主判决 [SpaceAssessor] 依然完全不看它——类别在护栏/台阶上不可信这条结论没有变。
     * -1 = 未知/非检测来源。
     */
    val cls: Int = -1
)

/** 一次判决的完整依据，用于日志与 EXIF 回溯——出问题时要能解释"为什么报了/为什么没报" */
data class Assessment(
    val severity: Severity,
    val candidate: SpaceCandidate,
    val reason: String
)

/** 一条要播报的话。震动模式由 severity 决定，不在这里表达 */
data class Announcement(
    val severity: Severity,
    val text: String,
    val reason: String,
    val atMs: Long
)

/**
 * 空间判决：把「一堆带米制坐标的候选」收敛成「最多一句话」。
 *
 * 这个类同时承担两个职责，它们必须放在一起才不会互相甩锅：
 * 1. **判**：在不在我的路上、值不值得停（几何阈值）
 * 2. **不说**：什么时候必须闭嘴（沉默策略）
 *
 * 第 2 点的优先级不低于第 1 点。README 9.7 已写明两条与常规 CV 相反的验收原则：
 * 漏报是安全事故，但**报警疲劳会直接导致弃用**——一个每两秒说一句"前方有障碍物"的
 * 设备，视障用户一天之内就会关掉它。所以"该沉默时沉默"和"该报时报"是同一件事的两面。
 *
 * 纯 Kotlin、无 Android 依赖、无时钟读取（时间由调用方传入）——这样判决逻辑可以
 * 在 JVM 上跑单测，不需要真机。
 */
class SpaceAssessor(
    /** 该距离内且落在路径上 → STOP。步行 1.2 m/s，2 m 约 1.7 s 反应时间 */
    private val stopDistanceM: Float = 2.0f,
    /** 2–3.5 m → CAUTION（3.5 m 之外的距离不确定度已超过 20 cm，报了也没用） */
    private val cautionDistanceM: Float = 3.5f,
    /** 路径半宽：肩宽约 0.45 m，取 0.4 m 允许一点贴边通过 */
    private val pathHalfWidthM: Float = 0.4f,
    /** 路径外侧但仍算"身边的东西"（扶手、墙）的横向范围 */
    private val nearLateralM: Float = 1.5f,
    /**
     * 顶边低于此高度不算障碍：地面纹理、斑马线、阴影都在这一档。
     * 取 0.08 m 而不是更高——标准路缘石只有 0.12–0.15 m，而路缘石恰恰是必须报的
     * （踏空/绊倒），阈值一旦压到 0.15 就会把它一起滤掉。
     */
    private val minTopHeightM: Float = 0.08f,
    /** 两次播报之间的最小间隔，防止 TTS 叠成机关枪 */
    private val utteranceGapMs: Long = 3_000L,
    /**
     * 持续存在的 STOP 每隔这么久提醒一次。
     *
     * 为什么需要它：如果对静止障碍只说一次，用户可能没听清、或走神继续往前撞。
     * 8 s 是经验值——短于此会变成噪音，长于此又失去了"你还在往它身上走"的提醒作用。
     */
    private val stopReminderMs: Long = 8_000L
) {

    /**
     * 演示用的两个计数，单位都是**一次决定**（不是一帧检测）。
     *
     * 为什么用"决定"当单位：每秒最多只可能说一句话，所以"这一秒有没有判决"与
     * "这一秒说没说"是同一个量纲。两个数直接可比：
     *
     *     判决 60 · 播报 3   →  它有机会说了 60 次，只说了 3 次
     *
     * 如果按"候选条目"累加，帧率一变数字就失真（自适应帧率下每秒帧数本身在变），
     * 那个数在展台上经不起追问。
     */
    private var decisions = 0
    private var announced = 0

    /** 有过判决但选择沉默的次数（去重/间隔/提醒策略压下来的） */
    val silencedCount: Int get() = decisions - announced
    val announcedCount: Int get() = announced
    val decisionCount: Int get() = decisions

    /**
     * 只清计数，不动判决状态。
     *
     * 与 [reset] 分开是必需的：换镜头、切模型都会调 reset，而那些操作在演示中
     * 恰恰是"换一段再演"，不该把观众的对照数字擦掉。
     */
    fun resetStats() {
        decisions = 0
        announced = 0
    }

    private var lastSpokeAtMs: Long? = null
    private var lastKey: String? = null
    private var lastSeverity: Severity? = null

    /**
     * 当前"还在视野里"的危险身份 → 失效时刻。
     *
     * 为什么不能只记"上一条播报的是谁"：真机实测发现，画面里左右各有一个杂物时，
     * "最严重者"会在两帧之间来回跳（同为 INFO、距离只差几厘米），身份一抖就被判成
     * "新危险"，于是每 3 s 播一句、来回换边，说了 40 秒。这就是典型的报警疲劳。
     *
     * 所以身份判断改成集合语义：只要某个危险**持续在场**，它就一直是"旧"的；
     * 只有它消失超过 [ACTIVE_TTL_MS] 再出现，才算新危险。
     */
    private val activeUntil = HashMap<String, Long>()

    /** 视野里的危险身份保留这么久不清理；比分析帧周期（170 ms）大得多，避免抖动 */
    private val activeTtlMs: Long = 1_500L

    /** 摄像头重建 / 切换模型 / 退出黑屏后调用，避免沿用上一条状态 */
    fun reset() {
        // 用 null 而不是 Long.MIN_VALUE：`nowMs - Long.MIN_VALUE` 会整型溢出变成负数，
        // 结果是"reset 之后所有播报都被节流挡住"——一个极其难查的静默失效。
        lastSpokeAtMs = null
        lastKey = null
        lastSeverity = null
        activeUntil.clear()
    }

    /**
     * 判决 + 决定说不说。
     *
     * @param precise 距离是否可信。false 时**不播报米数**——抖动大（挂脖走路 ±5° → 2 m 处
     *   ±38 cm）或物体底边悬空时，报一个精确数字是假精确，比不报更坏。
     *   注意它只影响措辞，不影响是否报警：STOP 该报还是要报。
     * @return null 表示本帧保持沉默（可能因为没危险，也可能因为有危险但不该重复说）
     */
    fun assess(
        candidates: List<SpaceCandidate>,
        nowMs: Long,
        precise: Boolean = true
    ): Announcement? {
        // 过期的"在场"记录先清掉：消失了才可能在下次出现时重新算新危险
        activeUntil.entries.removeAll { it.value < nowMs }

        val all = candidates.mapNotNull { classify(it) }
        val best = mostSevere(all)

        // 危险消失：清状态，但**不播报**。播一句"现在安全了"是纯噪音，
        // 而且会把下一句真正重要的播报挤掉。
        if (best == null) {
            lastKey = null
            lastSeverity = null
            return null
        }

        val key = keyOf(best)
        // 必须在刷新"在场"之前算 isNew，否则它永远是旧的
        val isNew = !activeUntil.containsKey(key)
        val escalated = lastSeverity != null && best.severity.rank > lastSeverity!!.rank
        val sinceLastSpoke = lastSpokeAtMs?.let { nowMs - it } ?: Long.MAX_VALUE
        val reminder = key == lastKey && !escalated &&
            best.severity == Severity.STOP && sinceLastSpoke >= stopReminderMs

        // 本帧所有可见危险都刷新在场时间——包括没被选中播报的那些，
        // 这样左右交替时两个身份都算"旧"，不会被反复当成新危险
        all.forEach { activeUntil[keyOf(it)] = nowMs + activeTtlMs }

        // 到这里说明"有一个值得说的危险"——这就是一次决定
        decisions++
        if (!isNew && !escalated && !reminder) return null
        // 不同危险之间也要留间隔（档位升级除外，那是"漏报=事故"的例外）
        if (!escalated && sinceLastSpoke < utteranceGapMs) return null

        lastSpokeAtMs = nowMs
        lastKey = key
        lastSeverity = best.severity
        announced++
        return Announcement(best.severity, textOf(best, precise), best.reason, nowMs)
    }

    /** 只判不说，给屏幕叠加和日志用 */
    fun pickMostSevere(candidates: List<SpaceCandidate>): Assessment? =
        mostSevere(candidates.mapNotNull { classify(it) })

    /** 同档位取最近；STOP 永远优先于 CAUTION，与距离无关 */
    private fun mostSevere(assessed: List<Assessment>): Assessment? =
        assessed.maxWithOrNull(
            compareBy<Assessment> { it.severity.rank }.thenBy { -it.candidate.distanceM }
        )

    /** 几何判决本体：三个量、四个分支，没有类别参与 */
    private fun classify(c: SpaceCandidate): Assessment? {
        if (c.topHeightM < minTopHeightM) return null
        if (c.distanceM <= 0f) return null

        val absX = kotlin.math.abs(c.lateralM)
        val inPath = absX <= pathHalfWidthM

        return when {
            // STOP 用保守下界：护栏的底横杆悬空会让接地距离偏远一倍，这一条兜住它
            inPath && c.safeDistanceM <= stopDistanceM -> Assessment(
                Severity.STOP, c,
                "路径内 安全距 ${fmt(c.safeDistanceM)}m（接地估 ${fmt(c.distanceM)}m）/ ${fmt(c.lateralM)}m"
            )
            inPath && c.distanceM <= cautionDistanceM -> Assessment(
                Severity.CAUTION, c,
                "路径内较远 ${fmt(c.distanceM)}m"
            )
            // 贴着路径外侧、且很近：不是障碍，但值得知道（扶手、门框、停着的车）
            !inPath && absX <= nearLateralM && c.safeDistanceM <= stopDistanceM -> Assessment(
                Severity.INFO, c,
                "路径外 ${fmt(absX)}m / ${fmt(c.distanceM)}m"
            )
            else -> null
        }
    }

    /**
     * 危险的"身份"。只用**档位 + 左右**，不含距离。
     *
     * 曾经把距离按 0.5 m 分箱也算进身份，想法是"靠近了要提醒一次"。真机结果是：
     * 一个静止的物体在 5 m 外就会每 3 s 被播报一次，因为框微抖着不停跨箱。
     * 距离变化应该体现在档位变化上（CAUTION→STOP 就已经会打断节流了）。
     */
    private fun keyOf(a: Assessment): String {
        val side = when {
            a.candidate.lateralM < -pathHalfWidthM -> "L"
            a.candidate.lateralM > pathHalfWidthM -> "R"
            else -> "C"
        }
        return "${a.severity.name}|$side"
    }

    /**
     * 播报文案。按 README 9.7 的规则：2 m 内报数字（此时误差 <15 cm，值得说），
     * 更远只报档位（误差已超过 20 cm，报"1.7 米"是假精确）。
     * 句首两个字决定用户停不停，所以**档位词必须放在最前面**。
     *
     * 两种情况下不给数字，直接说"正前方"：
     * 1. `precise=false`（IMU 抖动大 / 冷启动未收敛）
     * 2. 物体底边悬空（接地距离只是上界，真实距离可能只有一半）
     *
     * 真机教训：曾经对悬空物体播「停，前方不到 4.1 米」，而保守下界其实是 1.4 m。
     * 对一个要靠这句话决定停不停的人来说，这个数字既无用又误导——不如只说"正前方"。
     */
    private fun textOf(a: Assessment, precise: Boolean): String {
        val c = a.candidate
        val lifted = c.safeDistanceM < c.distanceM * 0.95f
        val giveNumber = precise && !lifted
        return when (a.severity) {
            Severity.STOP -> if (giveNumber) {
                "停，前方 ${fmt(c.distanceM)} 米${sideWord(c.lateralM)}${c.label}"
            } else {
                "停，正前方${c.label}"
            }
            Severity.CAUTION -> "注意，前方三米内${sideWord(c.lateralM)}${c.label}"
            Severity.INFO -> "${sideWord(c.lateralM).ifEmpty { "旁边" }}有${c.label}"
        }
    }

    private fun sideWord(x: Float): String = when {
        x < -pathHalfWidthM -> "左侧"
        x > pathHalfWidthM -> "右侧"
        else -> ""
    }

    private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)
}
