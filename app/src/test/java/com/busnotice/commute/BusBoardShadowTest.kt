package com.busnotice.commute

import com.busnotice.commute.engine.BusBoardShadow
import com.busnotice.commute.engine.BusBoardShadow.Acc
import com.busnotice.commute.engine.BusBoardShadow.Fix
import com.busnotice.commute.engine.BusBoardShadow.Input
import com.busnotice.commute.engine.BusBoardShadow.Step
import com.busnotice.commute.engine.Point
import com.busnotice.commute.engine.ReviewNode
import com.busnotice.commute.engine.TripReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.sin

/** 公交上车影子判定：数据为合成的相对时间序列，坐标为虚构 */
class BusBoardShadowTest {
    private val t0 = 1_000_000_000_000L
    private fun s(x: Int) = t0 + x * 1000L
    private val stop = Point(10.0, 20.0)
    /** 距上车站约 800 米 */
    private val far = Point(10.0072, 20.0)

    /** 2 秒一行的加速度汇总；[turns] 中的时刻（秒）重力方向交替偏转 ±25 度（手持刷卡时的转动），其余时刻保持竖直 */
    private fun acc(from: Int, to: Int, turns: Set<Int> = emptySet()): List<Acc> = (from..to step 2).map { x ->
        val a = if (x in turns) Math.toRadians(if ((x / 2) % 2 == 0) 25.0 else -25.0) else 0.0
        Acc(s(x), 9.8 * sin(a), 0.0, 9.8 * cos(a), if (x in turns) 1.0 else 0.2)
    }

    /** 累计步数，5 秒一条；[walk] 区间内每秒 1.5 步 */
    private fun steps(from: Int, to: Int, walk: IntRange): List<Step> {
        var n = 1000.0
        return (from..to step 5).map { x -> if (x in walk) n += 7.5; Step(s(x), n.toLong()) }
    }

    /** 30 秒一条 GPS 定位：[moveAt] 之前静止于 [at]，之后车速 6 m/s */
    private fun fixes(from: Int, to: Int, moveAt: Int?, at: (Int) -> Point = { stop }): List<Fix> = (from..to step 30).map { x ->
        val p = at(x)
        Fix(s(x), p.lat, p.lng, 10.0, true, if (moveAt != null && x >= moveAt) 6.0 else 0.0)
    }

    /** 步行 0–120 秒，130–140 秒刷卡转动手机，此后静止；GPS 于 720 秒起步 */
    private fun terminal(extraTurns: Set<Int> = emptySet(), fixAt: (Int) -> Point = { stop }) = Input(
        acc(0, 900, (130..140 step 2).toSet() + extraTurns), steps(0, 900, 0..120), emptyList(), fixes(0, 900, 720, fixAt),
    )

    @Test fun lastActionBeforeGpsMove() {
        val r = BusBoardShadow.locate(terminal(), s(0), s(900), s(730), stop).result!!
        assertEquals(BusBoardShadow.ANCHOR_GPS, r.anchorBy)
        assertEquals(s(720), r.anchor)
        assertTrue("上车时刻应在刷卡动作附近：${(r.at - t0) / 1000}", r.at in s(125)..s(145))
        assertTrue(r.actions >= 3)
    }

    @Test fun isolatedPhoneTurnInsideBusIgnored() {
        // 车内单次掏手机（前后有息屏造成的记录空缺）：动作窗口不足 3 个，不成簇
        val base = terminal()
        val rows = base.acc.filter { it.t !in s(502)..s(504) }.map { a ->
            if (a.t == s(500)) Acc(a.t, 9.8 * sin(Math.toRadians(44.0)), 0.0, 9.8 * cos(Math.toRadians(44.0)), 1.0) else a
        }
        val r = BusBoardShadow.locate(base.copy(acc = rows), s(0), s(900), s(730), stop).result!!
        assertTrue("${(r.at - t0) / 1000}", r.at in s(125)..s(145))
    }

    @Test fun clusterAwayFromStopRejected() {
        // 起步前车已驶离上车站约 800 米时的一簇动作：位置防护排除，回溯到上车站的动作
        val turns = (600..610 step 2).toSet()
        val awayAfter: (Int) -> Point = { x -> if (x >= 560) far else stop }
        val guarded = BusBoardShadow.locate(terminal(turns, awayAfter), s(0), s(900), s(730), stop).result!!
        assertTrue(guarded.at in s(125)..s(145))
        // 无上车站坐标时不做位置防护，取最后一簇动作
        val open = BusBoardShadow.locate(terminal(turns, awayAfter), s(0), s(900), s(730), null).result!!
        assertTrue(open.at in s(595)..s(615))
    }

    @Test fun phoneDecisionAsUpperBoundWithoutGpsMove() {
        val input = Input(acc(0, 900, (130..140 step 2).toSet()), steps(0, 900, 0..120), emptyList(), fixes(0, 900, null))
        val r = BusBoardShadow.locate(input, s(0), s(900), s(300), stop).result!!
        assertEquals(BusBoardShadow.ANCHOR_PHONE, r.anchorBy)
        assertEquals(s(300), r.anchor)
        assertTrue(r.at in s(125)..s(145))
    }

    @Test fun walkingAloneCountsAsAction() {
        // 无姿态转动，仅步行至上车：取步行结束附近
        val input = Input(acc(0, 900), steps(0, 900, 0..200), emptyList(), fixes(0, 900, 400))
        val r = BusBoardShadow.locate(input, s(0), s(900), null, stop).result!!
        assertEquals(BusBoardShadow.BY_WALK, r.by)
        assertTrue("${(r.at - t0) / 1000}", r.at in s(190)..s(215))
    }

    @Test fun missReasons() {
        assertEquals(BusBoardShadow.MISS_ANCHOR,
            BusBoardShadow.locate(Input(acc(0, 900), emptyList(), emptyList(), fixes(0, 900, null)), s(0), s(900), null, stop).miss)
        assertEquals(BusBoardShadow.MISS_DATA,
            BusBoardShadow.locate(Input(acc(0, 20), emptyList(), emptyList(), fixes(0, 900, 720)), s(0), s(900), null, stop).miss)
        assertEquals(BusBoardShadow.MISS_ACTION,
            BusBoardShadow.locate(Input(acc(0, 900), steps(0, 900, IntRange.EMPTY), emptyList(), fixes(0, 900, 720)), s(0), s(900), null, stop).miss)
    }

    @Test fun gpsMoveNeedsTwoConsecutiveFastFixes() {
        val one = listOf(Fix(s(100), 10.0, 20.0, 10.0, true, 6.0), Fix(s(130), 10.0, 20.0, 10.0, true, 1.0), Fix(s(400), 10.0, 20.0, 10.0, true, 6.0))
        assertNull(BusBoardShadow.gpsMove(one, s(0), s(900)))
        val net = listOf(Fix(s(100), 10.0, 20.0, 200.0, false, 9.0), Fix(s(110), 10.0, 20.0, 200.0, false, 9.0))
        assertNull(BusBoardShadow.gpsMove(net, s(0), s(900)))
        val two = one + Fix(s(430), 10.0, 20.0, 10.0, true, 5.0)
        assertEquals(s(400), BusBoardShadow.gpsMove(two, s(0), s(900)))
    }

    @Test fun parsesTraceRows() {
        val lines = ArrayList<String>()
        lines += """{"k":"ev","e":"start","t":${s(0)}}"""
        terminal().acc.forEach { lines += """{"k":"acc","t":${it.t},"ts":${it.t},"m":0.2,"sd":${it.sd},"n":11,"gx":${it.gx},"gy":${it.gy},"gz":${it.gz}}""" }
        steps(0, 900, 0..120).forEach { lines += """{"k":"step","t":${it.t},"ts":${it.t},"n":${it.n}}""" }
        fixes(0, 900, 720).forEach { lines += """{"k":"loc","t":${it.t},"ft":${it.t},"lat":${it.lat},"lng":${it.lng},"acc":10,"p":"gps","spd":${it.spd}}""" }
        lines += """{"k":"loc","t":${s(5)},"ft":${s(5)},"lat":10.0,"lng":20.0,"acc":500,"p":"network","spd":null}"""
        val input = BusBoardShadow.input(TripReview.parse(lines))
        assertEquals(terminal().acc.size, input.acc.size)
        assertEquals(1, input.fixes.count { !it.gps })
        assertNull(input.fixes.first { !it.gps }.spd)
        val r = BusBoardShadow.locate(input, s(0), s(900), null, stop).result
        assertNotNull(r)
        assertTrue(r!!.at in s(125)..s(145))
    }

    @Test fun reviewTexts() {
        val utc = ZoneId.of("UTC")
        val ok = BusBoardShadow.locate(terminal(), s(0), s(900), s(730), stop)
        val withTruth = ReviewNode("bus_board", "公交上车", false, s(730), s(720), shadow = ok, tapAt = s(130))
        val line = ReviewShadow.line(withTruth, utc)!!
        assertTrue(line, line.startsWith("新规则 ") && line.contains(" · 早 "))
        val noTruth = withTruth.copy(truthAt = null)
        assertTrue(ReviewShadow.line(noTruth, utc)!!.contains("较现判定早"))
        val note = ReviewShadow.note(withTruth, utc)!!
        assertTrue(note, note.startsWith("新规则依据：GPS 持续起步") && note.contains("刷卡上车"))
        val miss = withTruth.copy(shadow = BusBoardShadow.Outcome(null, BusBoardShadow.MISS_DATA))
        assertEquals("新规则未判出", ReviewShadow.line(miss, utc))
        assertTrue(ReviewShadow.note(miss, utc)!!.contains("加速度记录不足"))
        assertNull(ReviewShadow.line(withTruth.copy(shadow = null), utc))
        // 界面文案不使用第二人称
        listOf(line, note, ReviewShadow.note(miss, utc)!!).forEach { assertFalse(it, it.contains("你")) }
    }
}
