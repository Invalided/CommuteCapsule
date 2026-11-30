// 离线回放打分：从原始记录推出每趟的标准答案，再给回放引擎的判定与手机当时的实际判定分别计算误差。
// 用法：java -cp ... ScoreKt <轨迹目录> <行程配置.json> <回放输出.json> <评分输出.json>
//
// 标准答案独立于任何判定逻辑，只取原始信号：
//   进站     = 连续地下区号时段的开始
//   列车开出 = 地下沿线基站首次离开起点站基站集合（无基站序列时，按首个远离起点站 2 公里的定位倒推）
//   到站     = 首次出现终点站基站
//   出站     = 地下时段后首个地面区号；其次为出站口 500 米内的定位；再次为出站刷卡
//   公交上车 = 连续两条 GPS 车速不低于 4 m/s
//   到达地点 = 首个进入目标点 300 米内的定位
// 误差为「判定时刻 − 标准答案」（分钟）；提醒为提前量「标准答案 − 提醒时刻」，负数即晚到。
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

private val TZ: ZoneId = ZoneId.of("Asia/Shanghai")
private const val MIN = 60_000L

data class P(val lat: Double, val lng: Double)
data class Leg(val metro: Boolean, val board: P?, val alight: P?)
data class Cfg(
    val key: String, val name: String, val fromHour: Int, val toHour: Int, val legs: List<Leg>, val tacs: Set<Int>,
    val lineEnbs: IntRange?, val originEnbs: Set<Int>, val termEnbs: List<Int>, val arrivePoint: P?,
)

private fun p(o: JSONObject?) = o?.let { P(it.getDouble("lat"), it.getDouble("lng")) }
private fun ints(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getInt(it) }

fun loadScoreCfg(f: File): List<Cfg> {
    val a = JSONArray(f.readText())
    return (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        val t = o.optJSONObject("truth") ?: JSONObject()
        val legs = o.getJSONArray("legs").let { l -> (0 until l.length()).map { j ->
            val x = l.getJSONObject(j); Leg(x.getBoolean("metro"), p(x.optJSONObject("board")), p(x.optJSONObject("alight")))
        } }
        val line = ints(t.optJSONArray("lineEnbs")).takeIf { it.size == 2 }?.let { it[0]..it[1] }
        Cfg(o.getString("key"), o.optString("name", o.getString("key")), o.getInt("fromHour"), o.getInt("toHour"), legs,
            ints(o.getJSONArray("metroTacs")).toSet(), line, ints(t.optJSONArray("originEnbs")).toSet(),
            ints(t.optJSONArray("termEnbs")), p(t.optJSONObject("arrivePoint")))
    }
}

private fun dist(a: Double, b: Double, c: Double, d: Double): Double {
    val x = Math.toRadians(d - b) * Math.cos(Math.toRadians((a + c) / 2)); val y = Math.toRadians(c - a)
    return 6371000 * Math.hypot(x, y)
}
private fun JSONObject.t() = getLong("t")
private fun nrTac(r: JSONObject): Int? {
    val cs = r.optJSONArray("cells") ?: return null
    for (i in 0 until cs.length()) { val c = cs.getJSONObject(i); if (c.optString("type") == "nr") return if (c.has("tac")) c.getInt("tac") else null }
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

/** 连续地下时段：[开始, 最后一个地下样本, 之后首个地面样本或 null] */
private fun metroRuns(rows: List<JSONObject>, tacs: Set<Int>): List<LongArray> {
    val runs = ArrayList<LongArray>(); var cur: LongArray? = null; val NONE = -1L
    for (r in rows) {
        if (r.optString("k") != "cell") continue
        val tac = nrTac(r) ?: continue
        val t = r.t()
        if (tac in tacs) {
            val c = cur
            if (c != null && c[2] == NONE && t - c[1] <= 12 * MIN) c[1] = t
            else if (c != null && c[2] != NONE && t - c[2] <= MIN) { c[1] = t; c[2] = NONE }
            else { if (c != null) runs += c; cur = longArrayOf(t, t, NONE) }
        } else cur?.let { if (it[2] == NONE) it[2] = t }
    }
    cur?.let { runs += it }
    val m = ArrayList<LongArray>()
    for (r in runs) {
        val last = m.lastOrNull()
        if (last != null && r[0] - (if (last[2] != NONE) last[2] else last[1]) < 4 * MIN) { last[1] = r[1]; last[2] = r[2] } else m += r
    }
    return m.filter { it[1] - it[0] >= 5 * MIN }
}

private fun sustainedSpeed(fx: List<JSONObject>, after: Long, before: Long?, v: Double = 4.0): Long? {
    val g = fx.filter { it.optString("p") == "gps" && it.t() > after && (before == null || it.t() < before) && !it.isNull("spd") && it.has("spd") }
    for (i in 0 until g.size - 1) {
        val a = g[i]; val b = g[i + 1]
        if (a.getDouble("spd") >= v && b.getDouble("spd") >= v && b.t() - a.t() <= 2 * MIN) return a.optLong("ft", a.t())
    }
    return null
}
private fun firstNear(fx: List<JSONObject>, pt: P, after: Long, rad: Double, before: Long? = null, acc: Double = 100.0): Long? =
    fx.firstOrNull { it.t() > after && (before == null || it.t() < before) && it.optDouble("acc", 9999.0) <= acc &&
        dist(it.getDouble("lat"), it.getDouble("lng"), pt.lat, pt.lng) <= rad }?.let { it.optLong("ft", it.t()) }
private fun firstAway(fx: List<JSONObject>, pt: P, after: Long, before: Long, gap: Double = 2000.0): Long? {
    for (r in fx) {
        val ft = r.optLong("ft", r.t()); val acc = r.optDouble("acc", 9999.0)
        val d = dist(r.getDouble("lat"), r.getDouble("lng"), pt.lat, pt.lng)
        if (ft in (after + 1) until before && acc <= 1000 && d - acc > gap) return (ft - d / 9 * 1000).toLong()
    }
    return null
}

class Truth(val v: MutableMap<String, Long?> = HashMap(), val src: MutableMap<String, String> = HashMap())

fun truth(cfg: Cfg, rows: List<JSONObject>): Truth? {
    val mi = cfg.legs.indexOfFirst { it.metro }; if (mi < 0) return null
    val metro = cfg.legs[mi]
    val fx = rows.filter { it.optString("k") == "loc" }
    val runs = metroRuns(rows, cfg.tacs).filter { Instant.ofEpochMilli(it[0]).atZone(TZ).hour.let { h -> h >= cfg.fromHour && h < cfg.toHour } }
    val run = runs.maxByOrNull { it[1] - it[0] } ?: return null
    val T = Truth()
    T.v["in"] = run[0]
    // 出站
    var out: Long? = null
    if (run[2] >= 0) { out = run[2]; T.src["out"] = "基站" }
    else {
        out = metro.alight?.let { firstNear(fx, it, run[1], 500.0, run[1] + 20 * MIN) }
        if (out != null) T.src["out"] = "定位"
        else rows.firstOrNull { it.optString("k") == "ev" && it.optString("e") == "transit" && it.optString("kind") == "TAP" &&
            it.optLong("at") > run[1] - 5 * MIN && it.optLong("at") < run[1] + 20 * MIN && it.optLong("at") > run[0] + 5 * MIN }
            ?.let { out = it.getLong("at"); T.src["out"] = "刷卡" }
    }
    T.v["out"] = out
    // 开出与到站
    var dep: Long? = null; var arr: Long? = null
    cfg.lineEnbs?.let { line ->
        val seq = ArrayList<Pair<Int, Long>>()
        for (r in rows) if (r.optString("k") == "cell" && r.t() in run[0]..run[1] && nrTac(r) in cfg.tacs) {
            val e = lteEnb(r); if (e != null && e in line && (seq.isEmpty() || seq.last().first != e)) seq += e to r.t()
        }
        dep = seq.firstOrNull { it.first !in cfg.originEnbs }?.second
        dep?.let { d -> for (term in cfg.termEnbs) { arr = seq.firstOrNull { it.first == term && it.second > d }?.second; if (arr != null) break } }
    }
    if (dep != null) T.src["dep"] = "基站" else { dep = metro.board?.let { firstAway(fx, it, run[0], run[1]) }; if (dep != null) T.src["dep"] = "定位" }
    T.v["dep"] = dep; T.v["arr"] = arr
    if (mi > 0) {
        // 地面段在前：公交上车与到达换乘点
        val bb = sustainedSpeed(fx, run[0] - 60 * MIN, run[0]); T.v["bus_board"] = bb
        T.v["xfer_arr"] = metro.board?.let { firstNear(fx, it, bb ?: (run[0] - 60 * MIN), 300.0, run[0] + MIN) }
    } else if (cfg.legs.size > 1) {
        val from = out ?: run[1]
        val bb = sustainedSpeed(fx, from, from + 90 * MIN); T.v["bus_board"] = bb
        T.v["home_near"] = cfg.arrivePoint?.let { firstNear(fx, it, bb ?: run[1], 300.0) }
    }
    return T
}

private fun mins(a: Long?, b: Long?): Double? = if (a == null || b == null || a == 0L || b == 0L) null else Math.round((a - b) / 6000.0) / 10.0

/** 一趟的各项误差：名称 → 分钟 */
typealias Marks = LinkedHashMap<String, Double?>

fun phoneMarks(cfg: Cfg, rows: List<JSONObject>, T: Truth): Marks {
    val tin = T.v["in"]!!
    val es = rows.filter { it.optString("k") == "ev" && it.t() in (tin - 100 * MIN)..(tin + 150 * MIN) }
    fun first(name: String, f: (JSONObject) -> Boolean = { true }) = es.firstOrNull { it.optString("e") == name && f(it) }
    fun board(leg: Int) = first("boarded") { it.optInt("leg", -1) == leg }?.let { it.optLong("at").takeIf { a -> a > 0 } ?: it.t() }
    val m = Marks(); val mi = cfg.legs.indexOfFirst { it.metro }
    if (mi > 0) {
        m["公交上车"] = mins(board(0), T.v["bus_board"])
        m["换乘提醒"] = mins(T.v["xfer_arr"], first("transfer_alert")?.t())
        m["地铁上车"] = mins(board(1), T.v["dep"])
        val al = es.firstOrNull { it.optString("e") == "alert" && it.optString("title").startsWith("快到") && it.t() > tin && !it.optString("title").contains('·') }
        m["到站提醒"] = mins(T.v["arr"], al?.t())
    } else {
        m["地铁上车"] = mins(board(0), T.v["dep"])
        m["换乘提醒"] = mins(T.v["arr"], first("transfer_alert")?.t())
        m["下车判定"] = mins(first("alight_detect")?.optLong("at"), T.v["arr"])
        m["公交上车"] = mins(board(1), T.v["bus_board"])
        m["到家提醒"] = mins(T.v["home_near"], first("arrive_alert")?.t())
    }
    return m
}

fun engineMarks(cfg: Cfg, evs: JSONArray, T: Truth): Marks {
    val list = (0 until evs.length()).map { evs.getJSONObject(it) }
    fun first(name: String, f: (JSONObject) -> Boolean = { true }) = list.firstOrNull { it.optString("e") == name && f(it) }
    val m = Marks(); val mi = cfg.legs.indexOfFirst { it.metro }
    m["地铁上车"] = mins(first("boarded") { it.optJSONObject("d")?.optString("by") == "metro" }?.optLong("at"), T.v["dep"])
    m["换乘提醒"] = mins(if (mi > 0) T.v["xfer_arr"] else T.v["arr"], first("transfer_alert")?.t())
    if (mi == 0) m["下车判定"] = mins(first("alight_detect")?.optLong("at"), T.v["arr"])
    return m
}

private val ALERTS = setOf("换乘提醒", "到站提醒", "到家提醒")
/** 提前超过此分钟数的提醒计为过早 */
private const val EARLY_MIN = 5.0

/** 汇总：样本数、缺失数、绝对误差中位数与 P90；提醒另计提前量中位数、晚到次数与过早次数 */
fun summary(name: String, xs: List<Double?>): JSONObject {
    val v = xs.filterNotNull(); val a = v.map { Math.abs(it) }.sorted(); val s = v.sorted()
    fun q(l: List<Double>, p: Double) = if (l.isEmpty()) null else l[minOf(l.size - 1, (p * l.size).toInt())]
    val o = JSONObject().put("n", v.size).put("missing", xs.size - v.size)
    if (name in ALERTS) o.put("leadMedian", q(s, 0.5)).put("late", v.count { it < 0 }).put("early", v.count { it > EARLY_MIN })
    else o.put("absMedian", q(a, 0.5)).put("absP90", q(a, 0.9))
    return o
}

fun main(args: Array<String>) {
    val dir = File(args[0]); val cfgs = loadScoreCfg(File(args[1])); val eng = JSONObject(File(args[2]).readText()); val outF = File(args[3])
    val days = JSONArray(); val sum = JSONObject()
    for (cfg in cfgs) {
        val engTrip = eng.optJSONObject(cfg.key) ?: JSONObject()
        val phoneAll = LinkedHashMap<String, MutableList<Double?>>(); val engAll = LinkedHashMap<String, MutableList<Double?>>()
        val files = dir.listFiles { f -> f.name.endsWith("_${cfg.key}.jsonl") }!!.sortedBy { it.name }
        for (f in files) {
            val day = f.name.substringBefore('_')
            val rows = f.readLines().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.sortedBy { it.t() }
            val T = truth(cfg, rows) ?: continue
            val ph = phoneMarks(cfg, rows, T)
            val en = engTrip.optJSONArray(day)?.let { engineMarks(cfg, it, T) } ?: Marks()
            ph.forEach { (k, v) -> phoneAll.getOrPut(k) { ArrayList() } += v }
            en.forEach { (k, v) -> engAll.getOrPut(k) { ArrayList() } += v }
            days.put(JSONObject().put("day", day).put("trip", cfg.name).put("phone", JSONObject(ph as Map<*, *>)).put("engine", JSONObject(en as Map<*, *>))
                .put("truthSource", JSONObject(T.src as Map<*, *>)))
        }
        sum.put(cfg.name, JSONObject()
            .put("phone", JSONObject().also { o -> phoneAll.forEach { (k, v) -> o.put(k, summary(k, v)) } })
            .put("engine", JSONObject().also { o -> engAll.forEach { (k, v) -> o.put(k, summary(k, v)) } }))
    }
    outF.writeText(JSONObject().put("summary", sum).put("days", days).toString(1))
    // 终端成绩单：每条行程每项指标一行，手机实际与回放引擎并列
    for (trip in sum.keys()) {
        val s = sum.getJSONObject(trip); println("== $trip ==")
        val ph = s.getJSONObject("phone"); val en = s.getJSONObject("engine")
        for (k in ph.keys()) {
            fun fmt(o: JSONObject?) = when {
                o == null -> "—"
                o.has("late") -> "提前中位 ${o.opt("leadMedian")} 分 · 晚到 ${o.getInt("late")} · 过早 ${o.getInt("early")} · 缺 ${o.getInt("missing")} / ${o.getInt("n") + o.getInt("missing")}"
                else -> "误差中位 ${o.opt("absMedian")} 分 · P90 ${o.opt("absP90")} 分 · 缺 ${o.getInt("missing")} / ${o.getInt("n") + o.getInt("missing")}"
            }
            println("  ${k.padEnd(5, '　')} 手机：${fmt(ph.optJSONObject(k))}")
            if (en.has(k)) println("  ${"".padEnd(5, '　')} 回放：${fmt(en.optJSONObject(k))}")
        }
    }
}
