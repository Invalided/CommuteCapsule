package com.busnotice.commute.engine

/**
 * 地面段基站锚点：公交驶向换乘点途中，某些 4G 基站几乎每天在相近的「到达前剩余时间」首次出现，
 * 可在定位过期或稀疏时估计到达换乘点的时刻。思路与地铁段按基站学剩余时间（E1）相同。
 *
 * 学习输入为此前每天的「基站号 → 首次出现时距到达换乘点的毫秒数」；
 * 某基站至少在 [MIN_DAYS] 天出现、剩余时间的四分位距不超过 [MAX_IQR_MS]、中位数在 [MIN_REM_MS] 与 [MAX_REM_MS] 之间，才作为锚点。
 * 锚点取剩余时间的下四分位数，宁可略晚于中位数，也避免提早过多。
 */
object SurfaceCells {
    const val MIN_DAYS = 3
    const val MAX_IQR_MS = 150_000L
    const val MIN_REM_MS = 120_000L
    /** 离换乘点过远的基站受路况影响大，剩余时间不稳定，不作锚点 */
    const val MAX_REM_MS = 7 * 60_000L
    /** 只看最近的天数，避免线路或基站调整后长期沿用旧值 */
    const val LOOKBACK_DAYS = 20

    fun learn(days: List<Map<Long, Long>>): Map<Long, Long> {
        val byEnb = HashMap<Long, MutableList<Long>>()
        days.takeLast(LOOKBACK_DAYS).forEach { d -> d.forEach { (e, rem) -> byEnb.getOrPut(e) { ArrayList() } += rem } }
        val out = HashMap<Long, Long>()
        for ((e, xs) in byEnb) {
            if (xs.size < MIN_DAYS) continue
            val s = xs.sorted()
            val q1 = s[s.size / 4]; val med = s[s.size / 2]; val q3 = s[minOf(s.size - 1, s.size * 3 / 4)]
            if (q3 - q1 > MAX_IQR_MS || med < MIN_REM_MS || med > MAX_REM_MS) continue
            out[e] = q1
        }
        return out
    }
}
