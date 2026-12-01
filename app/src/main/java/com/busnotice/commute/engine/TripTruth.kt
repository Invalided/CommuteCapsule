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
     * 本线基站为至少 30% 的乘车中出现的基站；起点站为常出现在前两个位置的基站；
     * 终点站为常出现在最后两个位置的基站，按作为最后一个基站的次数排序。乘车不足 3 趟时返回 null。
     */
    fun learnLine(rides: List<List<Pair<Long, Long>>>): LineRef? {
        val ok = rides.filter { it.size >= 3 }
        if (ok.size < 3) return null
        val need = maxOf(2, (ok.size * 3 + 9) / 10)
        fun freq(sel: (List<Pair<Long, Long>>) -> List<Pair<Long, Long>>) =
            ok.flatMap { r -> sel(r).map { it.first }.distinct() }.groupingBy { it }.eachCount()
        val line = freq { it }.filterValues { it >= need }.keys.map { it.toInt() }.toSet()
        val origin = freq { it.take(2) }.filterValues { it >= need }.keys.map { it.toInt() }.toSet()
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
) {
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
        val train = ReviewNode(TRAIN_ARR, "列车到站", true, trainPredicted(es, board(mi) ?: v["dep"], tin), null)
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
     * 取地铁上车前 30 分钟内的最后一次变化；没有上车时刻时取进站之后的第一次变化。
     */
    private fun trainPredicted(es: List<JSONObject>, board: Long?, tin: Long?): Long? {
        val hits = ArrayList<Long>()
        var prev = ""
        for (e in es) {
            if (e.optString("e") != "live") continue
            val s = e.optString("short")
            if (s == "进站" && ETA_SHORT.matches(prev)) hits += e.getLong("t")
            prev = s
        }
        if (board != null) return hits.lastOrNull { it in (board - 30 * MIN)..(board + 2 * MIN) }
        return hits.firstOrNull { tin == null || it >= tin }
    }

    /** 各段上车、下车时刻与到达时刻，用于按实测时长绘制路线条；缺失的时刻为 null，不做推算 */
    data class LegTimes(val board: List<Long?>, val alight: List<Long?>, val end: Long?, val busStop: Long?)

    /**
     * 由当天记录得出各段实测时刻：
     *   地铁段上车取参考的列车开出时刻，其次为手机判定；下车取参考的到站时刻，其次为下车判定；
     *   与地铁段相邻的公交段上车取参考的公交上车时刻，其次为手机判定；下车取下车判定；
     *   最后一段的下车时刻缺失时，取按位置判定的乘车结束时刻；
     *   到达取参考的到家时刻，其次为进入家或公司的判定时刻。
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
        val alight = (0 until n).map { i -> if (i == mi) v["arr"] ?: phoneAlight(i) else phoneAlight(i) }.toMutableList()
        if (n > 0 && alight[n - 1] == null) {
            val b = board[n - 1]
            alight[n - 1] = es.firstOrNull { it.optString("e") == "ride_end" && it.optString("by") == "loc" && (b == null || it.getLong("t") > b) }
                ?.getLong("t")
        }
        val lastBoard = board.lastOrNull { it != null } ?: start
        var end = v["home_near"] ?: es.firstOrNull { it.optString("e") == "place_arrive" && it.getLong("t") > lastBoard }?.getLong("t")
        // 时刻须依次递增：出门 → 各段上车、下车 → 到达
        var last = start
        for (i in 0 until n) {
            board[i]?.let { if (it < last) board[i] = null else last = it }
            alight[i]?.let { if (it <= last) alight[i] = null else last = it }
        }
        if (end != null && end <= last) end = null
        val busStop = if (busRef >= 0) board[busRef]?.let { b ->
            val prev = (0 until busRef).flatMap { listOf(board[it], alight[it]) }.lastOrNull { it != null } ?: start.takeIf { it > 0 }
            TripTruth.stopArrive(rows, b, prev)
        } else null
        return LegTimes(board, alight, end, busStop)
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

    /** 读取 JSONL 文本行，解析失败的行跳过，按时间排序 */
    fun parse(lines: List<String>): List<JSONObject> =
        lines.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.filter { it.has("t") }.sortedBy { it.getLong("t") }
}
