// 离线回放：把历史行程记录逐条喂给 engine 包中的判断逻辑，输出每天的决策序列（JSON）。
// 用法：java -cp ... ReplayKt <轨迹目录> <行程配置.json> <输出.json> [hmm][,kf][,cell][,rules]
// 带 hmm 时地铁段改用沿线 HMM；带 kf 时地面段换乘提醒改用卡尔曼滤波；带 cell 时地面段另用基站锚点；
// 带 rules 时地铁上车不使用学到的基站序列，只用定位、磁场与时间规则。
// 模型均只由当天之前的记录学习。
import com.busnotice.commute.engine.LegSpec
import com.busnotice.commute.engine.Point
import com.busnotice.commute.engine.RerunHistory
import com.busnotice.commute.engine.TripCfg
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId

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
        TripCfg(o.getString("key"), o.getInt("fromHour"), o.getInt("toHour"), legs, { it in tacs }, point(o.optJSONObject("learnPoint")),
            ZoneId.of("Asia/Shanghai"))
    }
}


fun main(args: Array<String>) {
    val dir = File(args[0]); val cfgs = loadCfg(File(args[1])); val outF = File(args[2]); val modes = args.getOrNull(3)?.split(',')?.toSet() ?: emptySet()
    val result = JSONObject()
    for (cfg in cfgs) {
        val files = dir.listFiles { f -> f.name.endsWith("_${cfg.key}.jsonl") }!!.sortedBy { it.name }
        val perTrip = JSONObject()
        val hist = RerunHistory(cfg, "hmm" in modes, "kf" in modes, "cell" in modes, board = "rules" !in modes)
        for (f in files) {
            val lines = f.readLines()
            val rows = lines.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.sortedBy { it.getLong("t") }
            hist.replay(rows)?.let { perTrip.put(f.name.substringBefore('_'), it) }
            // 当天结束后才把当天加入「历史」，与在线学习的时序一致
            hist.add(lines, rows)
        }
        result.put(cfg.key, perTrip)
    }
    outF.writeText(result.toString(1))
}
