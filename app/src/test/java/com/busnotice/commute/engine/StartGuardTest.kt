package com.busnotice.commute.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 围栏启动的误启动判定（虚构数据；时间以行程开始为 0，单位毫秒） */
class StartGuardTest {
    private val min = 60_000L

    /** 站离公司过近：开始时只有系统缓存的旧精确定位与站内粗定位被判为公司，且已连着上车站基站，不收起 */
    @Test fun nearStationEveningIsNotDismissed() {
        val g = StartGuard(startedAt = 0L)
        assertFalse(g.onFix(-290_000L, 4f, atPlace = true, steps = 5_000, departEvidence = true))   // 缓存的旧 GPS
        assertFalse(g.onFix(-8_000L, 100f, atPlace = true, steps = 5_000, departEvidence = true))   // 开始前的网络定位
        assertFalse(g.onFix(600L, 127f, atPlace = true, steps = 5_000, departEvidence = true))      // 站内粗定位
        // 即使之后有精确定位落在公司半径内，连着站台基站时也不收起
        for (t in 1..10) assertFalse(g.onFix(t * 30_000L, 30f, atPlace = true, steps = 5_000L + t * 20, departEvidence = true))
    }

    /** 围栏误触发、人确实在公司：开始后精确定位持续在公司满 3 分钟、步数几乎不变、不在车站，收起 */
    @Test fun inOfficeIsDismissedAfterDwell() {
        val g = StartGuard(startedAt = 0L)
        assertFalse(g.onFix(-120_000L, 30f, atPlace = true, steps = 8_000, departEvidence = false))
        assertFalse(g.onFix(10_000L, 30f, atPlace = true, steps = 8_000, departEvidence = false))
        assertFalse(g.onFix(10_000L + 2 * min, 30f, atPlace = true, steps = 8_010, departEvidence = false))
        assertTrue(g.onFix(10_000L + 3 * min, 25f, atPlace = true, steps = 8_012, departEvidence = false))
    }

    /** 停留期间走了 30 步以上：重新计时 */
    @Test fun walkingRestartsDwell() {
        val g = StartGuard(startedAt = 0L)
        assertFalse(g.onFix(0L, 20f, atPlace = true, steps = 100, departEvidence = false))
        assertFalse(g.onFix(3 * min, 20f, atPlace = true, steps = 160, departEvidence = false))
        assertFalse(g.onFix(5 * min, 20f, atPlace = true, steps = 165, departEvidence = false))
        assertTrue(g.onFix(6 * min, 20f, atPlace = true, steps = 170, departEvidence = false))
    }
}
