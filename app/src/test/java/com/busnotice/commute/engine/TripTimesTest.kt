package com.busnotice.commute.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 行程回放的各段下车与到达时刻。记录为虚构数据：时刻为相对值，坐标为任意位置，
 * 事件名称与字段与在线记录一致（boarded、ride_end、tail_start、tail_dwell、tail_end、place、finish）。
 */
class TripTimesTest {
    private val t0 = 1_000_000_000_000L
    private fun at(min: Int, sec: Int = 0) = t0 + min * 60_000L + sec * 1_000L

    /** 由基准点向北偏移 [north] 米、向东偏移 [east] 米 */
    private fun pt(north: Double, east: Double = 0.0) = Point(10.0 + north / 111_195.0, 20.0 + east / 109_500.0)

    private val busStop = pt(-3_000.0)
    private val transfer = pt(0.0)
    private val exit = pt(8_000.0)

    private fun ev(t: Long, e: String, vararg kv: Pair<String, Any?>) =
        JSONObject().put("k", "ev").put("t", t).put("e", e).also { o -> kv.forEach { (k, v) -> o.put(k, v) } }

    private fun loc(t: Long, p: Point, spd: Double?, acc: Double = 8.0, prov: String = "gps") =
        JSONObject().put("k", "loc").put("t", t).put("ft", t).put("p", prov).put("lat", p.lat).put("lng", p.lng)
            .put("acc", acc).also { if (spd != null) it.put("spd", spd) }

    private fun step(t: Long, n: Long) = JSONObject().put("k", "step").put("t", t).put("ts", t).put("n", n)

    /** 上班：公交接地铁，参考答案直接给出 */
    private val toWork = TruthCfg(
        key = "k1", name = "上班", fromHour = 0, toHour = 24,
        legs = listOf(TruthLeg(false, busStop, transfer), TruthLeg(true, transfer, exit)),
        isMetroTac = { false }, arrivePoint = exit,
    )

    /** 下班：地铁接公交 */
    private val toHome = TruthCfg(
        key = "k2", name = "下班", fromHour = 0, toHour = 24,
        legs = listOf(TruthLeg(true, exit, transfer), TruthLeg(false, transfer, busStop)),
        isMetroTac = { false }, arrivePoint = busStop,
    )

    private fun truth(vararg kv: Pair<String, Long>) = Truth().also { tr -> kv.forEach { (k, v) -> tr.v[k] = v } }

    /** 公交行驶段：从 [from] 分钟起每 30 秒一条行驶中的定位，逐步接近换乘站，[stopAt] 分钟停稳 */
    private fun busRide(from: Int, stopAt: Int): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        var m = from * 60
        while (m < stopAt * 60) {
            val left = (stopAt * 60 - m) * 8.0
            out += loc(at(0, m), pt(-left + 30.0), 8.0)
            m += 30
        }
        out += loc(at(stopAt, 5), pt(30.0), 0.4)
        return out
    }

    private fun sorted(rows: List<JSONObject>) = rows.sortedBy { it.getLong("t") }

    @Test
    fun transferTripTakesBusAlightFromSpeedAndArrivalFromDwell() {
        val rows = ArrayList<JSONObject>()
        rows += ev(at(0), "start", "trip" to "上班")
        rows += ev(at(0, 1), "place", "label" to "HOME")
        rows += ev(at(10), "boarded", "leg" to 0, "at" to at(10))
        rows += busRide(10, 25)
        rows += ev(at(33), "boarded", "leg" to 1, "at" to at(33))
        rows += ev(at(50), "ride_end", "by" to "loc")
        rows += ev(at(50), "tail_start", "by" to "ride_loc")
        // 出站后步行约 4 分钟，随后停留；停留期间有一条跳动约 120 米的网络定位
        val door = pt(8_250.0)
        for (s in 0 until 240 step 30) rows += loc(at(50, s), pt(8_000.0 + s), 1.3, 30.0, "network")
        rows += loc(at(54, 10), door, 0.3, 30.0, "network")
        rows += loc(at(55, 0), pt(8_370.0), 5.0, 30.0, "network")
        for (s in 0..300 step 30) rows += loc(at(56, s), door, 0.0, 30.0, "network")
        var n = 1_000L
        for (s in 0..240 step 5) { rows += step(at(50, s), n); n += 9 }
        rows += step(at(55, 30), n + 4)
        rows += ev(at(61, 30), "tail_dwell", "after" to 690, "spread" to 0, "acc" to 30)
        rows += ev(at(61, 30), "tail_end", "after" to 690)
        rows += ev(at(61, 30), "finish", "leg" to 1, "riding" to true)
        val tr = truth("bus_board" to at(10), "in" to at(28), "dep" to at(34), "arr" to at(49, 30))
        val lt = TripReview.legTimes(toWork, sorted(rows), tr)

        assertEquals(at(25, 5), lt.alight[0])
        assertEquals(TripReview.By.BUS_SPEED, lt.alightBy[0])
        assertEquals(at(49, 30), lt.alight[1])
        assertEquals(TripReview.By.REF_ARR, lt.alightBy[1])
        // 停留判定被跳动的定位截断于 56 分；停留前的持续步行在 54 分结束，取步行结束时刻
        assertEquals(at(54), lt.end)
        assertEquals(TripReview.By.DWELL, lt.endBy)
        assertNull(lt.endMissing)
    }

    @Test
    fun arrivalFallsBackToEnteringDestinationWhenNoDwell() {
        val rows = ArrayList<JSONObject>()
        rows += ev(at(0), "start", "trip" to "上班")
        rows += ev(at(0, 1), "place", "label" to "HOME")
        rows += ev(at(10), "boarded", "leg" to 0, "at" to at(10))
        rows += busRide(10, 25)
        rows += ev(at(33), "boarded", "leg" to 1, "at" to at(33))
        rows += ev(at(50), "ride_end", "by" to "loc")
        rows += ev(at(50), "tail_start", "by" to "ride_loc")
        rows += ev(at(52), "place", "label" to "WORK")
        rows += ev(at(52, 20), "place", "label" to "ON_THE_WAY")
        rows += ev(at(53, 40), "place", "label" to "WORK")
        rows += loc(at(60), pt(8_200.0), 0.0)
        val tr = truth("bus_board" to at(10), "in" to at(28), "dep" to at(34), "arr" to at(49, 30))
        val lt = TripReview.legTimes(toWork, sorted(rows), tr)

        // 进出范围边界的跳变取最后一次进入
        assertEquals(at(53, 40), lt.end)
        assertEquals(TripReview.By.PLACE + ":WORK", lt.endBy)
    }

    @Test
    fun recordCutAfterAlightReportsWhatIsMissing() {
        val rows = ArrayList<JSONObject>()
        rows += ev(at(0), "start", "trip" to "上班")
        rows += ev(at(0, 1), "place", "label" to "HOME")
        rows += ev(at(10), "boarded", "leg" to 0, "at" to at(10))
        rows += busRide(10, 25)
        rows += ev(at(33), "boarded", "leg" to 1, "at" to at(33))
        rows += ev(at(50), "ride_end", "by" to "loc")
        rows += ev(at(50), "tail_start", "by" to "ride_loc")
        rows += loc(at(50, 40), pt(8_020.0), 1.2)
        val tr = truth("bus_board" to at(10), "in" to at(28), "dep" to at(34), "arr" to at(49, 30))
        val lt = TripReview.legTimes(toWork, sorted(rows), tr)

        assertNull(lt.end)
        assertEquals(TripReview.Missing.CUT, lt.endMissing)
        assertEquals(at(50, 40), lt.cutAt)
        assertEquals(at(25, 5), lt.alight[0])
    }

    @Test
    fun recordGapDuringBusRideUsesFirstFixNearTransfer() {
        val rows = ArrayList<JSONObject>()
        rows += ev(at(0), "start", "trip" to "上班")
        rows += ev(at(0, 1), "place", "label" to "HOME")
        rows += loc(at(5), pt(-6_000.0), 1.2)
        // 进程中断约 20 分钟，恢复后已在换乘站附近
        rows += ev(at(26), "start", "trip" to "上班")
        rows += ev(at(26, 5), "boarded", "leg" to 0, "at" to at(18))
        rows += loc(at(25, 30), pt(40.0), 3.0)
        rows += ev(at(33), "boarded", "leg" to 1, "at" to at(33))
        val tr = truth("in" to at(27), "dep" to at(34), "arr" to at(49, 30))
        val lt = TripReview.legTimes(toWork, sorted(rows), tr)

        assertEquals(at(18), lt.board[0])
        assertEquals(at(25, 30), lt.alight[0])
        assertEquals(TripReview.By.GAP_NEAR, lt.alightBy[0])
    }

    @Test
    fun homeTripAlightingInsideHomeAreaArrivesAtAlight() {
        val rows = ArrayList<JSONObject>()
        rows += ev(at(0), "start", "trip" to "下班")
        rows += ev(at(0, 1), "place", "label" to "WORK")
        rows += ev(at(0, 2), "place", "label" to "ON_THE_WAY")
        rows += ev(at(5), "boarded", "leg" to 0, "at" to at(5))
        rows += ev(at(21), "alight_detect", "leg" to 0, "by" to "hmm_term", "at" to at(21))
        rows += ev(at(30), "boarded", "leg" to 1, "at" to at(30))
        // 公交驶近下车站并停稳；下车站位于家的范围内
        for (s in 0 until 600 step 30) rows += loc(at(50, s), pt(-3_000.0 - (600 - s) * 8.0), 8.0)
        rows += ev(at(59, 40), "place", "label" to "HOME")
        rows += loc(at(60, 5), busStop, 0.3)
        rows += ev(at(60, 20), "ride_end", "by" to "loc")
        rows += ev(at(60, 20), "tail_start", "by" to "ride_loc")
        rows += loc(at(61), busStop, 0.0)
        val lt = TripReview.legTimes(toHome, sorted(rows), truth("dep" to at(6)))

        assertEquals(at(21), lt.alight[0])
        assertEquals(TripReview.By.DETECT, lt.alightBy[0])
        assertEquals(at(60, 5), lt.alight[1])
        assertEquals(TripReview.By.BUS_SPEED, lt.alightBy[1])
        assertEquals(at(60, 5), lt.end)
        assertEquals(TripReview.By.PLACE_AT_ALIGHT + ":HOME", lt.endBy)
    }

    @Test
    fun walkEndRequiresSustainedWalking() {
        val rows = ArrayList<JSONObject>()
        var n = 0L
        for (s in 0..60 step 5) { rows += step(at(1, s), n); n += 9 }
        rows += step(at(3), n + 3)
        rows += step(at(3, 5), n + 11)
        assertEquals(at(2), TripReview.walkEnd(rows, at(0), at(5)))
    }
    /** 本趟范围：误启动后重开、被杀后恢复属于同一趟；已结束后另开的一趟或间隔过久的手动开始为新的一趟 */
    @Test
    fun tripStartsSeparateTripsOnly() {
        val rows = sorted(listOf(
            ev(at(0), "start"), ev(at(0, 1), "false_start"), ev(at(0, 2), "finish"),
            ev(at(1), "start"), ev(at(5), "boarded", "leg" to 0, "at" to at(5)),
            ev(at(20), "start"), ev(at(20, 1), "run", "restart" to true), ev(at(20, 1), "diag", "msg" to TripReview.RESUMED_MSG + "：第 2 段"),
            ev(at(40), "tail_end"), ev(at(40), "finish"),
            ev(at(45), "start"), ev(at(46), "user_end"),
            ev(at(300), "start"),
        ))
        assertEquals(listOf(at(0), at(45), at(300)), TripReview.tripStarts(rows))
        assertEquals(at(0), TripReview.tripStartAt(rows, at(5)))
        assertEquals(at(45), TripReview.tripStartAt(rows, at(250)))
    }
}
