// 离线回放：把历史行程记录逐条喂给 engine 包中的判断逻辑，输出每天的决策序列（JSON）。
// 用法：java -cp ... ReplayKt <轨迹目录> <行程配置.json> <输出.json> [hmm][,kf][,cell]
// 带 hmm 时地铁段改用沿线 HMM；带 kf 时地面段换乘提醒改用卡尔曼滤波；带 cell 时地面段另用基站锚点。
// 模型均只由当天之前的记录学习。
import com.busnotice.commute.AccMotion
import com.busnotice.commute.CellSnap
import com.busnotice.commute.MetroEta
import com.busnotice.commute.engine.Dist
import com.busnotice.commute.engine.DistProfile
import com.busnotice.commute.engine.Fix
import com.busnotice.commute.engine.LegSpec
import com.busnotice.commute.engine.MetroEngine
import com.busnotice.commute.engine.MetroLine
import com.busnotice.commute.engine.Point
import com.busnotice.commute.engine.Signals
import com.busnotice.commute.engine.SurfaceCells
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

data class TripCfg(
    val key: String, val fromHour: Int, val toHour: Int,
    val legs: List<LegSpec>, val metroTacs: Set<Int>,
    /** 用于从历史中学习各段乘车时长：地面段以到达该点为准 */
    val learnPoint: Point?,
)

fun point(o: JSONObject?) = o?.let { Point(it.getDouble("lat"), it.getDouble("lng")) }

fun loadCfg(f: File): List<TripCfg> {
    val a = JSONArray(f.readText())
    return (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        val legs = o.getJSONArray("legs").let { l -> (0 until l.length()).map { j ->
            val x = l.getJSONObject(j)
            LegSpec(x.getBoolean("metro"), point(x.optJSONObject("board")), point(x.optJSONObject("alight")), x.optLong("rideMin", 20) * 60_000L)
        } }
        val tacs = o.getJSONArray("metroTacs").let { t -> (0 until t.length()).map { t.getInt(it) }.toSet() }
        TripCfg(o.getString("key"), o.getInt("fromHour"), o.getInt("toHour"), legs, tacs, point(o.optJSONObject("learnPoint")))
    }
}

val zone: ZoneId = ZoneId.of("Asia/Shanghai")
fun hour(t: Long) = Instant.ofEpochMilli(t).atZone(zone).hour

fun cellOf(o: JSONObject): CellSnap {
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

fun fixOf(o: JSONObject) = Fix(o.getLong("t"), o.optLong("ft", o.getLong("t")), o.getDouble("lat"), o.getDouble("lng"),
    o.optDouble("acc", 999.0).toFloat(), o.optString("p") == "gps", if (o.isNull("spd")) null else o.optDouble("spd").toFloat())

fun median(xs: List<Long>): Long? = xs.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }

/** 历史一天的乘车时长：第 0 段（记录的上车时刻 → 首次到达 learnPoint 300 米内 或 记录的下车时刻）。 */
fun learnedRide(rows: List<JSONObject>, cfg: TripCfg): Long? {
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
fun busSeries(rows: List<JSONObject>, cfg: TripCfg): List<Pair<Double, Long>>? {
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
fun busCells(rows: List<JSONObject>, cfg: TripCfg): Map<Long, Long>? {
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
        val c = cellOf(o); if (c.nrTac != null && c.nrTac in cfg.metroTacs) continue
        c.enb?.toLong()?.let { e -> if (e !in out) out[e] = arr - t }
    }
    return out
}

fun replayDay(rows: List<JSONObject>, cfg: TripCfg, eta: Map<Long, Long>, rideMs: Long?, line: MetroLine?, prof: DistProfile?,
              surf: Map<Long, Long>? = null): JSONArray? {
    val win = rows.filter { val h = hour(it.getLong("t")); h >= cfg.fromHour && h < cfg.toHour }
    if (win.isEmpty()) return null
    val startedAt = win.firstOrNull { it.optString("e") == "start" }?.getLong("t") ?: win.first().getLong("t")
    val legs = cfg.legs.mapIndexed { i, l -> if (i == 0 && rideMs != null) l.copy(rideMs = rideMs) else l }
    val sig = Signals().apply { start(startedAt) }
    val eng = MetroEngine(legs, { it != null && it in cfg.metroTacs }, eta, sig, startedAt, line, prof, surf)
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

fun main(args: Array<String>) {
    val dir = File(args[0]); val cfgs = loadCfg(File(args[1])); val outF = File(args[2]); val modes = args.getOrNull(3)?.split(',')?.toSet() ?: emptySet()
    val useHmm = "hmm" in modes; val useKf = "kf" in modes; val useCell = "cell" in modes
    val result = JSONObject()
    for (cfg in cfgs) {
        val files = dir.listFiles { f -> f.name.endsWith("_${cfg.key}.jsonl") }!!.sortedBy { it.name }
        val perTrip = JSONObject()
        val pastRides = ArrayList<List<Pair<Long, Long>>>()
        val pastMs = ArrayList<Long>()
        val pastBus = ArrayList<List<Pair<Double, Long>>>()
        val pastCells = ArrayList<Map<Long, Long>>()
        for (f in files) {
            val lines = f.readLines()
            val rows = lines.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.sortedBy { it.getLong("t") }
            val eta = MetroEta.build(pastRides)
            val ride = median(pastMs.takeLast(14))
            replayDay(rows, cfg, eta, ride, if (useHmm) MetroLine.learn(pastRides) else null,
                if (useKf && pastBus.isNotEmpty()) DistProfile(pastBus.takeLast(14)) else null,
                if (useCell) SurfaceCells.learn(pastCells) else null)?.let { perTrip.put(f.name.substringBefore('_'), it) }
            // 当天结束后才把当天加入「历史」，与在线学习的时序一致
            MetroEta.traceRide(lines) { it != null && it in cfg.metroTacs }?.let { pastRides += it }
            busSeries(rows, cfg)?.let { pastBus += it }
            busCells(rows, cfg)?.let { pastCells += it }
            learnedRide(rows, cfg)?.takeIf { it in 5 * 60_000L..60 * 60_000L }?.let { pastMs += it }
        }
        result.put(cfg.key, perTrip)
    }
    outF.writeText(result.toString(1))
}
