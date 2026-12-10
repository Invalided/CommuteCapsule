package com.busnotice.commute.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 地铁上车（列车驶离上车站）判定的证据：定位跳变剔除与第二证据、学到的上车站基站与基站序列驶离。
 * 数据均为虚构：坐标为任意位置，基站号为任意编号，事件顺序取自一次站内候车时单次网络定位跳变的实际情形。
 */
class MetroBoardTest {
    private val t0 = 1_000_000_000_000L
    private fun at(sec: Int) = t0 + sec * 1_000L

    /** 由上车站向北偏移 [north] 米 */
    private fun pt(north: Double) = Point(10.0 + north / 111_195.0, 20.0)
    private val station = pt(0.0)

    private fun fix(sec: Int, north: Double, acc: Float, gps: Boolean = false) =
        pt(north).let { Fix(at(sec), at(sec), it.lat, it.lng, acc, gps, null) }

    // ---------- 定位离站证据 ----------

    @Test fun singleJumpIsRejected() {
        val m = MovedEvidence(station)
        assertTrue(m.onFix(fix(0, 30.0, 500f)))
        // 4 秒后出现 2.4 公里外的定位：隐含速度远超列车，丢弃
        assertFalse(m.onFix(fix(4, -2_400.0, 97f)))
        assertEquals(1, m.rejected)
        assertNull(m.confirmedAt(cellAway = false))
        assertNull(m.confirmedAt(cellAway = true))
    }

    @Test fun repeatedJumpAgainstStaleBaselineNeedsSecondEvidence() {
        val m = MovedEvidence(station)
        assertTrue(m.onFix(fix(0, 30.0, 500f)))
        // 上一可信定位已是 5 分钟前：速度检验无法排除，只记为待确认
        assertTrue(m.onFix(fix(300, -2_400.0, 97f)))
        assertTrue(m.pending)
        assertNull(m.confirmedAt(cellAway = false))
        // 同一定位时刻的重复上报不算第二个定位
        assertFalse(m.onFix(fix(300, -2_400.0, 97f)))
        assertNull(m.confirmedAt(cellAway = false))
        // 回到站内：重新计数
        assertTrue(m.onFix(fix(340, 20.0, 500f)))
        assertFalse(m.pending)
    }

    @Test fun twoAwayFixesConfirmAtTheFirst() {
        val m = MovedEvidence(station)
        m.onFix(fix(0, 30.0, 40f))
        m.onFix(fix(60, 1_200.0, 300f))
        m.onFix(fix(70, 1_400.0, 300f))
        assertNull("间隔不足 20 秒", m.confirmedAt(cellAway = false))
        m.onFix(fix(95, 1_900.0, 300f))
        assertEquals(at(60), m.confirmedAt(cellAway = false))
    }

    @Test fun cellEvidenceReplacesSecondFix() {
        val m = MovedEvidence(station)
        m.onFix(fix(0, 30.0, 40f))
        m.onFix(fix(90, 1_500.0, 200f))
        assertNull(m.confirmedAt(cellAway = false))
        assertEquals(at(90), m.confirmedAt(cellAway = true))
    }

    @Test fun coarseFixDoesNotResetStreak() {
        val m = MovedEvidence(station)
        m.onFix(fix(0, 30.0, 40f))
        m.onFix(fix(60, 1_100.0, 500f))
        // 中心在 600 米、精度 1000 米：既不能说明离站，也不能说明在站内
        m.onFix(fix(80, 600.0, 1_000f))
        m.onFix(fix(100, 2_000.0, 130f))
        assertEquals(at(60), m.confirmedAt(cellAway = false))
    }

    // ---------- 上车站驶离模型 ----------

    /** 一趟乘车的地下基站序列：进站通道 900、站台 901、沿线 902～906（终点）；[wait] 为站台候车秒数 */
    private fun ride(day: Int, wait: Int, withEntrance: Boolean = true): List<Pair<Long, Long>> {
        val b = t0 + day * 86_400_000L
        val out = ArrayList<Pair<Long, Long>>()
        if (withEntrance) out += 900L to b
        out += 901L to b + 30_000L
        var t = b + 30_000L + wait * 1_000L
        for (e in 902L..906L) { out += e to t; t += 80_000L }
        return out
    }

    private val rides = (0 until 6).map { ride(it, 180 + it * 20, withEntrance = it % 2 == 0) }

    @Test fun learnsStationCellsFromWaitGap() {
        val m = DepartModel.learn(rides)!!
        assertEquals(setOf(900L, 901L), m.station)
        assertEquals(listOf(900L, 902L, 903L, 904L, 905L, 906L), m.line.order)
        assertEquals(0, m.line.indexOf(901L))
    }

    @Test fun learningIgnoresWhereRecordingStarted() {
        // 部分记录自上车后才开始（只含沿线基站），不影响上车站基站的识别
        val mixed = rides + (6 until 9).map { ride(it, 200).filter { (e, _) -> e >= 902L } }
        assertEquals(setOf(900L, 901L), DepartModel.learn(mixed)!!.station)
    }

    @Test fun reviewReferenceUsesSameStationCells() {
        // 行程回放的参考「列车开出」与上车判定口径一致：离开上车站基站，而非离开每趟的前两个基站
        val ref = TripTruth.learnLine(rides)!!
        assertEquals(setOf(900, 901), ref.originEnbs)
        assertEquals(906, ref.termEnbs.first())
    }

    @Test fun coldStartHasNoModel() {
        assertNull(DepartModel.learn(rides.take(2)))
    }

    // ---------- 基站序列驶离与证据汇总 ----------

    private val model get() = DepartModel.learn(rides)!!

    /** 每 5 秒一次基站采样 */
    private fun feed(ev: BoardEvidence, fromSec: Int, toSec: Int, enb: Long) {
        var s = fromSec
        while (s < toSec) { ev.onCell(at(s), enb, true); s += 5 }
    }

    /**
     * 站内候车约 5 分钟，其间第 200 秒出现一次 2.4 公里外的网络定位；列车第 300 秒驶离（基站切换到 902）。
     * 上车应判在第 300 秒，而不是定位跳变的时刻。
     */
    @Test fun platformJumpDoesNotBoard() {
        val ev = BoardEvidence(station, model, at(0), fix(-5, 20.0, 66f))
        feed(ev, 0, 10, 900L)
        feed(ev, 10, 300, 901L)
        ev.onFix(fix(150, 40.0, 500f))
        assertFalse(ev.onFix(fix(200, -2_400.0, 97f)))
        assertTrue(ev.stationFresh(at(200)))
        assertNull(ev.lineDepartAt())
        feed(ev, 300, 360, 902L)
        assertEquals(at(300), ev.lineDepartAt())
    }

    @Test fun departureBackdatedAcrossSamplingGap() {
        val ev = BoardEvidence(station, model, at(0))
        feed(ev, 0, 200, 901L)
        // 第 200～500 秒无采样（进程冻结），恢复后已在 904：按学到的区间时长倒推，且不早于最后一次见到上车站基站
        feed(ev, 500, 560, 904L)
        val d = ev.lineDepartAt()
        assertNotNull(d)
        assertEquals(at(500) - 160_000L, d)
        assertTrue(d!! >= at(195))
    }

    @Test fun joiningMidLineFallsBackToRules() {
        val ev = BoardEvidence(station, model, at(0))
        feed(ev, 0, 120, 904L)
        assertFalse(ev.lineReady)
        assertNull(ev.lineDepartAt())
        assertFalse(ev.stationFresh(at(120)))
    }

    @Test fun staleStationCellsReleaseRules() {
        val ev = BoardEvidence(station, model, at(0))
        feed(ev, 0, 100, 901L)
        assertTrue(ev.stationFresh(at(130)))
        assertFalse(ev.stationFresh(at(200)))
        // 基站已离开上车站一段时间：单个离站定位即可成立
        ev.onFix(fix(90, 20.0, 40f))
        ev.onFix(fix(210, 1_500.0, 200f))
        assertEquals(at(210), ev.movedAt())
        assertTrue(ev.movedByCell)
    }

    @Test fun withoutModelNewCellConfirmsMove() {
        val ev = BoardEvidence(station, null, at(0))
        feed(ev, 0, 100, 901L)
        ev.onFix(fix(90, 20.0, 40f))
        ev.onFix(fix(160, 1_500.0, 200f))
        assertNull(ev.movedAt())
        ev.onCell(at(170), 902L, true)
        assertEquals(at(160), ev.movedAt())
    }
}
