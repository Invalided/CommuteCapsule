package com.busnotice.commute.engine

import org.json.JSONObject
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * 公交上车的影子判定：与现有判定并排记录、对比，不参与任何判定、提醒或阈值。
 *
 * 规则：以 GPS 持续起步（连续两条车速不低于 4 m/s 的 GPS 定位）为上限，向前回溯 20 分钟，
 * 取最后一次「上车动作」的时刻。上车动作为一个 8 秒窗口内满足下列任一条件：
 *   - 步频不低于每秒 0.3 步（累计步数 10 秒差分）；
 *   - 重力方向的逐行夹角均值不低于 10 度（掏出手机刷卡、上台阶时的姿态转动）。
 * 防护：
 *   - 只在起步之前（至多晚 10 秒，抵消定位时刻的滞后）查找；未见 GPS 持续起步时以手机判定时刻为上限；
 *   - 动作须成簇：前后 10 秒内至少 3 个动作窗口，车内单次掏手机等孤立动作不计；
 *   - 已知上车站坐标时，动作时刻前后 90 秒内最近一条精度 100 米以内的定位须在上车站 300 米以内。
 * 输入只使用行程记录中已有的 2 秒加速度汇总行（含重力均值）、累计步数、磁场汇总行与定位，不新增采集。
 */
object BusBoardShadow {
    /** 2 秒加速度汇总行：t 为窗口结束时刻，g 为重力均值，sd 为线性加速度幅值的标准差 */
    data class Acc(val t: Long, val gx: Double, val gy: Double, val gz: Double, val sd: Double)

    /** 累计步数 */
    data class Step(val t: Long, val n: Long)

    /** 2 秒磁场汇总行：幅值标准差（μT），仅作依据说明，不参与判定 */
    data class Mag(val t: Long, val msd: Double)

    /** 定位：t 为定位自身时刻，gps 为是否 GPS 定位 */
    data class Fix(val t: Long, val lat: Double, val lng: Double, val acc: Double, val gps: Boolean, val spd: Double?)

    data class Input(val acc: List<Acc>, val steps: List<Step>, val mag: List<Mag>, val fixes: List<Fix>)

    /** 判定结果。[turnDeg] 为动作窗口的重力方向变化（度/2 秒），[stepRate] 为步频（步/秒，无步数记录时为 null） */
    data class Result(
        val at: Long,
        val by: String,
        val anchor: Long,
        val anchorBy: String,
        val turnDeg: Double,
        val stepRate: Double?,
        /** 前后 10 秒内的动作窗口数 */
        val actions: Int,
        /** 前后 10 秒内磁场幅值标准差的最大值（μT）；无磁场记录时为 null */
        val magSd: Double?,
        /** 动作时刻附近定位到上车站的距离（米）；无上车站坐标或无定位时为 null */
        val stopM: Int?,
    )

    /** [result] 与 [miss] 二者有且仅有一个非空 */
    data class Outcome(val result: Result?, val miss: String?)

    /** 动作类型 */
    const val BY_WALK = "walk"
    const val BY_TURN = "turn"
    const val BY_WALK_TURN = "walk_turn"

    /** 回溯上限的来源：GPS 持续起步、手机判定 */
    const val ANCHOR_GPS = "gps"
    const val ANCHOR_PHONE = "phone"

    /** 未判出的原因：无上限时刻、加速度记录不足、未见成簇的上车动作 */
    const val MISS_ANCHOR = "no_anchor"
    const val MISS_DATA = "no_data"
    const val MISS_ACTION = "no_action"

    const val LOOKBACK_MS = 20 * 60_000L
    const val AFTER_ANCHOR_MS = 10_000L
    private const val MIN_ROWS = 20
    private const val STEP_RATE = 0.3
    private const val TURN_DEG = 10.0
    private const val CLUSTER_MS = 10_000L
    private const val CLUSTER_MIN = 3
    private const val ROW_GAP_MS = 3_000L
    private const val WIN_MS = 7_000L
    private const val CENTER_MS = 4_000L
    private const val STEP_DIFF_MS = 10_000L
    private const val FIX_NEAR_MS = 90_000L
    private const val FIX_ACC_M = 100.0
    private const val STOP_RADIUS_M = 300.0
    private const val MOVE_SPEED = 4.0
    private const val MOVE_PAIR_MS = 2 * 60_000L

    /** [from] 之后、[until] 之前首对连续两条车速不低于 4 m/s 的 GPS 定位中前一条的时刻 */
    fun gpsMove(fixes: List<Fix>, from: Long, until: Long): Long? {
        val g = fixes.filter { it.gps && it.spd != null && it.t > from && it.t < until }.sortedBy { it.t }
        for (i in 0 until g.size - 1) {
            val a = g[i]; val b = g[i + 1]
            if (a.spd!! >= MOVE_SPEED && b.spd!! >= MOVE_SPEED && b.t - a.t <= MOVE_PAIR_MS) return a.t
        }
        return null
    }

    /**
     * 在 [from] 至 [until] 之间判定公交上车时刻。[phoneAt] 为现有判定时刻，未见 GPS 持续起步时作为回溯上限；
     * [stop] 为上车站坐标，未知时不做位置防护。
     */
    fun locate(input: Input, from: Long, until: Long, phoneAt: Long?, stop: Point?): Outcome {
        val move = gpsMove(input.fixes, from, until)
        val anchor = move ?: phoneAt?.takeIf { it in from..until } ?: return Outcome(null, MISS_ANCHOR)
        val anchorBy = if (move != null) ANCHOR_GPS else ANCHOR_PHONE
        val lo = maxOf(from, anchor - LOOKBACK_MS)
        val hi = anchor + AFTER_ANCHOR_MS
        // 多取窗口长度的前导行，使首个候选的 8 秒窗口完整
        val rows = input.acc.filter { it.t in (lo + CENTER_MS - WIN_MS - ROW_GAP_MS)..(hi + CENTER_MS) }.sortedBy { it.t }
        val ang = DoubleArray(rows.size) { Double.NaN }
        for (i in 1 until rows.size) if (rows[i].t - rows[i - 1].t <= ROW_GAP_MS) ang[i] = angle(rows[i - 1], rows[i])
        val steps = input.steps.sortedBy { it.t }
        val cands = ArrayList<Cand>()
        for (i in rows.indices) {
            val c = rows[i].t - CENTER_MS
            if (c < lo || c > hi) continue
            var s = 0.0; var k = 0
            var j = i
            while (j >= 0 && rows[i].t - rows[j].t <= WIN_MS) { if (!ang[j].isNaN()) { s += ang[j]; k++ }; j-- }
            val turn = if (k > 0) s / k else 0.0
            val rate = stepRate(steps, rows[i].t)
            val walk = rate != null && rate >= STEP_RATE
            val turned = turn >= TURN_DEG
            cands += Cand(c, turn, rate, walk || turned, when { walk && turned -> BY_WALK_TURN; walk -> BY_WALK; else -> BY_TURN })
        }
        if (cands.size < MIN_ROWS) return Outcome(null, MISS_DATA)
        val near = input.fixes.filter { it.acc <= FIX_ACC_M }
        for (i in cands.indices.reversed()) {
            val c = cands[i]
            if (!c.act) continue
            val n = cands.count { it.act && Math.abs(it.t - c.t) <= CLUSTER_MS }
            if (n < CLUSTER_MIN) continue
            val dist = stop?.let { p ->
                near.filter { Math.abs(it.t - c.t) <= FIX_NEAR_MS }.minByOrNull { Math.abs(it.t - c.t) }
                    ?.let { Dist.m(it.lat, it.lng, p.lat, p.lng) }
            }
            if (dist != null && dist > STOP_RADIUS_M) continue
            val msd = input.mag.filter { Math.abs(it.t - c.t) <= CLUSTER_MS }.maxOfOrNull { it.msd }
            return Outcome(Result(c.t, c.by, anchor, anchorBy, c.turn, c.rate, n, msd, dist?.toInt()), null)
        }
        return Outcome(null, MISS_ACTION)
    }

    private class Cand(val t: Long, val turn: Double, val rate: Double?, val act: Boolean, val by: String)

    private fun angle(a: Acc, b: Acc): Double {
        val na = sqrt(a.gx * a.gx + a.gy * a.gy + a.gz * a.gz)
        val nb = sqrt(b.gx * b.gx + b.gy * b.gy + b.gz * b.gz)
        if (na < 1e-6 || nb < 1e-6) return Double.NaN
        val c = ((a.gx * b.gx + a.gy * b.gy + a.gz * b.gz) / (na * nb)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(c))
    }

    /** 累计步数线性插值；[t] 或 t − 10 秒超出记录范围时为 null */
    private fun stepAt(st: List<Step>, t: Long): Double? {
        if (st.isEmpty() || t < st.first().t || t > st.last().t) return null
        var lo = 0; var hi = st.size - 1
        while (hi - lo > 1) { val m = (lo + hi) / 2; if (st[m].t <= t) lo = m else hi = m }
        val a = st[lo]; val b = st[hi]
        if (b.t == a.t) return a.n.toDouble()
        return a.n + (b.n - a.n) * (t - a.t).toDouble() / (b.t - a.t)
    }

    private fun stepRate(st: List<Step>, t: Long): Double? {
        val n1 = stepAt(st, t) ?: return null
        val n0 = stepAt(st, t - STEP_DIFF_MS) ?: return null
        return (n1 - n0) / (STEP_DIFF_MS / 1000.0)
    }

    /** 由行程记录行（JSONL 解析结果）提取输入 */
    fun input(rows: List<JSONObject>): Input {
        val acc = ArrayList<Acc>(); val steps = ArrayList<Step>(); val mag = ArrayList<Mag>(); val fixes = ArrayList<Fix>()
        for (r in rows) when (r.optString("k")) {
            "acc" -> if (r.has("gx") && r.has("gy") && r.has("gz"))
                acc += Acc(r.optLong("ts", r.getLong("t")), r.getDouble("gx"), r.getDouble("gy"), r.getDouble("gz"), r.optDouble("sd", 0.0))
            "step" -> steps += Step(r.optLong("ts", r.getLong("t")), r.optLong("n"))
            "env" -> if (r.has("msd")) mag += Mag(r.optLong("ts", r.getLong("t")), r.getDouble("msd"))
            "loc" -> if (r.has("lat") && r.has("lng")) fixes += Fix(r.optLong("ft", r.getLong("t")), r.getDouble("lat"), r.getDouble("lng"),
                r.optDouble("acc", 9999.0), r.optString("p") == "gps", if (r.has("spd") && !r.isNull("spd")) r.getDouble("spd") else null)
        }
        return Input(acc, steps, mag, fixes)
    }
}
