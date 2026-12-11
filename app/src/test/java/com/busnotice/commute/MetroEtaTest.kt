package com.busnotice.commute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetroEtaTest {
    private fun ride(vararg p: Pair<Long, Long>) = p.toList()

    @Test fun learnsRemainingToTerminal() {
        val rides = listOf(
            ride(1L to 0L, 2L to 240_000L, 3L to 360_000L, 9L to 500_000L),
            ride(1L to 0L, 2L to 230_000L, 3L to 350_000L, 9L to 470_000L),
            ride(2L to 0L, 3L to 125_000L, 9L to 255_000L),
        )
        val m = MetroEta.build(rides)
        assertEquals(0L, m[9L])
        assertEquals(130_000L, m[3L])
        assertEquals(255_000L, m[2L])
    }

    @Test fun stationCellsAreThoseSeenBeforeDeparture() {
        val rides = listOf(
            ride(1L to 0L, 2L to 35_000L, 3L to 241_000L, 4L to 276_000L, 9L to 1_400_000L),
            ride(2L to 0L, 3L to 115_000L, 4L to 160_000L, 9L to 1_200_000L),
            ride(1L to 0L, 2L to 83_000L, 3L to 395_000L, 9L to 1_500_000L),
        )
        assertEquals(setOf(1L, 2L), MetroEta.stationCells(rides))
    }

    @Test fun stationCellsNeedTwoSightings() {
        val rides = listOf(ride(5L to 0L, 3L to 200_000L, 9L to 900_000L), ride(2L to 0L, 3L to 210_000L, 9L to 910_000L))
        assertTrue(MetroEta.stationCells(rides).isEmpty())
    }

    @Test fun needsThreeRides() {
        assertTrue(MetroEta.build(listOf(ride(1L to 0L, 2L to 1L, 3L to 2L))).isEmpty())
    }

    @Test fun unstableTerminalIgnored() {
        val rides = listOf(
            ride(1L to 0L, 2L to 1L, 3L to 2L), ride(1L to 0L, 2L to 1L, 4L to 2L), ride(1L to 0L, 2L to 1L, 5L to 2L),
        )
        assertTrue(MetroEta.build(rides).isEmpty())
    }

    private fun cell(t: Long, tac: Int, lte: Long) =
        """{"cells":[{"type":"nr","id":1,"tac":$tac},{"type":"lte","id":$lte,"tac":9}],"t":$t,"k":"cell"}"""

    @Test fun traceRideKeepsUndergroundOnly() {
        val ug = 7
        val lines = listOf(
            cell(0, 5, 100L shl 8),                 // 地面：不算
            cell(1_000, ug, 200L shl 8),
            cell(30_000, ug, (200L shl 8) or 3L),      // 同一基站换扇区：不重复
            cell(60_000, ug, 300L shl 8),
            cell(90_000, ug, 400L shl 8),
            """{"e":"a11y","k":"ev","t":1}""",
            cell(120_000, 5, 500L shl 8),            // 出站后地面
        )
        val r = MetroEta.traceRide(lines) { it == ug }!!
        assertEquals(listOf(200L to 1_000L, 300L to 60_000L, 400L to 90_000L), r)
    }

    /** 存档序列在判定下车时截止：终点基站在 8 与 9 之间交替，终点稳定性检查不通过 */
    private fun truncated(day: Int, last: Long): List<Pair<Long, Long>> {
        val t0 = day * 1_000_000L
        val head = listOf(1L to t0, 2L to t0 + 300_000L, 8L to t0 + 900_000L)
        return if (last == 9L) head + (9L to t0 + 960_000L) else head
    }

    /** 行程记录提取的完整序列：覆盖至终点基站 */
    private fun full(day: Int): List<Pair<Long, Long>> {
        val t0 = day * 1_000_000L
        return listOf(1L to t0, 2L to t0 + 310_000L, 8L to t0 + 910_000L, 9L to t0 + 970_000L)
    }

    @Test fun truncatedStoredRidesAloneYieldNoModel() {
        val stored = (1..6).map { truncated(it, if (it % 2 == 1) 9L else 8L) }
        assertTrue(MetroEta.build(stored).isEmpty())
    }

    @Test fun tracedRideReplacesStoredRideOfSameDay() {
        val stored = (1..6).map { "d$it" to truncated(it, if (it % 2 == 1) 9L else 8L) }
        val traced = mapOf("d2" to full(2), "d4" to full(4), "d6" to full(6))
        assertTrue(MetroEta.build(stored.map { it.second }).isEmpty())
        val merged = MetroEta.mergeRides(stored, traced)
        assertEquals(6, merged.size)
        assertTrue(merged.all { it.last().first == 9L })
        val m = MetroEta.build(merged)
        assertEquals(0L, m[9L])
        assertTrue(m.size >= 3)
    }

    @Test fun storedRidesWithoutTraceAreKept() {
        val stored = listOf("d1" to truncated(1, 9L), "d2" to truncated(2, 8L))
        val merged = MetroEta.mergeRides(stored, mapOf("d3" to full(3)))
        assertEquals(listOf(truncated(1, 9L), truncated(2, 8L), full(3)), merged)
        assertEquals(stored.map { it.second }, MetroEta.mergeRides(stored, emptyMap()))
    }
}
