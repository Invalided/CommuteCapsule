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
import com.busnotice.commute.engine.Point
import com.busnotice.commute.engine.TripReview
import com.busnotice.commute.engine.TripTruth
import com.busnotice.commute.engine.Truth
import com.busnotice.commute.engine.TruthCfg
import com.busnotice.commute.engine.TruthLeg
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId

private val TZ: ZoneId = ZoneId.of("Asia/Shanghai")

private fun p(o: JSONObject?) = o?.let { Point(it.getDouble("lat"), it.getDouble("lng")) }
private fun ints(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getInt(it) }

fun loadScoreCfg(f: File): List<TruthCfg> {
    val a = JSONArray(f.readText())
    return (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        val t = o.optJSONObject("truth") ?: JSONObject()
        val legs = o.getJSONArray("legs").let { l -> (0 until l.length()).map { j ->
            val x = l.getJSONObject(j); TruthLeg(x.getBoolean("metro"), p(x.optJSONObject("board")), p(x.optJSONObject("alight")))
        } }
        val line = ints(t.optJSONArray("lineEnbs")).takeIf { it.size == 2 }?.let { (it[0]..it[1]).toSet() }
        val tacs = ints(o.getJSONArray("metroTacs")).toSet()
        TruthCfg(o.getString("key"), o.optString("name", o.getString("key")), o.getInt("fromHour"), o.getInt("toHour"), legs,
            { it in tacs }, line, ints(t.optJSONArray("originEnbs")).toSet(), ints(t.optJSONArray("termEnbs")), p(t.optJSONObject("arrivePoint")), TZ)
    }
}

private fun JSONObject.t() = getLong("t")
private fun mins(a: Long?, b: Long?): Double? = if (a == null || b == null || a == 0L || b == 0L) null else Math.round((a - b) / 6000.0) / 10.0

/** 一趟的各项误差：名称 → 分钟 */
typealias Marks = LinkedHashMap<String, Double?>

fun phoneMarks(cfg: TruthCfg, rows: List<JSONObject>, T: Truth): Marks =
    TripReview.nodes(cfg, rows, T).associateTo(Marks()) { it.label to it.deltaMin }

fun engineMarks(cfg: TruthCfg, evs: JSONArray, T: Truth): Marks {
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
    val dir = File(args[0])
    // 第 5 个参数为 auto 时，本线、起点站与终点站基站改由历史乘车自动学习（与 App 内行程回放一致），用于核对自动学习的结果
    val auto = args.getOrNull(4) == "auto"
    val cfgs = loadScoreCfg(File(args[1])).map { c ->
        if (!auto) return@map c
        val rides = dir.listFiles { f -> f.name.endsWith("_${c.key}.jsonl") }!!.sortedBy { it.name }
            .mapNotNull { com.busnotice.commute.MetroEta.traceRide(it.readLines()) { t -> t != null && c.isMetroTac(t) } }
        val ref = TripTruth.learnLine(rides)
        System.err.println("${c.name} 自动学习：${ref?.let { "本线 ${it.lineEnbs.size} 个，起点 ${it.originEnbs.sorted()}，终点 ${it.termEnbs}" } ?: "不足"}")
        c.copy(lineEnbs = ref?.lineEnbs, originEnbs = ref?.originEnbs.orEmpty(), termEnbs = ref?.termEnbs.orEmpty())
    }
    val eng = JSONObject(File(args[2]).readText()); val outF = File(args[3])
    val days = JSONArray(); val sum = JSONObject()
    for (cfg in cfgs) {
        val engTrip = eng.optJSONObject(cfg.key) ?: JSONObject()
        val phoneAll = LinkedHashMap<String, MutableList<Double?>>(); val engAll = LinkedHashMap<String, MutableList<Double?>>()
        val files = dir.listFiles { f -> f.name.endsWith("_${cfg.key}.jsonl") }!!.sortedBy { it.name }
        for (f in files) {
            val day = f.name.substringBefore('_')
            val rows = f.readLines().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.sortedBy { it.getLong("t") }
            val T = TripTruth.of(cfg, rows) ?: continue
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
