package com.busnotice.commute

import android.content.Context
import java.time.LocalDate

/**
 * 法定节假日与调休上班日（中国大陆，依据国务院办公厅每年发布的节假日安排通知）。
 *
 * 开启「按法定节假日调整」时：法定节假日不自动启动；调休上班日按工作日处理。
 * 未收录的年份不做调整，仍按行程所选的星期几执行。
 */
object WorkCalendar {
    private const val PREFS = "work_calendar"
    private const val KEY_ENABLED = "holiday_adjust"

    /** 工作日对应的星期位：周一至周五 */
    private const val WEEKDAY_BITS = 0b0011111

    private data class Year(val holidays: Set<LocalDate>, val workdays: Set<LocalDate>)

    private fun range(y: Int, m: Int, from: Int, to: Int) = (from..to).map { LocalDate.of(y, m, it) }
    private fun day(y: Int, m: Int, d: Int) = LocalDate.of(y, m, d)

    /** 国办发明电〔2026〕10号（2026-11-05 发布） */
    private val Y2027 = Year(
        holidays = (
            range(2027, 1, 1, 3) +
                range(2027, 2, 5, 13) +
                range(2027, 4, 3, 5) +
                range(2027, 5, 1, 5) +
                listOf(day(2027, 6, 9), day(2027, 9, 15)) +
                range(2027, 10, 1, 7)
            ).toSet(),
        workdays = setOf(
            day(2027, 1, 31), day(2027, 2, 14), day(2027, 5, 8), day(2027, 9, 26), day(2027, 10, 9),
        ),
    )

    private val years: Map<Int, Year> = mapOf(2027 to Y2027)

    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    /** 切换后重新安排各行程的闹钟与采样 */
    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        Scheduler.rescheduleAll(ctx)
    }

    /** 已收录的年份，升序 */
    fun coveredYears(): List<Int> = years.keys.sorted()

    /** 是否收录了该年份的安排 */
    fun covers(year: Int): Boolean = year in years

    fun isHoliday(date: LocalDate): Boolean = years[date.year]?.holidays?.contains(date) == true

    fun isMakeupWorkday(date: LocalDate): Boolean = years[date.year]?.workdays?.contains(date) == true

    /**
     * 该行程在这一天是否自动运行。
     * ctx 为空或未开启调整时仅按星期几判断；法定节假日返回 false；调休上班日在行程包含任一工作日时返回 true。
     */
    fun runsOn(ctx: Context?, trip: Trip, date: LocalDate): Boolean {
        val byWeek = trip.dayMask and (1 shl (date.dayOfWeek.value - 1)) != 0
        if (ctx == null || !enabled(ctx)) return byWeek
        if (isHoliday(date)) return false
        if (isMakeupWorkday(date)) return trip.dayMask and WEEKDAY_BITS != 0
        return byWeek
    }

    /** 今天按星期几本应运行、但因法定节假日不自动启动 */
    fun skippedToday(ctx: Context, trip: Trip, today: LocalDate = LocalDate.now()): Boolean =
        enabled(ctx) && isHoliday(today) && trip.dayMask and (1 shl (today.dayOfWeek.value - 1)) != 0
}
