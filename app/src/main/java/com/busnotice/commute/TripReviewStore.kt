package com.busnotice.commute

import android.content.Context
import com.busnotice.commute.engine.LegSpec
import com.busnotice.commute.engine.Point
import com.busnotice.commute.engine.RerunHistory
import com.busnotice.commute.engine.ReviewNode
import com.busnotice.commute.engine.TripCfg
import com.busnotice.commute.engine.TripReview
import com.busnotice.commute.engine.TripTruth
import com.busnotice.commute.engine.TruthCfg
import com.busnotice.commute.engine.TruthLeg
import java.io.File

/**
 * 行程回放的数据来源：读取本机行程记录，生成当天时间轴。全部在本机完成，不上传任何数据。
 */
object TripReviewStore {
    /** 一天一条行程的回放结果 */
    data class Day(
        val day: String,
        /** 胶囊启动时刻 */
        val startAt: Long?,
        /** 参考进站、出站时刻；当天未识别出地下时段时为 null */
        val inAt: Long?,
        val outAt: Long?,
        val nodes: List<ReviewNode>,
        /** 是否得到参考答案 */
        val hasTruth: Boolean,
        /** 是否完成当前版本重跑 */
        val rerun: Boolean,
        /** 各段上车、下车的实测时刻（按行程段顺序）；缺失为 null */
        val legBoard: List<Long?> = emptyList(),
        val legAlight: List<Long?> = emptyList(),
        /** 到达目的地的时刻；未记录时为 null */
        val endAt: Long? = null,
        /** 到达公交站的参考时刻（由步数停止与位置静止推算）；未得出时为 null */
        val busStopAt: Long? = null,
        /** 记录中是否已有行程结束事件 */
        val ended: Boolean = true,
        /** 识别出的离开出发地（出门）时刻与依据；未识别时为 null */
        val departAt: Long? = null,
        val departBy: String? = null,
        /** 各段下车时刻的依据（[TripReview.By]），与 [legAlight] 一一对应 */
        val legAlightBy: List<String?> = emptyList(),
        /** 到达时刻的依据（[TripReview.By]）；到达缺失时为 null */
        val endBy: String? = null,
        /** 到达时刻缺失的原因（[TripReview.Missing]）与记录中断时最后一条记录的时刻 */
        val endMissing: String? = null,
        val cutAt: Long? = null,
    ) {
        /** 首个乘车相关时刻：到公交站、进地铁站、各段上车中最早者；均未记录时为 null */
        val firstMoveAt: Long? get() = firstMove(busStopAt, inAt, legBoard)
        /** 采用的离开时刻：识别出的离开时刻晚于首个乘车相关时刻超过 [DEPART_SLACK_MS] 时不采用（如进程中断恢复后误记的离开） */
        val departUsed: Long? get() = departAt?.takeIf { d -> firstMoveAt.let { it == null || d <= it + DEPART_SLACK_MS } }
        /** 「出门」所用时刻（时间轴、路线条、全程共用）：采用的离开时刻；否则取本趟启动时刻与首个乘车相关时刻中较早者 */
        val leaveAt: Long? get() = departUsed ?: listOfNotNull(startAt, firstMoveAt).minOrNull()
    }

    /** 离开时刻晚于首个乘车相关时刻的容差：参考进站时刻与步行判定之间的正常偏差 */
    private const val DEPART_SLACK_MS = 90_000L

    private fun firstMove(busStopAt: Long?, inAt: Long?, legBoard: List<Long?>): Long? = (listOf(busStopAt, inAt) + legBoard).filterNotNull().minOrNull()

    /** 「出门」节点的说明文字 */
    fun departNote(d: Day): String = if (d.departUsed == null) {
        (if (d.departAt != null) "记录的离开时刻晚于进站或上车，未采用" else "未识别离开") +
            if (d.leaveAt != null && d.leaveAt == d.startAt) "；取启动时刻" else "；取首个进站或上车时刻"
    } else "依据：" + when (d.departBy) {
        DepartDetector.BY_WIFI -> "Wi-Fi 断开后持续步行"
        DepartDetector.BY_MOVE -> "持续步行且位置移动"
        DepartDetector.BY_CELL -> "持续步行且基站变化"
        DepartDetector.BY_LEAVE_WIFI -> "出发地 Wi-Fi 断开并已走动"
        DepartDetector.BY_LEAVE_LOC -> "定位离开出发地范围"
        DepartDetector.BY_AWAY -> "启动时已不在出发地"
        else -> "离开出发地识别"
    }

    /** 下车节点的说明文字；[last] 为最后一段 */
    fun alightNote(by: String?, last: Boolean): String = when (by) {
        TripReview.By.REF_ARR -> "参考时刻 · 由终点站基站推算"
        TripReview.By.DETECT -> "手机判定"
        TripReview.By.BUS_SPEED -> "依据：车速降至步行，位于" + (if (last) "下车站" else "换乘站") + "附近"
        TripReview.By.GAP_NEAR -> "依据：乘车期间记录中断，取恢复后首个换乘站附近定位，实际下车不晚于此时刻"
        TripReview.By.RIDE_END -> "依据：定位到达下车站附近"
        else -> "下车时刻"
    }

    private fun placeName(by: String) = when (by.substringAfter(':', "")) { "HOME" -> "家"; "WORK" -> "公司"; else -> "目的地" }

    /** 到达节点的说明文字：到达时刻均为手机判定，无参考时刻 */
    fun endNote(by: String?): String = when {
        by == TripReview.By.DWELL -> "依据：下车后定位停留于同一处 · 无参考"
        by == TripReview.By.STILL -> "依据：记录中断前定位已停留，取停留开始时刻 · 无参考"
        by == TripReview.By.PLACE_ARRIVE -> "依据：在家或公司停留满 3 分钟 · 无参考"
        by?.startsWith(TripReview.By.PLACE_AT_ALIGHT) == true -> "依据：下车时已在${placeName(by)}范围内，取下车时刻 · 无参考"
        by?.startsWith(TripReview.By.PLACE) == true -> "依据：进入${placeName(by)}范围 · 无参考"
        else -> "到达目的地"
    }

    /** 到达时刻缺失时说明缺少什么 */
    fun endMissingText(d: Day): String = when (d.endMissing) {
        TripReview.Missing.CUT -> "下车后记录" + (d.cutAt?.let { "于 " + clock(it) + " " } ?: "") + "中断"
        TripReview.Missing.NO_ALIGHT -> "缺少最后一段的下车时刻"
        else -> "下车后未检测到停留，也未进入家或公司范围"
    }

    private fun clock(t: Long): String = java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
        .let { "%02d:%02d".format(it.hour, it.minute) }

    /** 进程内缓存：（行程、日期、记录文件长度）→ 结果；记录追加后自动失效 */
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Day>()

    /** 行程结束事件：到达后结束、手动结束、乘车结束后的末段记录结束 */
    private val END_EVENTS = setOf("finish", "stop", "user_end", "tail_end")

    private fun suffix(trip: Trip) = TripKeys.traceSuffix(trip.id)

    /** 该行程有记录的日期，最新在前 */
    fun days(ctx: Context, trip: Trip): List<String> =
        TraceStore.files(ctx).filter { it.name.endsWith(suffix(trip)) }.map { it.name.substringBefore('_') }.sortedDescending()

    private fun point(lat: Double, lng: Double) = if (lat.isNaN() || lng.isNaN()) null else Point(lat, lng)

    /** 由行程设置与已学到的地下区号构造参考答案所需的配置 */
    fun cfg(ctx: Context, trip: Trip): TruthCfg {
        val learner = MetroCells.load(ctx)
        val legs = trip.legs.map { l ->
            val board = l.candidates.firstOrNull { it.hasCoord() }?.let { point(it.lat, it.lng) }
            val alight = l.candidates.firstNotNullOfOrNull { point(it.alightLat, it.alightLng) }
            TruthLeg(l.isMetroOnly(), board, alight)
        }
        // 本线、起点站与终点站基站由该地铁段的历次乘车学习，用于推断列车开出与到站的参考时刻
        val mi = trip.legs.indexOfFirst { it.isMetroOnly() }
        val ref = if (mi < 0) null else runCatching {
            val single = trip.legs.count { it.isMetroOnly() } == 1
            TripTruth.learnLine(MetroCells.rides(ctx, TripKeys.legKey(trip.id, mi), if (single) ({ t: Int? -> learner.isMetroTac(t) }) else null))
        }.getOrNull()
        val from = ((trip.startMinute - trip.warmupMin).coerceAtLeast(0)) / 60
        val to = (trip.endMinute / 60 + 3).coerceAtMost(24)
        return TruthCfg(
            key = TripKeys.trip8(trip.id), name = trip.name, fromHour = from, toHour = to, legs = legs,
            isMetroTac = { learner.isMetroTac(it) }, arrivePoint = legs.lastOrNull()?.alight,
            lineEnbs = ref?.lineEnbs, originEnbs = ref?.originEnbs.orEmpty(), termEnbs = ref?.termEnbs.orEmpty(),
        )
    }

    /** 重跑所用的引擎配置，与在线判定一致：地铁段启用沿线 HMM，地面段启用卡尔曼滤波 */
    private fun rerunCfg(ctx: Context, trip: Trip, truth: TruthCfg): TripCfg {
        val learner = MetroCells.load(ctx)
        val legs = trip.legs.mapIndexed { i, l -> LegSpec(l.isMetroOnly(), truth.legs[i].board, truth.legs[i].alight, l.rideMin * 60_000L) }
        val learnPoint = if (legs.size > 1 && !legs[0].metro) legs[1].board else null
        return TripCfg(truth.key, truth.fromHour, truth.toHour, legs, { learner.isMetroTac(it) }, learnPoint)
    }

    /**
     * 用当前版本的判定引擎重跑当天：先按时间顺序用此前 [TraceStore.LEARN_DAYS] 天的记录学习，
     * 与在线学习的范围一致，不使用当天及之后的记录。
     */
    private fun rerun(ctx: Context, trip: Trip, truth: TruthCfg, day: String, rows: List<org.json.JSONObject>): Map<String, Long?>? = runCatching {
        val hist = RerunHistory(rerunCfg(ctx, trip, truth), hmm = true, kf = true, cell = false)
        val from = java.time.LocalDate.parse(day).minusDays(TraceStore.LEARN_DAYS).toString()
        days(ctx, trip).filter { it < day && it >= from }.sorted().forEach { d ->
            val lines = TraceStore.readLines(ctx, File(TraceStore.dir(ctx), d + suffix(trip)))
            hist.add(lines, TripReview.parse(lines))
        }
        hist.replay(rows)?.let { TripReview.rerunTimes(it) }
    }.getOrNull()

    /** 读取并计算一天的回放（含当前版本重跑）；无记录时返回 null。须在后台线程调用。 */
    fun load(ctx: Context, trip: Trip, day: String, withRerun: Boolean = true): Day? = compute(ctx, trip, day, cfg(ctx, trip), withRerun)

    /**
     * 近期汇总用：按日期批量计算，不做重跑（重跑需逐天回看历史，代价较高）。
     * 返回日期 → 结果，无记录的日期不出现。须在后台线程调用。
     */
    fun period(ctx: Context, trip: Trip, days: Collection<String>): Map<String, Day> {
        val have = days(ctx, trip).toSet()
        val cfg = cfg(ctx, trip)
        return days.filter { it in have }.mapNotNull { d -> runCatching { compute(ctx, trip, d, cfg, withRerun = false) }.getOrNull()?.let { d to it } }.toMap()
    }

    private fun compute(ctx: Context, trip: Trip, day: String, cfg: TruthCfg, withRerun: Boolean): Day? {
        val f = File(TraceStore.dir(ctx), day + suffix(trip))
        if (!f.exists()) return null
        val ck = "${trip.id}|$day|${f.length()}|$withRerun"
        cache[ck]?.let { return it }
        val rows = TripReview.parse(TraceStore.readLines(ctx, f))
        if (rows.isEmpty()) return null
        val tr = runCatching { TripTruth.of(cfg, rows) }.getOrNull()
        val re = if (withRerun) rerun(ctx, trip, cfg, day, rows) else null
        val ended = rows.any { it.optString("k") == "ev" && it.optString("e") in END_EVENTS }
        val nodes = TripReview.nodes(cfg, rows, tr).map { n -> re?.get(n.id)?.let { n.copy(rerunAt = it) } ?: n }.map { n ->
            // 公交上车影子判定：行程结束后用原始记录重跑，只用于对照，不改变节点的判定与参考时刻
            if (n.id != "bus_board" || !ended) n
            else runCatching { TripReview.busShadow(cfg, rows, tr, n.phoneAt) }.getOrNull()
                ?.let { (o, tap) -> n.copy(shadow = o, tapAt = tap) } ?: n
        }
        val lt = runCatching { TripReview.legTimes(cfg, rows, tr) }.getOrNull()
        // 启动与离开均限定在本趟：同一天先有误启动或已结束的另一趟时，不取其启动与离开
        val startAt = TripReview.tripStartAt(rows, firstMove(lt?.busStop, tr?.v?.get("in"), lt?.board.orEmpty()))
        val dep = TripReview.departIn(rows, startAt)
        return Day(day, startAt, tr?.v?.get("in"), tr?.v?.get("out"), nodes, tr != null, re != null,
            legBoard = lt?.board.orEmpty(), legAlight = lt?.alight.orEmpty(), endAt = lt?.end, busStopAt = lt?.busStop, ended = ended,
            departAt = dep?.first, departBy = dep?.second,
            legAlightBy = lt?.alightBy.orEmpty(), endBy = lt?.endBy,
            endMissing = if (lt == null) TripReview.Missing.NO_ALIGHT else lt.endMissing, cutAt = lt?.cutAt,
        ).also { cache[ck] = it }
    }
}

/** 逐项反馈：针对时间轴上的单个节点，只用于评估判定准确度，不修改任何行程设置 */
object ReviewFeedback {
    private const val PREFS = "review_feedback"

    /** 提醒类：早了 / 刚好 / 晚了 */
    const val EARLY = "early"
    const val OK = "ok"
    const val LATE = "late"
    /** 判定类：实际更早 / 实际更晚（准确沿用 [OK]） */
    const val BEFORE = "before"
    const val AFTER = "after"

    private fun key(trip: Trip, day: String, node: String) = "$day|${TripKeys.trip8(trip.id)}|$node"

    fun get(ctx: Context, trip: Trip, day: String, node: String): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key(trip, day, node), null)

    /** [value] 为 null 时撤回该节点的反馈 */
    fun set(ctx: Context, trip: Trip, day: String, node: String, value: String?) {
        val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (value == null) e.remove(key(trip, day, node)) else e.putString(key(trip, day, node), value)
        e.apply()
    }
}
