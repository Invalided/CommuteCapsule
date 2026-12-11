package com.busnotice.commute.engine

/**
 * 地铁基站学习中各模型共用的判定规则。上班与下班行程、E1 到站模型（[com.busnotice.commute.MetroEta.build]）、
 * 沿线模型（[MetroLine.learn]）与上车站驶离模型（[DepartModel.learn]）凡涉及同一概念，均使用此处的同一常量与同一实现，
 * 不得在各处另行定义。
 */
object LearnRules {
    /** 终点稳定性：出现最多的末位基站在有效乘车中所占比例的下限（百分比）。低于此值时不建立模型。 */
    const val TERMINAL_SHARE_PCT = 60

    /**
     * 终点基站：各趟末位基站中出现次数最多者，且占比不低于 [TERMINAL_SHARE_PCT]；不满足时返回 null。
     * [rides] 须为已筛选的有效乘车（每趟至少 3 个基站），按时间排列的 (基站号, 首次出现毫秒)。
     */
    fun stableTerminal(rides: List<List<Pair<Long, Long>>>): Long? {
        val term = rides.groupingBy { it.last().first }.eachCount().maxByOrNull { it.value } ?: return null
        return if (term.value * 100 < rides.size * TERMINAL_SHARE_PCT) null else term.key
    }

    /** 终点基站占比（0–100，向下取整）；无有效乘车时为 0。仅用于日志。 */
    fun terminalSharePct(rides: List<List<Pair<Long, Long>>>): Int {
        if (rides.isEmpty()) return 0
        val top = rides.groupingBy { it.last().first }.eachCount().maxOf { it.value }
        return top * 100 / rides.size
    }
}
