package com.busnotice.commute.engine

import com.busnotice.commute.MetroEta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * 不变量：上班与下班行程、E1 到站模型、沿线模型与上车站驶离模型对同一概念使用同一阈值。
 * 终点稳定性（终点基站占比下限 60%）只在 [LearnRules] 中定义一次，三个学习函数共用同一实现。
 */
class LearnRulesTest {
    @Test fun terminalShareIsOneSharedConstant() {
        assertEquals(60, LearnRules.TERMINAL_SHARE_PCT)
        assertEquals(LearnRules.TERMINAL_SHARE_PCT, MetroEta.TERMINAL_SHARE_PCT)
        assertEquals(LearnRules.TERMINAL_SHARE_PCT, MetroLine.TERMINAL_SHARE_PCT)
        assertEquals(LearnRules.TERMINAL_SHARE_PCT, DepartModel.TERMINAL_SHARE_PCT)
    }

    private fun source(rel: String): String =
        listOf(File("src/main/java/com/busnotice/commute/$rel"), File("app/src/main/java/com/busnotice/commute/$rel")).first { it.exists() }.readText()

    /** 三个学习函数均引用共用实现，不再各自内联终点占比的计算 */
    @Test fun learnersReferenceTheSharedRule() {
        for (f in listOf("MetroCells.kt", "engine/MetroHmm.kt", "engine/MetroBoard.kt")) {
            val s = source(f)
            assertTrue(f, s.contains("LearnRules.stableTerminal("))
            assertTrue(f, s.contains("TERMINAL_SHARE_PCT = LearnRules.TERMINAL_SHARE_PCT"))
            assertFalse(f, Regex("""\*\s*10\s*<\s*ok\.size\s*\*\s*6""").containsMatchIn(s))
        }
    }

    /** 重构前的内联实现，用于验证行为不变 */
    private fun legacyTerminal(ok: List<List<Pair<Long, Long>>>): Long? {
        val term = ok.groupingBy { it.last().first }.eachCount().maxByOrNull { it.value } ?: return null
        return if (term.value * 10 < ok.size * 6) null else term.key
    }

    @Test fun sharedRuleMatchesLegacyBehaviour() {
        val rnd = Random(20261211)
        repeat(2_000) {
            val n = rnd.nextInt(0, 12)
            val rides = (0 until n).map { (0 until rnd.nextInt(3, 6)).map { i -> rnd.nextLong(1, 5) to i.toLong() } }
            assertEquals(legacyTerminal(rides), LearnRules.stableTerminal(rides))
        }
        for (total in 1..60) for (top in 0..total) assertEquals(top * 10 < total * 6, top * 100 < total * LearnRules.TERMINAL_SHARE_PCT)
    }

    /** 带上车站候车的一趟：上车站基站 900、901，沿线 902–905，终点 [term] */
    private fun ride(day: Int, term: Long): List<Pair<Long, Long>> {
        val b = day * 86_400_000L
        val out = arrayListOf(900L to b, 901L to b + 30_000L)
        var t = b + 240_000L
        for (e in 902L..905L) { out += e to t; t += 90_000L }
        out += term to t
        return out
    }

    private fun rides(stable: Int, other: Int) = (0 until stable).map { ride(it, 909L) } + (0 until other).map { ride(stable + it, 908L + 10 * it) }

    /** 恰在阈值上：三个模型同时建立；低于阈值：三个模型同时为空 */
    @Test fun allLearnersAgreeAtTheBoundary() {
        val at = rides(3, 2)          // 3/5 = 60%
        assertNotNull(LearnRules.stableTerminal(at))
        assertTrue(MetroEta.build(at).isNotEmpty())
        assertNotNull(MetroLine.learn(at))
        assertNotNull(DepartModel.learn(at))

        val below = rides(4, 3)       // 4/7 ≈ 57%
        assertNull(LearnRules.stableTerminal(below))
        assertTrue(MetroEta.build(below).isEmpty())
        assertNull(MetroLine.learn(below))
        assertNull(DepartModel.learn(below))
    }

    /** 上班（地铁为末段）与下班（地铁为首段）使用同一学习函数与阈值：同一组乘车得到同样的结果 */
    @Test fun toWorkAndToHomeShareThresholds() {
        val base = rides(3, 2)
        val reversed = base.reversed()
        assertEquals(MetroEta.build(base), MetroEta.build(reversed))
        assertEquals(MetroLine.learn(base)?.order, MetroLine.learn(reversed)?.order)
        assertEquals(DepartModel.learn(base)?.station, DepartModel.learn(reversed)?.station)
    }
}
