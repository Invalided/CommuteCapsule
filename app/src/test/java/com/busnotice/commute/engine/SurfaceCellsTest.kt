package com.busnotice.commute.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SurfaceCellsTest {
    private val m = 60_000L

    @Test fun stableCellBecomesAnchorAtLowerQuartile() {
        val days = listOf(5L, 4L, 6L, 5L).map { mapOf(101L to it * m) }
        assertEquals(5 * m, SurfaceCells.learn(days)[101L])
    }

    @Test fun rareNoisyOrFarCellsIgnored() {
        val days = listOf(
            mapOf(1L to 5 * m, 2L to 2 * m, 3L to 9 * m),
            mapOf(1L to 5 * m, 2L to 8 * m, 3L to 9 * m),
            mapOf(2L to 3 * m, 3L to 9 * m),
        )
        val r = SurfaceCells.learn(days)
        assertFalse(1L in r)   // 只出现 2 天
        assertFalse(2L in r)   // 波动过大
        assertFalse(3L in r)   // 离换乘点过远
    }
}
