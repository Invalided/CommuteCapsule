package com.busnotice.commute

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 按历史到站记录（traces 目录下每天的 _bus.jsonl 里的 bus_arr）学出每个站的「时刻表」。
 * 晚上的公交往往很准点（实测：换乘站那条线连续两周都在同一个两三分钟的区间里到），
 * 实时接口说「无车」时，用它给出「下一班约 HH:mm」，并把倒计时交给系统走——进程被冻住也照样对。
 * 只用于显示，不触发「该走了 / 快跑」提醒。
 */
object BusTimetable {
    data class Pred(val atMs: Long, val loMin: Int, val hiMin: Int, val days: Int) {
        fun mid(): Int = java.time.Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()).let { it.hour * 60 + it.minute }
    }

    private const val LOOKBACK_DAYS = 28L
    private const val MIN_DAYS = 3
    private const val MAX_SPREAD_MIN = 6
    private const val MAX_AHEAD_MIN = 70
    /** 窄窗凑不够天数时放宽到的窗宽（分钟），此时须覆盖至少一半的天数 */
    private const val WIDE_SPREAD_MIN = 12

    /** key → (日期 → 当天到站时刻（分钟）列表) */
    private var cache: Map<String, Map<LocalDate, List<Int>>> = emptyMap()
    private var cacheDay: LocalDate? = null

    @Synchronized
    private fun load(ctx: Context): Map<String, Map<LocalDate, List<Int>>> {
        val today = LocalDate.now()
        if (cacheDay == today) return cache
        val zone = ZoneId.systemDefault()
        val out = HashMap<String, HashMap<LocalDate, MutableList<Int>>>()
        val dir = File(ctx.filesDir, "traces")
        val from = today.minusDays(LOOKBACK_DAYS)
        dir.listFiles { f -> f.name.endsWith("_bus.jsonl") }?.forEach { f ->
            val d = runCatching { LocalDate.parse(f.name.take(10)) }.getOrNull() ?: return@forEach
            if (d < from || d >= today) return@forEach
            TraceStore.readLines(ctx, f).forEach { line ->
                if (!line.contains("\"bus_arr\"")) return@forEach
                val o = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                val est = o.optLong("est"); val k = o.optString("key")
                if (est <= 0 || k.isEmpty()) return@forEach
                val t = Instant.ofEpochMilli(est).atZone(zone)
                out.getOrPut(k) { HashMap() }.getOrPut(t.toLocalDate()) { mutableListOf() }.add(t.hour * 60 + t.minute)
            }
        }
        cache = out.mapValues { (_, m) -> m.mapValues { (_, l) -> l.sorted() } }
        cacheDay = today
        return cache
    }

    /** 现在之后的下一班（同类日子：工作日 / 周末分开）；历史不够准、不够多就返回 null */
    fun predict(ctx: Context, key: String, now: Long = System.currentTimeMillis()): Pred? = runCatching {
        val byDay = load(ctx)[key] ?: return null
        val zone = ZoneId.systemDefault()
        val t = Instant.ofEpochMilli(now).atZone(zone)
        val p = predictFrom(byDay, t.toLocalDate(), t.hour * 60 + t.minute) ?: return null
        Pred(t.toLocalDate().atStartOfDay(zone).plusMinutes(p.mid.toLong()).toInstant().toEpochMilli(), p.lo, p.hi, p.days)
    }.getOrNull()

    /**
     * 纯计算，方便单测：返回 (中位分钟, 最早, 最晚, 天数)。
     *
     * 每个同类日子取「现在之后的第一班」，在这些时刻中找最早的一个时间窗，要求窗内天数达到门槛：
     * 先按 [MAX_SPREAD_MIN] 宽的窗、至少三分之一的天数；不满足时放宽到 [WIDE_SPREAD_MIN]、至少一半的天数。
     * 个别天的异常早到（数据源误报、加班车）只占少数，凑不够门槛，不会挡住多数天落在的那一班。
     */
    fun predictFrom(byDay: Map<LocalDate, List<Int>>, today: LocalDate, nowMin: Int): Pred4? {
        val weekend = today.dayOfWeek.value >= 6
        val next = byDay.filterKeys { it < today && (it.dayOfWeek.value >= 6) == weekend }.values
            .mapNotNull { l -> l.firstOrNull { it >= nowMin - 1 }?.takeIf { it - nowMin <= MAX_AHEAD_MIN } }
            .sorted()
        if (next.size < MIN_DAYS) return null
        return earliestWindow(next, MAX_SPREAD_MIN, maxOf(MIN_DAYS, (next.size + 2) / 3))
            ?: earliestWindow(next, WIDE_SPREAD_MIN, maxOf(MIN_DAYS, (next.size + 1) / 2))
    }

    /** 已排序的时刻中，最早一个宽 [spread] 分钟、至少含 [need] 个时刻的窗；没有则返回 null */
    private fun earliestWindow(sorted: List<Int>, spread: Int, need: Int): Pred4? {
        for (i in sorted.indices) {
            val w = sorted.subList(i, sorted.size).takeWhile { it - sorted[i] <= spread }
            if (w.size >= need) return Pred4(w[w.size / 2], w.first(), w.last(), w.size)
        }
        return null
    }

    data class Pred4(val mid: Int, val lo: Int, val hi: Int, val days: Int)

    fun hhmm(min: Int) = String.format("%02d:%02d", min / 60, min % 60)
}
