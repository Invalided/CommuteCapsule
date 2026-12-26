package com.busnotice.commute.engine

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * 行程参考答案：只取原始信号，独立于任何判定逻辑。App 内的行程回放与离线打分工具共用此实现。
 *
 *   进站     = 连续地下区号时段的开始
 *   列车开出 = 地下沿线基站首次离开起点站基站集合（无基站序列时，按首个远离起点站 2 公里的定位倒推）
 *   到站     = 首次出现终点站基站
 *   出站     = 地下时段后首个地面区号；其次为出站口 500 米内的定位；再次为出站刷卡
 *   公交上车 = 连续两条 GPS 车速不低于 4 m/s
 *   到达地点 = 首个进入目标点 300 米内的定位
 */
data class TruthLeg(val metro: Boolean, val board: Point?, val alight: Point?)

data class TruthCfg(
    val key: String,
    val name: String,
    val fromHour: Int,
    val toHour: Int,
    val legs: List<TruthLeg>,
    val isMetroTac: (Int) -> Boolean,
    /** 本线地下基站（eNB）；为 null 时不按基站推断开出与到站 */
    val lineEnbs: Set<Int>? = null,
    val originEnbs: Set<Int> = emptySet(),
    val termEnbs: List<Int> = emptyList(),
    val arrivePoint: Point? = null,
    val zone: ZoneId = ZoneId.systemDefault(),
)

/** 由历次乘车的地下基站序列学到的本线基站、起点站与终点站基站 */
data class LineRef(val lineEnbs: Set<Int>, val originEnbs: Set<Int>, val termEnbs: List<Int>)

class Truth(val v: MutableMap<String, Long?> = HashMap(), val src: MutableMap<String, String> = HashMap())

object TripTruth {
    private const val MIN = 60_000L

    private fun JSONObject.t() = getLong("t")

    private fun nrTac(r: JSONObject): Int? {
        val cs = r.optJSONArray("cells") ?: return null
        for (i in 0 until cs.length()) {
            val c = cs.getJSONObject(i)
            if (c.optString("type") == "nr") return if (c.has("tac")) c.getInt("tac") else null
        }
        return null
    }

    private fun lteEnb(r: JSONObject): Int? {
        val cs = r.optJSONArray("cells") ?: return null
        for (i in 0 until cs.length()) {
            val c = cs.getJSONObject(i)
            if (c.optString("type") == "lte") { val id = c.optLong("id", 0); return if (id in 1..0x0FFFFFFF) (id shr 8).toInt() else null }
        }
        return null
    }

    /** 连续地下时段：[开始, 最后一个地下样本, 之后首个地面样本或 -1] */
    private fun metroRuns(rows: List<JSONObject>, isMetro: (Int) -> Boolean): List<LongArray> {
        val runs = ArrayList<LongArray>(); var cur: LongArray? = null; val none = -1L
        for (r in rows) {
            if (r.optString("k") != "cell") continue
            val tac = nrTac(r) ?: continue
            val t = r.t()
            if (isMetro(tac)) {
                val c = cur
                if (c != null && c[2] == none && t - c[1] <= 12 * MIN) c[1] = t
                else if (c != null && c[2] != none && t - c[2] <= MIN) { c[1] = t; c[2] = none }
                else { if (c != null) runs += c; cur = longArrayOf(t, t, none) }
            } else cur?.let { if (it[2] == none) it[2] = t }
        }
        cur?.let { runs += it }
        val m = ArrayList<LongArray>()
        for (r in runs) {
            val last = m.lastOrNull()
            if (last != null && r[0] - (if (last[2] != none) last[2] else last[1]) < 4 * MIN) { last[1] = r[1]; last[2] = r[2] } else m += r
        }
        return m.filter { it[1] - it[0] >= 5 * MIN }
    }

    private fun sustainedSpeed(fx: List<JSONObject>, after: Long, before: Long?, v: Double = 4.0): Long? {
        val g = fx.filter { it.optString("p") == "gps" && it.t() > after && (before == null || it.t() < before) && it.has("spd") && !it.isNull("spd") }
        for (i in 0 until g.size - 1) {
            val a = g[i]; val b = g[i + 1]
            if (a.getDouble("spd") >= v && b.getDouble("spd") >= v && b.t() - a.t() <= 2 * MIN) return a.optLong("ft", a.t())
        }
        return null
    }

    private fun firstNear(fx: List<JSONObject>, pt: Point, after: Long, rad: Double, before: Long? = null, acc: Double = 100.0): Long? =
        fx.firstOrNull { it.t() > after && (before == null || it.t() < before) && it.optDouble("acc", 9999.0) <= acc &&
            Dist.m(it.getDouble("lat"), it.getDouble("lng"), pt.lat, pt.lng) <= rad }?.let { it.optLong("ft", it.t()) }

    private fun firstAway(fx: List<JSONObject>, pt: Point, after: Long, before: Long, gap: Double = 2000.0): Long? {
        for (r in fx) {
            val ft = r.optLong("ft", r.t()); val acc = r.optDouble("acc", 9999.0)
            val d = Dist.m(r.getDouble("lat"), r.getDouble("lng"), pt.lat, pt.lng)
            if (ft in (after + 1) until before && acc <= 1000 && d - acc > gap) return (ft - d / 9 * 1000).toLong()
        }
        return null
    }

    /**
     * 从历次乘车的地下基站序列（每趟按时间、每个基站首次出现）学习本线参照：
     * 本线基站为至少 30% 的乘车中出现的基站；起点站基站优先取 [DepartModel] 识别出的上车站（含进站通道与站台）基站，
     * 与地铁上车判定「驶离上车站」的口径一致；无法识别时取常出现在前两个位置的基站。
     * 终点站为常出现在最后两个位置的基站，按作为最后一个基站的次数排序。乘车不足 3 趟时返回 null。
     */
    fun learnLine(rides: List<List<Pair<Long, Long>>>): LineRef? {
        val ok = rides.filter { it.size >= 3 }
        if (ok.size < 3) return null
        val need = maxOf(2, (ok.size * 3 + 9) / 10)
        fun freq(sel: (List<Pair<Long, Long>>) -> List<Pair<Long, Long>>) =
            ok.flatMap { r -> sel(r).map { it.first }.distinct() }.groupingBy { it }.eachCount()
        val line = freq { it }.filterValues { it >= need }.keys.map { it.toInt() }.toSet()
        val origin = DepartModel.learn(ok)?.station?.map { it.toInt() }?.toSet()
            ?: freq { it.take(2) }.filterValues { it >= need }.keys.map { it.toInt() }.toSet()
        val lastN = ok.groupingBy { it.last().first.toInt() }.eachCount()
        val term = freq { it.takeLast(2) }.filterValues { it >= need }.keys.map { it.toInt() }
            .filter { it !in origin && it in line }.sortedByDescending { lastN[it] ?: 0 }
        if (term.isEmpty()) return null
        return LineRef(line, origin, term)
    }

    /**
     * 到达公交站的参考时刻：[board] 之前最后一段持续步行（累计步数增速不低于每秒 0.8 步）的结束时刻，
     * 且此后到上车之间的定位（精度 100 米以内）彼此相距不超过 150 米，即人已在站点停留。
     * 只在 [after] 之后、上车前 20 分钟以内查找；缺少步数记录或条件不满足时返回 null。
     */
    fun stopArrive(rows: List<JSONObject>, board: Long, after: Long?): Long? {
        val lo = maxOf(after ?: 0L, board - 20 * MIN)
        val steps = rows.filter { it.optString("k") == "step" }.map { it.optLong("ts", it.t()) to it.optLong("n") }
            .filter { it.first in (lo - 5 * MIN)..board }
        var end: Long? = null
        for (i in 1 until steps.size) {
            val (t0, n0) = steps[i - 1]; val (t1, n1) = steps[i]
            val dt = (t1 - t0) / 1000.0
            if (dt <= 0 || dt > 120) continue
            if ((n1 - n0) / dt >= 0.8 && t1 > lo) end = t1
        }
        val t = end ?: return null
        val fx = rows.filter { it.optString("k") == "loc" && it.optDouble("acc", 9999.0) <= 100 }
            .filter { it.optLong("ft", it.t()) in t..board }
        val a = fx.firstOrNull()
        if (a != null && fx.any { Dist.m(it.getDouble("lat"), it.getDouble("lng"), a.getDouble("lat"), a.getDouble("lng")) > 150 }) return null
        return t
    }

    /** 一天一条行程的参考答案；无地铁段或当天无地下时段时返回 null。[rows] 须按时间排序。 */
    fun of(cfg: TruthCfg, rows: List<JSONObject>): Truth? {
        val mi = cfg.legs.indexOfFirst { it.metro }; if (mi < 0) return null
        val metro = cfg.legs[mi]
        val fx = rows.filter { it.optString("k") == "loc" }
        val runs = metroRuns(rows, cfg.isMetroTac)
            .filter { Instant.ofEpochMilli(it[0]).atZone(cfg.zone).hour.let { h -> h >= cfg.fromHour && h < cfg.toHour } }
        val run = runs.maxByOrNull { it[1] - it[0] } ?: return null
        val tr = Truth()
        tr.v["in"] = run[0]
        var out: Long? = null
        if (run[2] >= 0) { out = run[2]; tr.src["out"] = "基站" }
        else {
            out = metro.alight?.let { firstNear(fx, it, run[1], 500.0, run[1] + 20 * MIN) }
            if (out != null) tr.src["out"] = "定位"
            else rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "transit" && it.optString("kind") == "TAP" &&
                it.optLong("at") > run[1] - 5 * MIN && it.optLong("at") < run[1] + 20 * MIN && it.optLong("at") > run[0] + 5 * MIN }
                ?.let { out = it.getLong("at"); tr.src["out"] = "刷卡" }
        }
        tr.v["out"] = out
        var dep: Long? = null; var arr: Long? = null
        cfg.lineEnbs?.let { line ->
            val seq = ArrayList<Pair<Int, Long>>()
            for (r in rows) if (r.optString("k") == "cell" && r.t() in run[0]..run[1] && nrTac(r)?.let(cfg.isMetroTac) == true) {
                val e = lteEnb(r); if (e != null && e in line && (seq.isEmpty() || seq.last().first != e)) seq += e to r.t()
            }
            dep = seq.firstOrNull { it.first !in cfg.originEnbs }?.second
            dep?.let { d -> for (term in cfg.termEnbs) { arr = seq.firstOrNull { it.first == term && it.second > d }?.second; if (arr != null) break } }
        }
        if (dep != null) tr.src["dep"] = "基站" else { dep = metro.board?.let { firstAway(fx, it, run[0], run[1]) }; if (dep != null) tr.src["dep"] = "定位" }
        tr.v["dep"] = dep; tr.v["arr"] = arr
        if (mi > 0) {
            val bb = sustainedSpeed(fx, run[0] - 60 * MIN, run[0]); tr.v["bus_board"] = bb
            tr.v["xfer_arr"] = metro.board?.let { firstNear(fx, it, bb ?: (run[0] - 60 * MIN), 300.0, run[0] + MIN) }
        } else if (cfg.legs.size > 1) {
            val from = out ?: run[1]
            val bb = sustainedSpeed(fx, from, from + 90 * MIN); tr.v["bus_board"] = bb
            tr.v["home_near"] = cfg.arrivePoint?.let { firstNear(fx, it, bb ?: run[1], 300.0) }
        }
        return tr
    }
}

/** 回放时间轴上的一个节点：手机当时的判定时刻与参考答案并列 */
data class ReviewNode(
    val id: String,
    val label: String,
    /** true：提醒类，偏差为提前量（参考 − 提醒，负数即晚到）；false：判定类，偏差为误差（判定 − 参考） */
    val alert: Boolean,
    val phoneAt: Long?,
    val truthAt: Long?,
    /** 当前版本重跑的判定时刻；未重跑或重跑未覆盖此节点时为 null */
    val rerunAt: Long? = null,
    /** 公交上车影子判定（新规则）的回放结果；未回放（非公交上车节点或行程未结束）时为 null */
    val shadow: BusBoardShadow.Outcome? = null,
    /** 刷卡上车时刻，仅作新规则依据的对照；无刷卡记录时为 null */
    val tapAt: Long? = null,
) {
    /** 新规则判出的上车时刻 */
    val shadowAt: Long? get() = shadow?.result?.at

    /** 新规则相对参考时刻的误差（分钟，保留一位小数）；缺少参考时为 null */
    val shadowDeltaMin: Double? get() = delta(shadowAt)

    /** 新规则相对手机当时判定的差值（分钟，保留一位小数，负数为更早）；任一时刻缺失时为 null */
    val shadowVsPhoneMin: Double? get() {
        val a = shadowAt; val p = phoneAt
        if (a == null || p == null || p == 0L) return null
        return Math.round((a - p) / 6000.0) / 10.0
    }

    /** 手机当时的偏差（分钟，保留一位小数）；任一时刻缺失时为 null */
    val deltaMin: Double? get() = delta(phoneAt)

    /** 当前版本重跑的偏差 */
    val rerunDeltaMin: Double? get() = delta(rerunAt)

    private fun delta(a: Long?): Double? {
        val b = truthAt
        if (a == null || b == null || a == 0L || b == 0L) return null
        val ms = if (alert) b - a else a - b
        return Math.round(ms / 6000.0) / 10.0
    }
}

object TripReview {
    private const val MIN = 60_000L

    /**
     * 按行程顺序列出各节点；节点集合与离线成绩单的指标一致。
     * [tr] 为 null（当天未识别出地下时段）时只列手机当时的判定，参考时刻全部缺失。
     */
    fun nodes(cfg: TruthCfg, rows: List<JSONObject>, tr: Truth?): List<ReviewNode> {
        val v: Map<String, Long?> = tr?.v ?: emptyMap()
        val tin = v["in"]
        val es = rows.filter { it.optString("k") == "ev" && (tin == null || it.getLong("t") in (tin - 100 * MIN)..(tin + 150 * MIN)) }
        fun first(name: String, f: (JSONObject) -> Boolean = { true }) = es.firstOrNull { it.optString("e") == name && f(it) }
        fun board(leg: Int) = first("boarded") { it.optInt("leg", -1) == leg }?.let { it.optLong("at").takeIf { a -> a > 0 } ?: it.getLong("t") }
        val mi = cfg.legs.indexOfFirst { it.metro }
        if (mi < 0) return listOf(
            ReviewNode("bus_board", "上车", false, board(0), null),
            ReviewNode("home_alert", "到达提醒", true, first("arrive_alert")?.getLong("t"), null),
        )
        val train = ReviewNode(TRAIN_ARR, "列车到站", true, trainPredicted(es, board(mi), v["dep"], tin), null)
        return if (mi > 0) {
            val al = es.firstOrNull { it.optString("e") == "alert" && it.optString("title").startsWith("快到") &&
                (tin == null || it.getLong("t") > tin) && !it.optString("title").contains('·') }
            listOf(
                ReviewNode("bus_board", "公交上车", false, board(0), v["bus_board"]),
                ReviewNode("xfer_alert", "换乘提醒", true, first("transfer_alert")?.getLong("t"), v["xfer_arr"]),
                train,
                ReviewNode("metro_board", "地铁上车", false, board(1), v["dep"]),
                ReviewNode("arrive_alert", "到站提醒", true, al?.getLong("t"), v["arr"]),
            )
        } else listOf(
            train,
            ReviewNode("metro_board", "地铁上车", false, board(0), v["dep"]),
            ReviewNode("xfer_alert", "换乘提醒", true, first("transfer_alert")?.getLong("t"), v["arr"]),
            ReviewNode("alight", "下车判定", false, first("alight_detect")?.optLong("at"), v["arr"]),
            ReviewNode("bus_board", "公交上车", false, board(1), v["bus_board"]),
            ReviewNode("home_alert", "到家提醒", true, first("arrive_alert")?.getLong("t"), v["home_near"]),
        )
    }

    /** 列车到站节点的编号：预测类，反馈选项为早了、准确、晚了 */
    const val TRAIN_ARR = "train_arr"

    private val ETA_SHORT = Regex("^约?\\d+分$")

    /**
     * App 当时预测的列车到站时刻：胶囊短文字由「约N分」或「N分」变为「进站」的时刻。
     *
     * 只认进入地铁站（[tin]，与时间轴「进地铁站」节点同一来源）之后的变化：进站前胶囊显示的是换乘站列车的预告，
     * 人尚在公交或步行途中，不能作为本趟列车的到站时刻。未识别出进站时刻时不给出。
     * 上限为地铁上车节点所用时刻（参考驶离时刻 [dep]，缺失时为手机判定的上车时刻 [board] 后 2 分钟），
     * 保证时间轴顺序为「进地铁站 ≤ 列车到站 ≤ 地铁上车」。有上限时取范围内最后一次变化，否则取进站后第一次变化。
     */
    internal fun trainPredicted(es: List<JSONObject>, board: Long?, dep: Long?, tin: Long?): Long? {
        if (tin == null) return null
        val hits = ArrayList<Long>()
        var prev = ""
        for (e in es) {
            if (e.optString("e") != "live") continue
            val s = e.optString("short")
            if (s == "进站" && ETA_SHORT.matches(prev)) hits += e.getLong("t")
            prev = s
        }
        val upper = dep ?: board?.plus(2 * MIN)
        if (upper != null) return hits.lastOrNull { it in tin..upper }
        return hits.firstOrNull { it >= tin }
    }

    /**
     * 各段上车、下车时刻与到达时刻，用于按实测时长绘制路线条；缺失的时刻为 null，不做推算。
     * [alightBy] 与 [endBy] 为对应时刻的依据（见 [By]）；[endMissing] 为到达时刻缺失的原因（见 [Missing]），
     * 原因为记录中断时 [cutAt] 为最后一条记录的时刻。
     */
    data class LegTimes(
        val board: List<Long?>,
        val alight: List<Long?>,
        val end: Long?,
        val busStop: Long?,
        val alightBy: List<String?> = alight.map { null },
        val endBy: String? = null,
        val endMissing: String? = null,
        val cutAt: Long? = null,
    )

    /** 下车与到达时刻的依据 */
    object By {
        /** 参考时刻：首次出现终点站基站 */
        const val REF_ARR = "ref_arr"
        /** 手机当时的下车判定 */
        const val DETECT = "detect"
        /** GPS 车速由行驶降至步行且此后不再回升，位置在下车站或换乘站附近 */
        const val BUS_SPEED = "bus_speed"
        /** 乘车期间记录中断，取恢复记录后首个位于换乘站附近的定位（实际下车不晚于此时刻） */
        const val GAP_NEAR = "gap_near"
        /** 按位置判定的乘车结束 */
        const val RIDE_END = "ride_end"
        /** 下车后定位持续停留于同一处（60 米内），取停留开始时刻 */
        const val DWELL = "dwell"
        /** 进入目的地（家或公司）范围；后缀为地点标签，如 place:WORK */
        const val PLACE = "place"
        /** 下车时已处于目的地范围内，到达取下车时刻；后缀同上 */
        const val PLACE_AT_ALIGHT = "place_at_alight"
        /** 在家或公司停留满 3 分钟的判定 */
        const val PLACE_ARRIVE = "place_arrive"
        /** 记录中断前定位已持续停留，取停留开始时刻 */
        const val STILL = "still"
    }

    /** 到达时刻缺失的原因 */
    object Missing {
        /** 缺少最后一段的下车时刻 */
        const val NO_ALIGHT = "no_alight"
        /** 下车后记录中断（进程被系统结束等），未记录到达 */
        const val CUT = "cut"
        /** 下车后的记录时限内未检测到停留，也未进入家或公司范围 */
        const val NO_STOP = "no_stop"
    }

    private val PLACE_LABELS = setOf("HOME", "WORK")
    private val END_EVENTS = setOf("tail_end", "finish", "stop", "user_end")

    /** 恢复中断行程时写入记录的诊断文字前缀；回放据此认定该运行段是同一趟的继续 */
    const val RESUMED_MSG = "已恢复中断前的行程"
    /** 上一运行段未结束、但与本段间隔超过此值时，本段视为新的一趟 */
    private const val NEW_TRIP_GAP_MS = 60 * MIN

    /**
     * 当天记录中开始新一趟的 start 时刻（升序）。首条 start 总是新的一趟；其后的 start 须同时满足：
     *   本段不是中断恢复（无系统重启标记、无恢复诊断），且上一段已正常结束（误启动收起不算）或与上一段间隔超过 [NEW_TRIP_GAP_MS]。
     * 不满足的 start（中断恢复、被杀后手动重开、误启动后的重新开始）属于同一趟。
     */
    fun tripStarts(rows: List<JSONObject>): List<Long> {
        val ev = rows.filter { it.optString("k") == "ev" }
        val starts = ev.filter { it.optString("e") == "start" }.map { it.getLong("t") }
        return starts.filterIndexed { i, s ->
            if (i == 0) return@filterIndexed true
            val next = starts.getOrNull(i + 1) ?: Long.MAX_VALUE
            val resumed = ev.any { it.getLong("t") in s until next &&
                ((it.optString("e") == "run" && it.optBoolean("restart")) || (it.optString("e") == "diag" && it.optString("msg").startsWith(RESUMED_MSG))) }
            if (resumed) return@filterIndexed false
            val prev = ev.filter { it.getLong("t") in starts[i - 1] until s }
            val closed = prev.any { it.optString("e") in END_EVENTS } && prev.none { it.optString("e") == "false_start" }
            val lastPrev = rows.lastOrNull { it.getLong("t") < s }?.getLong("t") ?: starts[i - 1]
            closed || s - lastPrev > NEW_TRIP_GAP_MS
        }
    }

    /** 本趟的启动时刻：首个乘车相关时刻 [firstMove] 之前最近一次开始新一趟的 start；无乘车时刻时取首条 start */
    fun tripStartAt(rows: List<JSONObject>, firstMove: Long?): Long? {
        val ts = tripStarts(rows)
        return (if (firstMove == null) null else ts.lastOrNull { it <= firstMove }) ?: ts.firstOrNull()
    }

    /** 本趟记录的离开出发地事件：[from]（本趟启动）之后记下的第一条（时刻, 依据） */
    fun departIn(rows: List<JSONObject>, from: Long?): Pair<Long, String>? =
        rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "depart" && it.optLong("at") > 0L && (from == null || it.getLong("t") >= from) }
            ?.let { it.getLong("at") to it.optString("by") }

    /** 乘车结束后记录的最长时限，与在线记录一致 */
    private const val TAIL_MS = 25 * MIN

    private fun JSONObject.ft() = optLong("ft", getLong("t"))
    private fun JSONObject.dist(p: Point) = Dist.m(getDouble("lat"), getDouble("lng"), p.lat, p.lng)

    /**
     * 公交下车时刻：[board] 之后、[until] 之前最后一条车速不低于 4 m/s 的 GPS 定位之后，
     * 3 分钟内首条车速低于 2 m/s 的 GPS 定位（车辆停稳）。[near] 非空时该定位须在其 500 米以内。
     * 窗口内没有行驶中的定位，或行驶后未见停稳时返回 null。
     */
    fun busAlight(rows: List<JSONObject>, board: Long, until: Long, near: Point?): Long? {
        val g = rows.filter { it.optString("k") == "loc" && it.optString("p") == "gps" && it.has("spd") && !it.isNull("spd") &&
            it.ft() > board && it.ft() <= until }.sortedBy { it.ft() }
        val li = g.indexOfLast { it.getDouble("spd") >= 4.0 }
        if (li < 0) return null
        val lastMove = g[li].ft()
        val stop = g.drop(li + 1).firstOrNull { it.ft() - lastMove <= 3 * MIN && it.getDouble("spd") < 2.0 } ?: return null
        if (near != null && stop.dist(near) > 500.0) return null
        return stop.ft()
    }

    /**
     * 乘车期间记录或定位中断时的下车上限：[board] 之后首条精度 100 米以内、距 [near] 150 米以内的定位，
     * 且其前一条精度 100 米以内的定位早于它 5 分钟以上（记录或定位中断）。无此情形返回 null。
     */
    fun nearAfterGap(rows: List<JSONObject>, board: Long, until: Long, near: Point): Long? {
        val fx = rows.filter { it.optString("k") == "loc" && it.optDouble("acc", 9999.0) <= 100 }.sortedBy { it.ft() }
        val i = fx.indexOfFirst { it.ft() > board && it.ft() <= until && it.dist(near) <= 150.0 }
        if (i < 0) return null
        val at = fx[i].ft()
        val prev = fx.getOrNull(i - 1)?.ft() ?: return null
        if (at - prev < 5 * MIN) return null
        return at
    }

    /**
     * [from] 至 [to] 之间最后一段持续步行（累计步数增速不低于每秒 0.8 步、持续 30 秒以上）的结束时刻；
     * 无步数记录或无此段时返回 null。
     */
    fun walkEnd(rows: List<JSONObject>, from: Long, to: Long): Long? {
        val st = rows.filter { it.optString("k") == "step" }.map { it.optLong("ts", it.getLong("t")) to it.optLong("n") }
            .filter { it.first in (from - MIN)..to }.sortedBy { it.first }
        var runStart: Long? = null; var best: Long? = null
        for (i in 1 until st.size) {
            val (t0, n0) = st[i - 1]; val (t1, n1) = st[i]
            val dt = (t1 - t0) / 1000.0
            if (dt > 0 && dt <= 120 && (n1 - n0) / dt >= 0.8) {
                if (runStart == null) runStart = t0
                if (t1 - runStart >= 30_000L && t1 >= from) best = t1
            } else runStart = null
        }
        return best
    }

    /** 到达时刻、依据与缺失原因 */
    data class Arrive(val at: Long?, val by: String?, val missing: String?, val cutAt: Long? = null)

    /**
     * 到达目的地的时刻（手机判定，无参考答案），[after] 为最后一段的下车时刻。依据按可靠程度：
     *   1. 下车后的停留判定（tail_dwell）：其前 5 分钟定位的中心 60 米内、连续停留的最早定位；
     *      此前 5 分钟内有在停留点附近结束的持续步行时，取步行结束时刻；
     *   2. 进入目的地范围：下车前 3 分钟至记录结束间最后一次变为家或公司（且不是出发地 [origin]）的时刻，
     *      早于下车时取下车时刻；
     *   3. 在家或公司停留满 3 分钟的判定（place_arrive）；
     *   4. 记录中断前定位已持续停留 2 分钟以上（60 米内、至少 3 个定位）：取停留开始时刻。
     * 均不满足时返回缺失原因。
     */
    fun arrival(rows: List<JSONObject>, after: Long, origin: String?): Arrive {
        val ev = rows.filter { it.optString("k") == "ev" }
        val lastRow = rows.maxOfOrNull { it.getLong("t") } ?: after
        val endEv = ev.firstOrNull { it.optString("e") in END_EVENTS && it.getLong("t") >= after }?.getLong("t")
        val until = endEv ?: minOf(lastRow, after + TAIL_MS + 5 * MIN)
        val fx = rows.filter { it.optString("k") == "loc" && it.optDouble("acc", 9999.0) <= 100 && it.ft() in after..until }.sortedBy { it.ft() }
        fun trailing(to: Long, c: Point): Long? {
            var at: Long? = null
            for (f in fx.asReversed()) { if (f.ft() > to) continue; if (f.dist(c) <= 60.0) at = f.ft() else break }
            return at
        }
        ev.firstOrNull { it.optString("e") == "tail_dwell" && it.getLong("t") in after..(until + 1_000) }?.getLong("t")?.let { d ->
            val win = fx.filter { it.ft() in (d - 5 * MIN)..d }
            if (win.size >= 2) {
                val w = win.map { 1.0 / maxOf(it.optDouble("acc", 100.0), 10.0) }
                val c = Point(win.indices.sumOf { win[it].getDouble("lat") * w[it] } / w.sum(), win.indices.sumOf { win[it].getDouble("lng") * w[it] } / w.sum())
                trailing(d, c)?.let { t ->
                    // 网络定位的跳动会截断连续停留；停留前最后一段持续步行在停留点附近结束时，取步行结束时刻
                    val e = walkEnd(rows, after, t)?.takeIf { e -> e >= t - 5 * MIN &&
                        fx.filter { Math.abs(it.ft() - e) <= MIN }.minByOrNull { Math.abs(it.ft() - e) }?.let { it.dist(c) <= 100.0 } == true }
                    return Arrive(maxOf(e ?: t, after), By.DWELL, null)
                }
            }
        }
        val places = ev.filter { it.optString("e") == "place" && it.getLong("t") in (after - 3 * MIN)..until }
        places.lastOrNull { val l = it.optString("label"); l in PLACE_LABELS && l != origin }?.let { p ->
            val l = p.optString("label"); val t = p.getLong("t")
            return if (t >= after) Arrive(t, By.PLACE + ":" + l, null) else Arrive(after, By.PLACE_AT_ALIGHT + ":" + l, null)
        }
        ev.firstOrNull { it.optString("e") == "place_arrive" && it.getLong("t") in after..until }?.let { return Arrive(it.getLong("t"), By.PLACE_ARRIVE, null) }
        val cut = endEv == null && lastRow < after + TAIL_MS
        if (cut) fx.lastOrNull()?.let { last ->
            val c = Point(last.getDouble("lat"), last.getDouble("lng"))
            val s = trailing(last.ft(), c)
            if (s != null && last.ft() - s >= 2 * MIN && fx.count { it.ft() >= s } >= 3) return Arrive(s, By.STILL, null)
        }
        return if (cut) Arrive(null, null, Missing.CUT, lastRow) else Arrive(null, null, Missing.NO_STOP)
    }

    /** 第 [i] 段的下车时刻与依据，规则见 [legTimes] */
    private fun alightOf(
        i: Int, leg: TruthLeg, n: Int, mi: Int, v: Map<String, Long?>, board: List<Long?>, rideEnd: Long?,
        rows: List<JSONObject>, phoneAlight: (Int) -> Long?, cfg: TruthCfg,
    ): Pair<Long?, String?> {
        if (i == mi) v["arr"]?.let { return it to By.REF_ARR }
        phoneAlight(i)?.let { return it to By.DETECT }
        if (leg.metro) return null to null
        val b = board[i] ?: return null to null
        val last = i == n - 1
        val near = if (last) leg.alight else cfg.legs[i + 1].board ?: leg.alight
        val nextIn = if (i + 1 == mi) v["in"]?.takeIf { it > b } else null
        val until = if (last) (rideEnd?.takeIf { it > b } ?: (b + 90 * MIN)) + 10 * MIN
            else nextIn ?: board[i + 1]?.takeIf { it > b } ?: (b + 90 * MIN)
        busAlight(rows, b, until, near)?.let { return it to By.BUS_SPEED }
        if (near != null) nearAfterGap(rows, b, until, near)?.let { return it to By.GAP_NEAR }
        if (last) rideEnd?.takeIf { it > b }?.let { return it to By.RIDE_END }
        return null to null
    }

    /**
     * 由当天记录得出各段实测时刻：
     *   地铁段上车取参考的列车开出时刻，其次为手机判定；下车取参考的到站时刻，其次为下车判定；
     *   与地铁段相邻的公交段上车取参考的公交上车时刻，其次为手机判定；
     *   公交段下车取下车判定，其次为 GPS 车速降至步行的时刻（见 [busAlight]），
     *   乘车期间记录中断时取恢复后首个换乘站附近的定位，最后一段再其次为按位置判定的乘车结束时刻；
     *   到达见 [arrival]。
     * 时刻须依次递增，不满足的时刻视为缺失。
     */
    fun legTimes(cfg: TruthCfg, rows: List<JSONObject>, tr: Truth?): LegTimes {
        val v: Map<String, Long?> = tr?.v ?: emptyMap()
        val ev = rows.filter { it.optString("k") == "ev" }
        val start = ev.firstOrNull { it.optString("e") == "start" }?.getLong("t") ?: 0L
        val es = ev.filter { it.getLong("t") >= start }
        fun phoneBoard(i: Int) = es.firstOrNull { it.optString("e") == "boarded" && it.optInt("leg", -1) == i }
            ?.let { it.optLong("at").takeIf { a -> a > 0 } ?: it.getLong("t") }
        fun phoneAlight(i: Int) = es.firstOrNull { it.optString("e") == "alight_detect" && it.optInt("leg", -1) == i }
            ?.optLong("at")?.takeIf { it > 0 }
        val n = cfg.legs.size
        val mi = cfg.legs.indexOfFirst { it.metro }
        val busRef = when { mi > 0 -> mi - 1; mi == 0 && n > 1 -> 1; else -> -1 }
        val board = (0 until n).map { i ->
            when (i) {
                mi -> v["dep"] ?: phoneBoard(i)
                busRef -> v["bus_board"] ?: phoneBoard(i)
                else -> phoneBoard(i)
            }
        }.toMutableList()
        val rideEnd = es.firstOrNull { it.optString("e") == "ride_end" && it.optString("by") == "loc" }?.getLong("t")
        val alight = MutableList<Long?>(n) { null }
        val alightBy = MutableList<String?>(n) { null }
        for (i in 0 until n) {
            val leg = cfg.legs[i]
            val (t, by) = alightOf(i, leg, n, mi, v, board, rideEnd, rows, ::phoneAlight, cfg)
            alight[i] = t; alightBy[i] = by
        }
        if (n > 0 && alight[n - 1] == null) {
            val b = board[n - 1]
            rideEnd?.takeIf { b == null || it > b }?.let { alight[n - 1] = it; alightBy[n - 1] = By.RIDE_END }
        }
        // 时刻须依次递增：出门 → 各段上车、下车
        var last = start
        for (i in 0 until n) {
            board[i]?.let { if (it < last) board[i] = null else last = it }
            alight[i]?.let { if (it <= last) { alight[i] = null; alightBy[i] = null } else last = it }
        }
        val origin = es.firstOrNull { it.optString("e") == "place" && it.optString("label") in PLACE_LABELS }?.optString("label")
        // 最后一段下车时刻缺失时，以参考出站时刻或乘车结束时刻作为到达判定的起点
        val anchor = (if (n > 0) alight[n - 1] else null) ?: v["out"]?.takeIf { it > last }
            ?: es.firstOrNull { it.optString("e") == "ride_end" && it.getLong("t") > last }?.getLong("t")
        // 到达只在本趟范围内查找：下车后又开始了新的一趟时，截至其开始
        val arr = if (anchor == null) Arrive(null, null, Missing.NO_ALIGHT)
            else arrival(tripStarts(rows).firstOrNull { it > anchor }?.let { cut -> rows.filter { it.getLong("t") < cut } } ?: rows, anchor, origin)
        val end = arr.at?.takeIf { it >= last }
        val busStop = if (busRef >= 0) board[busRef]?.let { b ->
            val prev = (0 until busRef).flatMap { listOf(board[it], alight[it]) }.lastOrNull { it != null } ?: start.takeIf { it > 0 }
            TripTruth.stopArrive(rows, b, prev)
        } else null
        return LegTimes(board, alight, end, busStop, alightBy, if (end != null) arr.by else null,
            if (end == null) arr.missing ?: Missing.NO_STOP else null, if (end == null) arr.cutAt else null)
    }

    /** 重跑引擎覆盖的节点：节点编号 → 判定时刻（地铁上车、换乘提醒、下车判定） */
    fun rerunTimes(evs: JSONArray): Map<String, Long?> {
        val list = (0 until evs.length()).map { evs.getJSONObject(it) }
        fun first(name: String, f: (JSONObject) -> Boolean = { true }) = list.firstOrNull { it.optString("e") == name && f(it) }
        return mapOf(
            "metro_board" to first("boarded") { it.optJSONObject("d")?.optString("by") == "metro" }?.optLong("at"),
            "xfer_alert" to first("transfer_alert")?.getLong("t"),
            "alight" to first("alight_detect")?.optLong("at"),
        )
    }

    /**
     * 公交上车节点的影子判定回放（见 [BusBoardShadow]），以及同一窗口内的刷卡上车时刻。
     * 查找窗口与参考答案一致：公交接地铁时为进站前 60 分钟至进站，地铁接公交时为出站后 90 分钟；
     * 无地铁段时为启动至手机判定后 60 分钟。行程中没有公交段时返回 null。
     */
    fun busShadow(cfg: TruthCfg, rows: List<JSONObject>, tr: Truth?, phoneAt: Long?): Pair<BusBoardShadow.Outcome, Long?>? {
        if (rows.isEmpty()) return null
        val n = cfg.legs.size
        val mi = cfg.legs.indexOfFirst { it.metro }
        val leg = when { mi > 0 -> mi - 1; mi == 0 && n > 1 -> 1; mi < 0 && n > 0 -> 0; else -> return null }
        if (cfg.legs[leg].metro) return null
        val v: Map<String, Long?> = tr?.v ?: emptyMap()
        val start = rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "start" }?.getLong("t") ?: rows.first().getLong("t")
        val (from, until) = when {
            mi > 0 -> v["in"]?.let { (it - 60 * MIN) to it } ?: (start to (phoneAt ?: start) + 60 * MIN)
            mi == 0 -> (v["out"] ?: v["arr"] ?: phoneAt?.minus(30 * MIN) ?: start).let { it to it + 90 * MIN }
            else -> start to (phoneAt ?: start) + 60 * MIN
        }
        val out = BusBoardShadow.locate(BusBoardShadow.input(rows), from, until, phoneAt?.takeIf { it in from..until }, cfg.legs[leg].board)
        val tap = rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "tap" && it.optString("as") == "BUS_BOARD" &&
            it.getLong("t") in from..until }?.getLong("t")
        return out to tap
    }

    /** 读取 JSONL 文本行，解析失败的行跳过，按时间排序 */
    fun parse(lines: List<String>): List<JSONObject> =
        lines.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.filter { it.has("t") }.sortedBy { it.getLong("t") }
}
