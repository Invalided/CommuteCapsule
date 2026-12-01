package com.busnotice.commute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

/**
 * 离开出发地识别与在站等车。场景数据由一次真实早间行程脱敏而来：时刻改为相对行程启动的秒数，
 * 位置改为相对出发地的米数并做镜像，挂在虚构的基准坐标上，站点坐标为虚构。
 * 该行程中车站距出发地约 70 米，位于出发地判定半径之内；行程启动后约 16 分钟开始持续步行出门，
 * 步行约 2.5 分钟后在车站静止约 10 分钟，随后车辆开出。
 */
class DepartTest {
    private val t0 = 1_700_000_000_000L
    private val baseLat = 30.0
    private val baseLng = 100.0

    private fun lat(dy: Int) = baseLat + dy / 110_540.0
    private fun lng(dx: Int) = baseLng + dx / (111_320.0 * cos(Math.toRadians(baseLat)))
    private fun at(sec: Int) = t0 + sec * 1000L

    /** 定位：相对启动的秒数、相对出发地的东向与北向米数、精度、是否 GPS、速度 */
    private data class F(val s: Int, val dx: Int, val dy: Int, val acc: Int, val gps: Boolean, val spd: Float?)

    /** 累计步数（相对启动的秒数 to 相对启动时的步数） */
    private val steps = listOf(0 to 0, 581 to 8, 588 to 14, 697 to 17, 726 to 26, 732 to 32, 738 to 38, 760 to 48, 792 to 57, 801 to 63, 818 to 63, 940 to 63, 951 to 71, 956 to 81, 961 to 91, 966 to 101, 971 to 111, 976 to 122, 981 to 132, 986 to 141, 991 to 152, 996 to 162, 1001 to 172, 1006 to 183, 1011 to 193, 1016 to 203, 1021 to 214, 1026 to 224, 1031 to 233, 1036 to 242, 1041 to 250, 1053 to 252, 1073 to 265, 1078 to 277, 1083 to 288, 1088 to 299, 1093 to 310, 1098 to 315, 1117 to 315, 1141 to 315, 1171 to 315, 1236 to 315, 1310 to 315, 1386 to 315, 1394 to 326, 1399 to 333, 1723 to 334, 1769 to 334, 1806 to 334, 1845 to 334)
    /** 服务基站变化（相对启动的秒数） */
    private val cells = listOf(752, 787, 867, 973, 988, 998, 1003, 1023, 1073, 1098, 1128, 1138, 1158, 1283, 1373, 1379, 1389, 1414, 1429, 1724, 1754, 1769, 1784, 1829)
    private val fixes = listOf(
            F(0, 0, 0, 43, false, 0.0f),
            F(30, 0, 0, 43, false, 0.0f),
            F(60, 0, 0, 43, false, 0.0f),
            F(90, 0, 0, 43, false, 0.0f),
            F(120, 0, 0, 43, false, 0.0f),
            F(150, 0, 0, 43, false, 0.0f),
            F(180, 0, 0, 43, false, 0.0f),
            F(223, 0, 0, 43, false, 0.0f),
            F(255, 0, 0, 43, false, 0.0f),
            F(283, -33, -37, 88, true, 0.0f),
            F(296, 0, 0, 43, false, 0.0f),
            F(317, -25, -26, 90, true, 0.0f),
            F(328, 0, 0, 43, false, 0.0f),
            F(359, 0, 0, 43, false, 0.0f),
            F(390, -23, -21, 48, true, 0.0f),
            F(524, 0, 0, 43, false, 0.0f),
            F(526, 0, 0, 43, false, 0.0f),
            F(556, 0, 0, 43, false, 0.0f),
            F(588, 0, 0, 43, false, 0.0f),
            F(618, 0, 0, 43, false, 0.0f),
            F(648, 0, 0, 43, false, 0.0f),
            F(678, 0, 0, 43, false, 0.0f),
            F(708, 0, 0, 43, false, 0.0f),
            F(738, 0, 0, 43, false, 0.0f),
            F(753, 4, -3, 30, false, 0.0f),
            F(754, 4, -12, 30, true, 0.0f),
            F(761, -5, -12, 12, true, 0.0f),
            F(783, 4, -3, 30, false, 0.0f),
            F(819, 43, -35, 43, false, 0.0f),
            F(836, 43, -35, 43, false, 0.0f),
            F(866, 24, -7, 38, false, 0.7f),
            F(896, 24, -7, 38, false, 0.7f),
            F(926, 15, -4, 100, false, 3.5f),
            F(945, 15, -4, 100, false, 3.5f),
            F(976, 27, -9, 9, true, 0.0f),
            F(993, 11, -6, 30, false, 0.5f),
            F(1007, 64, -5, 13, true, 1.2f),
            F(1023, 44, -2, 30, false, 2.0f),
            F(1037, 85, -34, 10, true, 1.2f),
            F(1053, 44, -2, 30, false, 2.0f),
            F(1067, 86, -43, 10, true, 1.2f),
            F(1084, 91, -47, 30, false, 3.9f),
            F(1095, 91, -47, 30, false, 3.9f),
            F(1098, 115, -71, 7, true, 0.3f),
            F(1126, 102, -88, 70, false, 3.6f),
            F(1155, 102, -88, 70, false, 3.6f),
            F(1186, 94, -54, 73, false, 2.1f),
            F(1215, 94, -54, 73, false, 2.1f),
            F(1245, 94, -54, 73, false, 2.1f),
            F(1258, 94, -54, 73, false, 2.1f),
            F(1260, 119, -73, 5, true, 0.0f),
            F(1264, 119, -73, 4, true, 0.0f),
            F(1269, 119, -73, 4, true, 0.0f),
            F(1274, 119, -73, 6, true, 0.0f),
            F(1279, 119, -73, 8, true, 0.0f),
            F(1279, 119, -73, 8, false, 0.0f),
            F(1310, 119, -73, 8, false, 0.0f),
            F(1340, 111, -72, 30, false, 0.5f),
            F(1370, 111, -72, 30, false, 0.5f),
            F(1424, 118, -73, 3, false, 0.0f),
            F(1455, 98, -70, 30, false, 0.6f),
            F(1484, 98, -70, 30, false, 0.6f),
            F(1511, 98, -70, 30, false, 0.6f),
            F(1541, 98, -70, 30, false, 0.6f),
            F(1571, 98, -70, 30, false, 0.6f),
            F(1601, 98, -70, 30, false, 0.6f),
            F(1632, 98, -70, 30, false, 0.6f),
            F(1661, 98, -70, 30, false, 0.6f),
            F(1692, 98, -70, 30, false, 0.6f),
            F(1723, 115, -229, 50, false, 1.9f),
            F(1753, 115, -229, 50, false, 1.9f),
            F(1786, 251, -870, 13, true, 4.5f),
            F(1797, 139, -254, 30, false, 0.0f),
            F(1817, 632, -794, 10, true, 11.4f),
            F(1828, 566, -862, 30, false, 44.3f),
            F(1847, 854, -776, 14, true, 0.3f),
            F(1857, 566, -862, 30, false, 44.3f),
    )
    /** 首段上车站：虚构坐标，距等车位置约 190 米（常规的 120 米「走到站牌」不成立） */
    private val stop = lat(-260) to lng(140)
    private val center = lat(0) to lng(0)

    private sealed class E(val s: Int) {
        class Step(s: Int, val n: Int) : E(s)
        class Cell(s: Int) : E(s)
        class Fix(val f: F) : E(f.s)
    }

    private fun events(): List<E> =
        (steps.map { E.Step(it.first, it.second) } + cells.map { E.Cell(it) } + fixes.map { E.Fix(it) }).sortedBy { it.s }

    private class Outcome(val depart: DepartDetector.Result?, val waitAt: Long?, val boardDecidedAt: Long?, val boardAt: Long?)

    /** 按在线判定的顺序回放：步数、基站、定位依次喂给识别器；离开后在站静止则进入等车，再按离站规则判上车 */
    private fun replay(withCenter: Boolean): Outcome {
        val det = DepartDetector(if (withCenter) center else null)
        var waitLat = Double.NaN; var waitLng = Double.NaN; var waitAcc = 999f
        var waitAt: Long? = null; var lastAtStop = 0L; var stepsAtStop = -1L
        var boardDecided: Long? = null; var boardAt: Long? = null
        for (e in events()) {
            when (e) {
                is E.Step -> det.step(at(e.s), e.n.toLong())
                is E.Cell -> det.cellChange(at(e.s))
                is E.Fix -> {
                    val f = e.f; val t = at(f.s); val la = lat(f.dy); val ln = lng(f.dx)
                    det.fix(t, la, ln, f.acc.toFloat())
                    val d = det.result ?: continue
                    if (boardAt != null) continue
                    if (waitAt == null) {
                        val sd = DepartDetector.distM(la, ln, stop.first, stop.second)
                        if (StopWait.atStop(t, true, det.lastStepAt, d.at, sd, f.acc.toFloat())) {
                            waitAt = t; waitLat = la; waitLng = ln; waitAcc = f.acc.toFloat(); lastAtStop = t; stepsAtStop = det.steps
                        }
                        continue
                    }
                    if (StopWait.stillAtStop(waitLat, waitLng, la, ln, f.acc.toFloat())) {
                        lastAtStop = t; stepsAtStop = det.steps
                        if (f.acc < waitAcc) { waitLat = la; waitLng = ln; waitAcc = f.acc.toFloat() }
                        continue
                    }
                    val trusted = f.gps && f.acc <= 30
                    val dist = DepartDetector.distM(waitLat, waitLng, la, ln)
                    StopWait.leftStop(t, f.spd, trusted, dist, lastAtStop, det.steps - stepsAtStop)?.let { boardDecided = t; boardAt = it }
                }
            }
        }
        return Outcome(det.result, waitAt, boardDecided, boardAt)
    }

    @Test fun departsWhileWalkingOutWithoutWifi() {
        val o = replay(withCenter = true)
        val d = assertNotNullAnd(o.depart)
        assertEquals(DepartDetector.BY_MOVE, d.by)
        // 持续步行自约第 951 秒开始：离开时刻应落在启动后 15.5–17.5 分钟之间
        assertTrue("离开时刻 ${(d.at - t0) / 1000}", d.at in at(930)..at(1050))
        assertTrue("判定时刻 ${(d.decidedAt - t0) / 1000}", d.decidedAt in d.at..at(1080))
    }

    @Test fun departsWithoutLearnedCenter() {
        val d = assertNotNullAnd(replay(withCenter = false).depart)
        assertEquals(DepartDetector.BY_MOVE, d.by)
        assertTrue(d.at in at(930)..at(1050))
        assertTrue(d.decidedAt <= at(1100))
    }

    @Test fun pacingIndoorsBeforeLeavingIsIgnored() {
        // 第 580–820 秒在出发地内零散走动、基站数次变化：不应判定离开
        val o = replay(withCenter = true)
        assertTrue(o.depart!!.decidedAt > at(940))
    }

    @Test fun waitsAtStopThenBoardsSoonAfterBusLeaves() {
        val o = replay(withCenter = true)
        val w = assertNotNullAnd(o.waitAt)
        // 步行于约第 1098 秒结束，静止 1 分钟后进入在站等车
        assertTrue("等车 ${(w - t0) / 1000}", w in at(1150)..at(1300))
        // 车辆约于第 1700–1720 秒开出：应在第 1774–1864 秒（开出后约 1 分钟内）判定上车，上车时刻取最后一次在站定位
        val dec = assertNotNullAnd(o.boardDecidedAt)
        assertTrue("判定上车 ${(dec - t0) / 1000}", dec in at(1774)..at(1864))
        assertEquals(at(1692), o.boardAt)
    }

    @Test fun wifiDisconnectWithWalkingDeparts() {
        val det = DepartDetector()
        det.wifi(at(0), onPlace = true)
        // 连着家里 Wi-Fi 在屋内走动 60 秒：不判定
        for (s in 0..60 step 5) det.step(at(100 + s), (s * 2).toLong())
        det.fix(at(150), lat(0), lng(80), 10f)
        assertNull(det.result)
        // 出门：步行开始后 20 秒断开，再走 20 秒
        for (s in 0..40 step 5) det.step(at(300 + s), (200 + s * 2).toLong())
        det.wifi(at(320), onPlace = false)
        for (s in 45..60 step 5) det.step(at(300 + s), (200 + s * 2).toLong())
        val r = assertNotNullAnd(det.result)
        assertEquals(DepartDetector.BY_WIFI, r.by)
        assertEquals(at(300), r.at)
    }

    @Test fun wifiDisconnectWithoutWalkingDoesNotDepart() {
        val det = DepartDetector()
        det.wifi(at(0), onPlace = true)
        det.step(at(10), 0)
        det.wifi(at(100), onPlace = false)   // 仅切换到移动数据
        for (s in 110..400 step 30) det.step(at(s), 2)
        assertNull(det.result)
    }

    @Test fun walkingWithoutDisplacementDoesNotDepart() {
        val det = DepartDetector(center)
        det.fix(at(0), lat(0), lng(0), 20f)
        // 屋内持续走动 2 分钟、基站两次变化，定位始终在原处附近
        for (s in 0..120 step 5) {
            det.step(at(10 + s), (s * 1.6).toLong())
            if (s == 30 || s == 70) det.cellChange(at(10 + s))
            if (s % 20 == 0 && s > 0) det.fix(at(10 + s), lat(s % 3), lng(5), 20f)
        }
        assertNull(det.result)
    }

    @Test fun cellOnlyNeedsLongerWalk() {
        val det = DepartDetector()
        for (s in 0..60 step 5) { det.step(at(s), (s * 2).toLong()); if (s == 30 || s == 55) det.cellChange(at(s)) }
        assertNull(det.result)
        for (s in 65..85 step 5) det.step(at(s), (s * 2).toLong())
        assertNull(det.result)
        for (s in 90..95 step 5) det.step(at(s), (s * 2).toLong())
        assertEquals(DepartDetector.BY_CELL, det.result?.by)
    }

    @Test fun frozenStepGapStillCountsAsWalking() {
        // 进程冻结时步数记录间隔 80 秒，但平均步频 1.5 步/秒
        val det = DepartDetector(center)
        det.step(at(0), 0); det.step(at(80), 120); det.step(at(85), 130)
        det.fix(at(86), lat(90), lng(0), 10f)
        assertEquals(DepartDetector.BY_MOVE, det.result?.by)
        assertEquals(at(0), det.result?.at)
    }

    @Test fun externalMarkIsKept() {
        val det = DepartDetector()
        assertNotNull(det.markExternal(at(5), DepartDetector.BY_LEAVE_WIFI))
        for (s in 0..120 step 5) det.step(at(10 + s), (s * 2).toLong())
        assertEquals(DepartDetector.BY_LEAVE_WIFI, det.result?.by)
        assertNull(det.markExternal(at(200), DepartDetector.BY_AWAY))
    }

    @Test fun leaveStopRejectsWalkingAwayAndLongGaps() {
        // 步行离开（步数多）
        assertNull(StopWait.leftStop(at(100), 8f, true, 400.0, at(40), 200))
        // 车速不可信
        assertNull(StopWait.leftStop(at(100), 8f, false, 400.0, at(40), 0))
        // 距离不足
        assertNull(StopWait.leftStop(at(100), 8f, true, 120.0, at(40), 0))
        // 超过 4 分钟：须有步数记录、不偏离线路
        assertNull(StopWait.leftStop(at(600), 12f, true, 3000.0, at(40), null))
        assertNull(StopWait.leftStop(at(600), 12f, true, 3000.0, at(40), 0, onRoute = false))
        val est = StopWait.leftStop(at(600), 12f, true, 1200.0, at(40), 0, onRoute = true)
        assertEquals(at(400), est)
        // 超过 15 分钟不再判定
        assertNull(StopWait.leftStop(at(40 + 16 * 60), 12f, true, 3000.0, at(40), 0))
    }

    @Test fun atStopRequiresDepartureAndStillness() {
        assertTrue(!StopWait.atStop(at(500), false, at(100), at(50), 80.0, 20f))
        assertTrue(!StopWait.atStop(at(130), true, at(100), at(50), 80.0, 20f))
        assertTrue(StopWait.atStop(at(170), true, at(100), at(50), 80.0, 20f))
        assertTrue(!StopWait.atStop(at(170), true, at(100), at(50), 400.0, 20f))
        assertTrue(!StopWait.atStop(at(170), true, at(100), at(50), null, 20f))
    }

    @Test fun wifiHashIsSaltedAndOpaque() {
        val a = WifiHash.of("salt-a", "aa:bb:cc:dd:ee:ff")
        assertEquals(12, a.length)
        assertEquals(a, WifiHash.of("salt-a", "aa:bb:cc:dd:ee:ff"))
        assertNotEquals(a, WifiHash.of("salt-b", "aa:bb:cc:dd:ee:ff"))
        assertTrue(!a.contains("aa:bb"))
        assertTrue(!WifiHash.validBssid("02:00:00:00:00:00"))
        assertTrue(WifiHash.validBssid("aa:bb:cc:dd:ee:ff"))
    }

    @Test fun tripStatsAccumulatesStandby() {
        val s = TripStats()
        s.standby(true, 1_000L); s.standby(false, 61_000L); s.standby(true, 100_000L)
        assertEquals(60_000L, s.standbyMs)
        assertEquals(80_000L, s.standbyTotal(120_000L))
    }

    private fun <T> assertNotNullAnd(v: T?): T { assertNotNull(v); return v!! }
}
