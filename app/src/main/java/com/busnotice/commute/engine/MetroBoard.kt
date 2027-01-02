package com.busnotice.commute.engine

/**
 * 地铁上车（列车驶离上车站）判定所用的两类证据，均为纯逻辑，在线判定与离线回放共用。
 *
 * - [MovedEvidence]：定位离开上车站。单个定位不足以成立，须有第二证据。
 * - [DepartModel] / [DepartTracker]：由历史乘车学到的基站序列判断列车是否已驶离上车站。
 */

/**
 * 定位离开上车站的证据。
 *
 * 地下的网络定位常出现单次大幅跳变（数公里外，随后又回到车站）。规则如下：
 * - 中心不在站内的定位，与上一个可信定位相比扣除双方精度后的隐含速度超过 [MAX_SPEED_MPS] 时视为跳变，直接丢弃；
 *   回到站内的定位只会推迟判定，不做此检验；
 * - 定位时刻相同的重复定位只计一次；
 * - 「离站」指距上车站超过 [AWAY_M]（扣除精度）；须连续两个离站定位、且间隔不少于 [CONFIRM_GAP_MS]，
 *   或离站期间另有服务基站离开上车站的证据（[confirmedAt] 的 cellAway），才成立；
 * - 中间出现定位中心位于站内的可信定位即重新计数；精度过低、无法判断是否离站的定位不影响计数。
 */
class MovedEvidence(private val station: Point) {
    private var last: Fix? = null
    /** 本轮连续离站的第一个可信定位 */
    var awayFirst: Fix? = null; private set
    private var awayLast: Fix? = null
    /** 被判为跳变而丢弃的定位数，供日志使用 */
    var rejected = 0; private set
    var lastRejected: Fix? = null; private set

    /** 喂入一个定位；返回 false 表示该定位被判为跳变或重复而未采纳。 */
    fun onFix(f: Fix): Boolean {
        if (f.accuracy > MAX_ACC_M) return false
        val p = last
        if (p != null && f.time <= p.time) return false
        val d = Dist.m(f, station)
        // 只对可能导致误判上车的定位（中心不在站内）做跳变检验；回到站内的定位只会推迟判定，一律采纳
        if (p != null && d > AWAY_M) {
            val dt = (f.time - p.time) / 1000.0
            val move = (Dist.m(p.lat, p.lng, f.lat, f.lng) - p.accuracy - f.accuracy).coerceAtLeast(0.0)
            if (move / dt > MAX_SPEED_MPS) { rejected++; lastRejected = f; return false }
        }
        last = f
        when {
            d - f.accuracy > AWAY_M -> { if (awayFirst == null) awayFirst = f; awayLast = f }
            // 定位中心仍在站内才算回到车站；精度过低、无法区分的定位不改变计数
            d <= AWAY_M -> { awayFirst = null; awayLast = null }
        }
        return true
    }

    /**
     * 离站证据成立时返回第一个离站定位的定位时刻，否则返回 null。
     * [cellAway]：服务基站已离开上车站（由调用方按已学到的基站判断），可替代第二个离站定位。
     */
    fun confirmedAt(cellAway: Boolean): Long? {
        val a = awayFirst ?: return null
        val b = awayLast ?: return null
        return if (b.time - a.time >= CONFIRM_GAP_MS || cellAway) a.time else null
    }

    /** 当前有离站定位但尚未得到第二证据 */
    val pending: Boolean get() = awayFirst != null

    companion object {
        const val AWAY_M = 500.0
        const val MAX_ACC_M = 1_000f
        const val MAX_SPEED_MPS = 35.0
        const val CONFIRM_GAP_MS = 20_000L
    }
}

/**
 * 上车站驶离判定的沿线模型：由历史乘车学到上车站（含进站通道与站台）范围内可见的基站集合 [station]，
 * 其余沿线基站组成 [line]（第 0 位代表整个上车站，[station] 中任一基站的观测都映射到第 0 位）。
 */
class DepartModel(val station: Set<Long>, val line: MetroLine) {
    fun isStation(enb: Long) = enb in station

    /**
     * 行程开始前的基站判断另接受的沿线基站：[line] 中紧随上车站、开出后约 5 分钟内的至多若干个基站
     * （见 [Tuning.MetroLearn.START_LINE_CELLS] 与 [Tuning.MetroLearn.START_LINE_WINDOW_MS]）。
     */
    fun startLineCells(): Set<Long> =
        (1 until line.size).take(Tuning.MetroLearn.START_LINE_CELLS)
            .filter { line.remMs[it] >= line.remMs[0] - Tuning.MetroLearn.START_LINE_WINDOW_MS }
            .map { line.order[it] }.toSet()

    companion object {
        /** 终点稳定性下限，与 E1 到站模型、沿线模型共用 [LearnRules.TERMINAL_SHARE_PCT] */
        const val TERMINAL_SHARE_PCT = LearnRules.TERMINAL_SHARE_PCT

        /** 上车站与第一段区间之间的典型间隔下限：小于此值时无法可靠区分站内与区间，不建立模型 */
        const val MIN_GAP_MS = 90_000L
        /** 只在剩余时间最长的若干基站内寻找上车站边界 */
        private const val HEAD = 8

        /**
         * 由历史乘车学习。rides：每趟按时间排列的 (基站号, 首次出现毫秒)。
         *
         * 1. 终点取出现最多的末位基站（与 [MetroLine.learn] 一致，经 [LearnRules.stableTerminal] 判定）；
         * 2. 每个基站取「首次出现 → 到达终点」剩余时间的中位数（至少 2 趟），按剩余时间从大到小排列；
         *    此处不区分每趟的起始基站，因此不受记录起点（进站时或上车后）不同的影响；
         * 3. 上车站基站在进站与候车期间出现，剩余时间包含候车，与第一段区间之间有明显间隔：
         *    在剩余时间最长的前 [HEAD] 个基站中取相邻间隔最大处为边界，间隔须不少于 [MIN_GAP_MS]。
         */
        fun learn(rides: List<List<Pair<Long, Long>>>): DepartModel? {
            val ok = rides.filter { it.size >= 3 }
            if (ok.size < MetroLine.MIN_RIDES) return null
            val term = LearnRules.stableTerminal(ok) ?: return null
            val rem = HashMap<Long, MutableList<Long>>()
            for (r in ok) {
                val tEnd = r.firstOrNull { it.first == term }?.second ?: continue
                for ((e, t) in r) if (t <= tEnd) rem.getOrPut(e) { ArrayList() } += tEnd - t
            }
            val med = rem.filterValues { it.size >= 2 }.mapValues { (_, v) -> v.sorted()[v.size / 2] }
                .toList().sortedByDescending { it.second }
            if (med.size < 3) return null
            val head = med.take(HEAD)
            var cut = -1; var gapMax = 0L
            for (i in 0 until head.size - 1) {
                val g = head[i].second - head[i + 1].second
                if (g > gapMax) { gapMax = g; cut = i }
            }
            if (cut < 0 || gapMax < MIN_GAP_MS) return null
            val station = med.take(cut + 1).map { it.first }.toSet()
            val rest = med.drop(cut + 1)
            if (rest.size < 2) return null
            val gaps = rest.zipWithNext { a, b -> a.second - b.second }.filter { it > 0 }.sorted()
            val gap = if (gaps.isEmpty()) 60_000L else gaps[gaps.size / 2]
            val rep = med.first().first
            val order = listOf(rep) + rest.map { it.first }
            val remMs = LongArray(order.size)
            remMs[0] = rest[0].second + gap
            rest.forEachIndexed { i, p -> remMs[i + 1] = p.second }
            return DepartModel(station, MetroLine(order, remMs, station.associateWith { 0 }))
        }
    }
}

/**
 * 站台候车期间按基站序列跟踪列车是否已驶离上车站（沿线 HMM，上车站整体为第 0 位）。
 *
 * - 进站后须先观测到上车站基站（[atOrigin]），否则视为从沿途其他车站进站，本判定不适用；
 * - 观测到上车站以外的沿线基站，且 HMM 最可能位置越过上车站、概率不低于 [P_DEPART] 时判定驶离；
 *   驶离时刻取本轮连续观测到站外沿线基站的第一个时刻（单次切换后又回到上车站基站的不计）；
 *   该基站不是第一段区间的基站时（中间缺少采样），按学到的区间行驶时间倒推，且不早于最后一次观测到上车站基站的时刻；
 * - [lastStationAt] 为最近一次观测到上车站基站的时刻，供调用方判断基站证据是否仍然新鲜。
 */
class DepartTracker(private val model: DepartModel, start: Long) {
    private val hmm = MetroHmm(model.line).also { it.predict(start) }
    var atOrigin = false; private set
    var lastStationAt = 0L; private set
    private var outSince = 0L
    private var outIdx = 1
    var departAt: Long? = null; private set

    fun observe(t: Long, enb: Long?, underground: Boolean) {
        if (departAt != null) return
        if (!underground || enb == null) { hmm.predict(t); return }
        val known = hmm.observe(t, enb)
        if (model.isStation(enb)) { atOrigin = true; lastStationAt = t; outSince = 0L; return }
        if (!known) return
        if (outSince == 0L) { outSince = t; outIdx = model.line.indexOf(enb) ?: 1 }
        if (atOrigin && hmm.map >= 1 && hmm.belief()[hmm.map] >= P_DEPART) {
            // 首个站外基站不是第一段区间的基站（采样间断或进程冻结）：按学到的区间行驶时间倒推驶离时刻，
            // 但不早于最后一次观测到上车站基站的时刻
            val r = model.line.remMs
            val back = if (outIdx > 1) (r[1] - r[outIdx]).coerceAtLeast(0L) else 0L
            departAt = maxOf(outSince - back, lastStationAt)
        }
    }

    companion object { const val P_DEPART = 0.6 }
}

/**
 * 一次进站后的上车证据汇总：定位离站（[MovedEvidence]）、基站序列驶离（[DepartTracker]）与进站后出现过的地下基站。
 * 进站时新建，在线判定（CommuteService）与离线回放（[MetroEngine]）共用。
 *
 * @param station 上车站坐标；为空时不使用定位证据
 * @param model 学到的上车站驶离模型；为空（冷启动或历史不足）时不使用基站序列，退回规则
 * @param seed 进站前最后一个定位，仅作为跳变判断的基准
 */
class BoardEvidence(station: Point?, model: DepartModel?, val stationAt: Long, seed: Fix? = null) {
    val moved: MovedEvidence? = station?.let { st -> MovedEvidence(st).also { m -> seed?.takeIf { it.time <= stationAt }?.let { m.onFix(it) } } }
    val depart: DepartTracker? = model?.let { DepartTracker(it, stationAt) }
    private val enbSeen = HashMap<Long, Long>()
    /** 第二证据来自基站（而非第二个离站定位），供日志使用 */
    var movedByCell = false; private set

    /** 喂入定位；返回 false 表示被判为跳变（或重复）而未采纳 */
    fun onFix(f: Fix): Boolean = moved?.onFix(f) ?: true

    fun onCell(t: Long, enb: Long?, underground: Boolean) {
        depart?.observe(t, enb, underground)
        if (underground && enb != null) enbSeen.putIfAbsent(enb, t)
    }

    /** 进站后见过上车站基站：基站序列判定适用 */
    val lineReady: Boolean get() = depart?.atOrigin == true

    /** 基站序列判定的驶离时刻；不适用或尚未驶离时为 null */
    fun lineDepartAt(): Long? = depart?.takeIf { it.atOrigin }?.departAt

    /** 最近 [STATION_FRESH_MS] 内仍观测到上车站基站：其余规则一律不采用 */
    fun stationFresh(now: Long): Boolean = depart?.let { it.atOrigin && now - it.lastStationAt < STATION_FRESH_MS } == true

    /**
     * 定位离站证据成立时返回第一个离站定位的时刻。第二证据为相隔不少于 20 秒的第二个离站定位，
     * 或基站已离开上车站：学到上车站基站时为「已有一段时间未观测到上车站基站」，否则为离站定位之后出现了进站后未见过的地下基站。
     */
    fun movedAt(): Long? {
        val m = moved ?: return null
        val first = m.awayFirst?.takeIf { it.time > stationAt } ?: return null
        val cellAway = lineReady || enbSeen.values.any { it > first.time }
        val at = m.confirmedAt(cellAway) ?: return null
        movedByCell = cellAway && m.confirmedAt(false) == null
        return at
    }

    companion object {
        /** 最近此时长内仍观测到上车站基站时，视为仍在站内 */
        const val STATION_FRESH_MS = 60_000L
    }
}
