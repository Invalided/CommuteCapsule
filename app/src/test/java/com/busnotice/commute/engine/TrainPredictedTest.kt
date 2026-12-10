package com.busnotice.commute.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 行程回放「列车到站」节点：只认进入地铁站之后胶囊由「约N分」变为「进站」的时刻。
 * 事件顺序取自一次公交换乘地铁的实际情形（公交途中已预告换乘站列车进站），时刻为虚构的相对值。
 */
class TrainPredictedTest {
    private val t0 = 1_000_000_000_000L
    private fun at(min: Int, sec: Int = 0) = t0 + min * 60_000L + sec * 1_000L
    private fun live(t: Long, short: String) = JSONObject().put("k", "ev").put("e", "live").put("t", t).put("short", short)

    /** 第 17 分（公交途中）与第 26 分（进站后）各有一次「约N分 → 进站」；第 24 分进入地铁站 */
    private val es = listOf(
        live(at(12), "约7分"), live(at(16, 58), "约2分"), live(at(17, 28), "进站"), live(at(18, 28), "进站"),
        live(at(18, 58), "约3分"), live(at(25, 28), "约2分"), live(at(26, 7), "进站"), live(at(27, 7), "约3分"),
    )
    private val tin = at(24)

    @Test fun ignoresChangesBeforeStationEntry() {
        assertEquals(at(26, 7), TripReview.trainPredicted(es, board = null, dep = null, tin = tin))
    }

    @Test fun sameResultAfterManualBoarding() {
        assertEquals(at(26, 7), TripReview.trainPredicted(es, board = at(28, 41), dep = null, tin = tin))
        assertEquals(at(26, 7), TripReview.trainPredicted(es, board = at(28, 41), dep = at(30, 51), tin = tin))
    }

    @Test fun noStationEntryNoPrediction() {
        assertNull(TripReview.trainPredicted(es, board = null, dep = null, tin = null))
    }

    @Test fun neverAfterDeparture() {
        // 参考驶离早于进站后的变化：不给出，保证「列车到站」不排在「地铁上车」之后
        assertNull(TripReview.trainPredicted(es, board = null, dep = at(25), tin = tin))
    }
}
