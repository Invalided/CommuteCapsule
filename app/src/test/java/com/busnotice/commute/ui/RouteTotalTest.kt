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
        val none = cut.copy(startAt = null, departAt = null, inAt = null, legBoard = listOf(null, null))
        assertEquals("全程时长未知", routeTotal(none, 2).head)
        // 无离开与启动时刻时，以首个进站或上车时刻作为出门
        assertEquals(at(8, 4), cut.copy(startAt = null, departAt = null).leaveAt)
        for (d in listOf(cut, cut.copy(legBoard = listOf(null, null), legAlight = listOf(null, null)))) {
            assertFalse(routeTotal(d, 2).head.contains("未知"))
        }
    }

    /** 中断恢复后误记了晚于上车的离开时刻：不采用，出门取启动时刻，全程与各段均不为负 */
    @Test fun lateDepartAfterRestoreIsIgnored() {
        val d = TripReviewStore.Day(
            day = day, startAt = at(18, 0, 0), inAt = at(18, 0, 0), outAt = null, nodes = emptyList(), hasTruth = true, rerun = false,
            legBoard = listOf(at(18, 3, 0), at(18, 30, 0)), legAlight = listOf(at(18, 20, 0), at(18, 58, 0)), endAt = at(19, 0, 0),
            busStopAt = at(18, 28, 0), departAt = at(18, 40, 0), departBy = "start_away",
        )
        assertEquals(at(18, 0, 0), d.leaveAt)
        val t = routeTotal(d, 2)
        assertEquals("全程 1 小时", t.head)
        assertEquals("18:00 出门 · 19:00 到达", t.sub)
        val pts = listOfNotNull(d.leaveAt, d.legBoard[0], d.legAlight[0], d.legBoard[1], d.legAlight[1], d.endAt)
        assertTrue(pts.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(TripReviewStore.departNote(d).contains("未采用"))
    }

    @Test fun wordingAvoidsColloquialPronouns() {
        listOf(cut, cut.copy(endMissing = TripReview.Missing.NO_STOP), cut.copy(endAt = at(9, 0))).forEach { d ->
            val t = routeTotal(d, 2)
            for (w in listOf("你", "就行", "搞定", "在这")) assertFalse(t.head + t.sub, (t.head + t.sub).contains(w))
        }
    }
}
