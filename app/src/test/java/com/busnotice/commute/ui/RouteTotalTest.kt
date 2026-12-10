package com.busnotice.commute.ui

import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.engine.TripReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** 行程回放路线条的整趟时长：缺少到达时刻时按已知时刻加和，并写明缺失部分。时刻为虚构。 */
class RouteTotalTest {
    private val day = "2026-11-30"
    private fun at(h: Int, m: Int, s: Int = 0) = LocalDate.parse(day).atTime(h, m, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** 公交接地铁：地铁下车后记录中断，未记录到达 */
    private val cut = TripReviewStore.Day(
        day = day, startAt = at(7, 42), inAt = at(8, 24), outAt = null, nodes = emptyList(), hasTruth = true, rerun = false,
        legBoard = listOf(at(8, 4), at(8, 30, 51)), legAlight = listOf(at(8, 22), at(8, 47, 37)), endAt = null,
        departAt = at(7, 55, 57), endMissing = TripReview.Missing.CUT, cutAt = at(8, 48, 27),
    )

    @Test fun cutAfterLastRideSumsKnownTimes() {
        val t = routeTotal(cut, 2)
        assertEquals("全程至少 52 分", t.head)
        assertEquals("07:55 出门 · 末段步行缺失（记录于 08:48 中断）", t.sub)
        assertTrue(t.missingTail)
    }

    @Test fun missingLastAlightNamesTheGap() {
        val t = routeTotal(cut.copy(legAlight = listOf(at(8, 22), null), endMissing = TripReview.Missing.NO_ALIGHT, cutAt = null), 2)
        assertEquals("全程至少 35 分", t.head)
        assertEquals("07:55 出门 · 08:30 之后各段缺失（缺少最后一段的下车时刻）", t.sub)
    }

    @Test fun completeTripShowsTotal() {
        val t = routeTotal(cut.copy(endAt = at(8, 58, 25), endMissing = null), 2)
        assertEquals("全程 1 小时 2 分", t.head)
        assertFalse(t.missingTail)
    }

    @Test fun unknownOnlyWithoutDeparture() {
        val t = routeTotal(cut.copy(startAt = null, departAt = null), 2)
        assertEquals("全程时长未知", t.head)
        for (d in listOf(cut, cut.copy(legBoard = listOf(null, null), legAlight = listOf(null, null)))) {
            assertFalse(routeTotal(d, 2).head.contains("未知"))
        }
    }

    @Test fun wordingAvoidsColloquialPronouns() {
        listOf(cut, cut.copy(endMissing = TripReview.Missing.NO_STOP), cut.copy(endAt = at(9, 0))).forEach { d ->
            val t = routeTotal(d, 2)
            for (w in listOf("你", "就行", "搞定", "在这")) assertFalse(t.head + t.sub, (t.head + t.sub).contains(w))
        }
    }
}
