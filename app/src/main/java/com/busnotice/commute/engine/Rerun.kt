package com.busnotice.commute.engine

import com.busnotice.commute.AccMotion
import com.busnotice.commute.CellSnap
import com.busnotice.commute.MetroEta
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

// 回放重跑：把一天的原始行程记录逐条喂给判定引擎，得到当前版本的决策序列。App 内行程回放与离线回放工具共用此实现。

data class TripCfg(
    val key: String, val fromHour: Int, val toHour: Int,
    val legs: List<LegSpec>,
    val isMetroTac: (Int) -> Boolean,
    /** 用于从历史中学习各段乘车时长：地面段以到达该点为准 */
    val learnPoint: Point?,
    val zone: ZoneId = ZoneId.systemDefault(),
)


internal fun cellOf(o: JSONObject): CellSnap {
    var nrTac: Int? = null; var nrId: Long? = null; var lteTac: Int? = null; var lteId: Int? = null
    val cs = o.optJSONArray("cells") ?: JSONArray()
    for (i in 0 until cs.length()) {
        val c = cs.getJSONObject(i)
        when (c.optString("type")) {
            "nr" -> if (nrTac == null) { nrTac = c.optInt("tac"); nrId = c.optLong("id") }
            "lte" -> if (lteTac == null) { lteTac = c.optInt("tac"); lteId = c.optLong("id").toInt() }
        }
    }
    return CellSnap(o.getLong("t"), nrTac, nrId, lteTac, lteId)
}

internal fun fixOf(o: JSONObject) = Fix(o.getLong("t"), o.optLong("ft", o.getLong("t")), o.getDouble("lat"), o.getDouble("lng"),
    o.optDouble("acc", 999.0).toFloat(), o.optString("p") == "gps", if (o.isNull("spd")) null else o.optDouble("spd").toFloat())

internal fun median(xs: List<Long>): Long? = xs.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }

/** 历史一天的乘车时长：第 0 段（记录的上车时刻 → 首次到达 learnPoint 300 米内 或 记录的下车时刻）。 */
internal fun learnedRide(rows: List<JSONObject>, cfg: TripCfg): Long? {
    val b = rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "boarded" && it.optInt("leg") == 0 } ?: return null
    val at = b.optLong("at", b.getLong("t"))
    if (cfg.legs[0].metro) {
        val a = rows.firstOrNull { it.optString("e") == "alight_detect" && it.optString("by") != "time" && it.getLong("t") > at } ?: return null
        return a.optLong("at") - at
    }
    val p = cfg.learnPoint ?: return null
    val f = rows.firstOrNull { it.optString("k") == "loc" && it.getLong("t") > at && it.optDouble("acc") < 200 &&
        Dist.m(it.getDouble("lat"), it.getDouble("lng"), p.lat, p.lng) <= 300 } ?: return null
    return f.optLong("ft") - at
}

/** 历史一天地面段（第 0 段）的「到换乘点距离 → 离到达还有多少毫秒」序列（仅 GPS，网络定位常为旧位置）；到达以首次进入换乘点 300 米为准。 */
internal fun busSeries(rows: List<JSONObject>, cfg: TripCfg): List<Pair<Double, Long>>? {
    if (cfg.legs.size < 2 || cfg.legs[0].metro) return null
    val st = cfg.legs[1].board ?: return null
    val b = rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "boarded" && it.optInt("leg") == 0 } ?: return null
    val at = b.optLong("at", b.getLong("t"))
    val fx = rows.filter { it.optString("k") == "loc" && it.optLong("ft") > at && it.optDouble("acc") <= 100 }
    fun d(o: JSONObject) = Dist.m(o.getDouble("lat"), o.getDouble("lng"), st.lat, st.lng)
    val arr = fx.firstOrNull { d(it) <= 300 }?.optLong("ft") ?: return null
    if (arr - at > 60 * 60_000L) return null
    return fx.filter { it.optLong("ft") <= arr && it.optDouble("acc") <= 50 && it.optString("p") == "gps" }.map { d(it) to arr - it.optLong("ft") }.takeIf { it.size >= 3 }
}

/** 历史一天地面段（第 0 段）各基站首次出现时距到达换乘点的毫秒数；到达以首次进入换乘点 300 米为准 */
internal fun busCells(rows: List<JSONObject>, cfg: TripCfg): Map<Long, Long>? {
    if (cfg.legs.size < 2 || cfg.legs[0].metro) return null
    val st = cfg.legs[1].board ?: return null
    val b = rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "boarded" && it.optInt("leg") == 0 } ?: return null
    val at = b.optLong("at", b.getLong("t"))
    val arr = rows.firstOrNull { it.optString("k") == "loc" && it.optLong("ft") > at && it.optDouble("acc") <= 100 &&
        Dist.m(it.getDouble("lat"), it.getDouble("lng"), st.lat, st.lng) <= 300 }?.optLong("ft") ?: return null
    if (arr - at > 60 * 60_000L) return null
    val out = LinkedHashMap<Long, Long>()
    for (o in rows) {
        val t = o.getLong("t")
        if (o.optString("k") != "cell" || t <= at || t >= arr) continue
        val c = cellOf(o); if (c.nrTac != null && cfg.isMetroTac(c.nrTac)) continue
        c.enb?.toLong()?.let { e -> if (e !in out) out[e] = arr - t }
    }
    return out
}

internal fun replayDay(rows: List<JSONObject>, cfg: TripCfg, eta: Map<Long, Long>, rideMs: Long?, line: MetroLine?, prof: DistProfile?,
              surf: Map<Long, Long>? = null, depart: DepartModel? = null): JSONArray? {
    val win = rows.filter { val h = Instant.ofEpochMilli(it.getLong("t")).atZone(cfg.zone).hour; h >= cfg.fromHour && h < cfg.toHour }
    if (win.isEmpty()) return null
    val startedAt = win.firstOrNull { it.optString("e") == "start" }?.getLong("t") ?: win.first().getLong("t")
    val legs = cfg.legs.mapIndexed { i, l -> if (i == 0 && rideMs != null) l.copy(rideMs = rideMs) else l }
    val sig = Signals().apply { start(startedAt) }
    val eng = MetroEngine(legs, { it != null && cfg.isMetroTac(it) }, eta, sig, startedAt, line, prof, surf, depart)
    var nextTick = startedAt
    var lastCell: CellSnap? = null
    var lastAny = startedAt
    var lastCellT = 0L
    fun advance(to: Long) {
        // 进程存活时（15 秒内有记录）按 5 秒补齐「未变化」的基站采样，并按节奏运行周期判断
        var t = maxOf(lastCellT + 5_000L, startedAt)
        while (lastCell != null && t < to && t - lastAny <= 15_000L) {
            eng.onCell(lastCell!!.copy(t = t)); lastCellT = t; t += 5_000L
        }
        while (nextTick <= to) {
            if (nextTick - lastAny <= 60_000L) nextTick += eng.tick(nextTick).coerceAtLeast(1_000L)
            else nextTick = to + 1
        }
    }
    for (o in win) {
        val t = o.getLong("t")
        if (t < startedAt) continue
        advance(t)
        when (o.optString("k")) {
            "loc" -> eng.onFix(fixOf(o))
            "acc" -> sig.onAcc(AccMotion.Win(o.optLong("ts", t), o.optDouble("m"), o.optDouble("sd")))
            "env" -> if (o.has("msd")) sig.onMag(o.optLong("ts", t), o.optDouble("msd"))
            "cell" -> { val c = cellOf(o); sig.onCellChange(t); lastCell = c; lastCellT = t; eng.onCell(c) }
            "ev" -> if (o.optString("e") == "boarded") {
                val leg = o.optInt("leg")
                if (leg in legs.indices && !legs[leg].metro) {
                    val at = o.optLong("at", t)
                    var n = 0
                    while (eng.legIdx < leg && n++ < 3) eng.onBoarded(at, "forced")
                    if (eng.legIdx == leg && !(eng.riding)) eng.onBoarded(at, "log")
                }
            }
        }
        lastAny = t
    }
    return JSONArray().apply {
        eng.out.forEach { d -> put(JSONObject().put("e", d.name).put("t", d.t).put("at", d.at).put("d", JSONObject(d.detail))) }
    }
}


/**
 * 按时间顺序累积的历史学习结果：只含目标日之前的记录，与在线学习的时序一致。
 * 依次对每天调用 [replay]（用已有历史重跑当天）与 [add]（当天结束后加入历史）。
 */
class RerunHistory(
    private val cfg: TripCfg, private val hmm: Boolean, private val kf: Boolean, private val cell: Boolean,
    /** 地铁上车以学到的基站序列为主判定（[DepartModel]）；为 false 时只用定位、磁场与时间规则 */
    private val board: Boolean = true,
) {
    private val pastRides = ArrayList<List<Pair<Long, Long>>>()
    private val pastMs = ArrayList<Long>()
    private val pastBus = ArrayList<List<Pair<Double, Long>>>()
    private val pastCells = ArrayList<Map<Long, Long>>()

    fun replay(rows: List<JSONObject>): JSONArray? =
        replayDay(rows, cfg, MetroEta.build(pastRides), median(pastMs.takeLast(14)), if (hmm) MetroLine.learn(pastRides) else null,
            if (kf && pastBus.isNotEmpty()) DistProfile(pastBus.takeLast(14)) else null,
            if (cell) SurfaceCells.learn(pastCells) else null,
            if (board) DepartModel.learn(pastRides) else null)

    fun add(lines: List<String>, rows: List<JSONObject>) {
        MetroEta.traceRide(lines) { it != null && cfg.isMetroTac(it) }?.let { pastRides += it }
        busSeries(rows, cfg)?.let { pastBus += it }
        busCells(rows, cfg)?.let { pastCells += it }
        learnedRide(rows, cfg)?.takeIf { it in 5 * 60_000L..60 * 60_000L }?.let { pastMs += it }
    }
}
