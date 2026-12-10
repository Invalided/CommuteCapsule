package com.busnotice.commute.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.busnotice.commute.Candidate
import com.busnotice.commute.DepartDetector
import com.busnotice.commute.Leg
import com.busnotice.commute.ReviewFeedback
import com.busnotice.commute.Trip
import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.engine.BusBoardShadow
import com.busnotice.commute.engine.ReviewNode
import com.busnotice.commute.engine.TripReview
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

/**
 * 行程回放当天页的截图，用于与设计稿逐项对照。数据与站名均为虚构。
 * 输出到 app/build/outputs/roborazzi/，由 CI 作为构建产物上传。
 * 含默认字号与大字号（1.3 倍、宽 360dp）两组。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h1400dp-xxhdpi")
class ReviewScreenshotTest {
    private val day = "2026-11-30"
    private fun at(h: Int, m: Int, s: Int = 0) =
        LocalDate.parse(day).atTime(h, m, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** 公交上车影子判定（新规则）的虚构结果 */
    private fun shadow(at: Long, anchor: Long) = BusBoardShadow.Outcome(
        BusBoardShadow.Result(at, BusBoardShadow.BY_WALK_TURN, anchor, BusBoardShadow.ANCHOR_GPS, 22.0, 0.9, 6, 4.2, 40), null)

    private val trip = Trip(
        name = "上班", startMinute = 8 * 60,
        legs = listOf(
            Leg(listOf(Candidate(Candidate.Type.METRO, "星河线", "云杉路", Double.NaN, Double.NaN)), rideMin = 10),
            Leg(listOf(Candidate(Candidate.Type.BUS, "K7", "望湖站", Double.NaN, Double.NaN)), rideMin = 10),
        ),
    )
    private val back = Trip(name = "下班", startMinute = 18 * 60, legs = trip.legs.reversed())

    private val data = TripReviewStore.Day(
        day = day, startAt = at(8, 3), inAt = at(8, 20), outAt = at(8, 42),
        departAt = at(8, 12), departBy = DepartDetector.BY_MOVE,
        nodes = listOf(
            ReviewNode(TripReview.TRAIN_ARR, "列车到站", true, at(8, 23, 10), null),
            ReviewNode("metro_board", "地铁上车", false, at(8, 25, 30), at(8, 24), rerunAt = at(8, 24, 20)),
            ReviewNode("xfer_alert", "换乘提醒", true, at(8, 39), at(8, 41)),
            ReviewNode("alight", "下车判定", false, at(8, 41, 10), at(8, 41)),
            ReviewNode("bus_board", "公交上车", false, at(8, 47), null, shadow = shadow(at(8, 45, 52), at(8, 46, 40))),
            ReviewNode("home_alert", "到达提醒", true, at(9, 3), at(9, 4)),
        ),
        hasTruth = true, rerun = true,
        legBoard = listOf(at(8, 24), at(8, 47)), legAlight = listOf(at(8, 41), at(9, 5)), endAt = at(9, 14),
        busStopAt = at(8, 45),
        legAlightBy = listOf(TripReview.By.REF_ARR, TripReview.By.BUS_SPEED), endBy = TripReview.By.DWELL,
    )

    /** 公交换乘地铁的行程：公交下车由车速判定，到达由下车后的停留判定 */
    private val transferTrip = Trip(
        name = "上班", startMinute = 7 * 60 + 40,
        legs = listOf(
            Leg(listOf(Candidate(Candidate.Type.BUS, "K7", "望湖站", Double.NaN, Double.NaN)), rideMin = 15),
            Leg(listOf(Candidate(Candidate.Type.METRO, "星河线", "云杉路", Double.NaN, Double.NaN)), rideMin = 16),
        ),
    )
    private val transferData = TripReviewStore.Day(
        day = day, startAt = at(7, 40), inAt = at(8, 30), outAt = at(8, 54),
        departAt = at(7, 52), departBy = DepartDetector.BY_MOVE,
        nodes = listOf(
            ReviewNode("bus_board", "公交上车", false, at(8, 5), at(8, 4), shadow = shadow(at(7, 58, 40), at(8, 4)), tapAt = at(7, 58, 31)),
            ReviewNode("xfer_alert", "换乘提醒", true, at(8, 18), at(8, 21)),
            ReviewNode(TripReview.TRAIN_ARR, "列车到站", true, at(8, 31), null),
            ReviewNode("metro_board", "地铁上车", false, at(8, 33), at(8, 37)),
            ReviewNode("arrive_alert", "到站提醒", true, at(8, 50), at(8, 53)),
        ),
        hasTruth = true, rerun = false,
        legBoard = listOf(at(8, 4), at(8, 37)), legAlight = listOf(at(8, 21, 55), at(8, 53)), endAt = at(8, 58, 25),
        busStopAt = at(7, 58),
        legAlightBy = listOf(TripReview.By.BUS_SPEED, TripReview.By.REF_ARR), endBy = TripReview.By.DWELL,
    )

    /** 行程进行中：只发生到地铁上车，下车与到达尚未记录 */
    private val liveData = data.copy(
        nodes = data.nodes.take(2) + data.nodes.drop(2).map { it.copy(phoneAt = null, truthAt = null, rerunAt = null) },
        outAt = null, legBoard = listOf(at(8, 24), null), legAlight = listOf(null, null), endAt = null, busStopAt = null,
        rerun = false, ended = false,
    )

    private fun shoot(name: String, open: String?, fontScale: Float = 1f, d: TripReviewStore.Day = data, live: Boolean = false, t: Trip = trip) =
        captureRoboImage("build/outputs/roborazzi/$name.png") {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                AppTheme {
                    var fb by remember { mutableStateOf(mapOf("xfer_alert" to ReviewFeedback.OK)) }
                    GlassPage(title = "行程回放", onBack = {}, actions = { GlassChip(selected = false, onClick = {}, label = "近期") }) {
                        reviewDayItems(t, d, listOf(t, back), {}, { fb[it] }, { id, v -> fb = fb + (id to (v ?: "")) }, open, {},
                            onPickDay = {}, live = live, now = at(8, 31))
                    }
                }
            }
        }

    @Test fun day() = shoot("review_day", null)

    @Test fun dayExpanded() = shoot("review_day_expanded", "metro_board")

    @Test fun dayLive() = shoot("review_day_live", null, d = liveData, live = true)

    /** 未识别离开出发地：「出门」取胶囊启动时刻并注明 */
    @Test fun dayNoDepart() = shoot("review_day_no_depart", null, d = data.copy(departAt = null, departBy = null))

    /** 公交换乘地铁：各段下车与到达节点、末段步行，整趟时长超过 1 小时 */
    @Test @Config(qualifiers = "w400dp-h1900dp-xxhdpi")
    fun dayTransfer() = shoot("review_day_transfer", null, d = transferData, t = transferTrip)

    /** 下车后记录中断：整趟时长按已知时刻加和（全程至少 N 分），路线条末尾为「缺失」段，到达节点写明缺少的内容 */
    private val noArrivalData = transferData.copy(
        endAt = null, endBy = null, endMissing = TripReview.Missing.CUT, cutAt = at(8, 53, 40),
        nodes = transferData.nodes.map { if (it.id == "bus_board") it.copy(shadow = BusBoardShadow.Outcome(null, BusBoardShadow.MISS_ACTION), tapAt = null) else it })

    @Test @Config(qualifiers = "w400dp-h1900dp-xxhdpi")
    fun dayNoArrival() = shoot("review_day_no_arrival", null, d = noArrivalData, t = transferTrip)

    /** 同上，大字号（1.3 倍、宽 360dp） */
    @Test @Config(qualifiers = "w360dp-h2100dp-xxhdpi")
    fun dayLargeNoArrival() = shoot("review_day_large_no_arrival", null, fontScale = 1.3f, d = noArrivalData, t = transferTrip)

    /** 同上，窄屏（宽 320dp）与大字号 */
    @Test @Config(qualifiers = "w320dp-h2300dp-xxhdpi")
    fun dayNarrowNoArrival() = shoot("review_day_narrow_no_arrival", null, fontScale = 1.3f, d = noArrivalData, t = transferTrip)

    /** 公交上车节点展开：新规则的依据与刷卡对照 */
    @Test @Config(qualifiers = "w400dp-h1900dp-xxhdpi")
    fun dayTransferBusExpanded() = shoot("review_day_transfer_bus", "bus_board", d = transferData, t = transferTrip)

    /** 大字号（1.3 倍、宽 360dp）下的公交上车节点展开 */
    @Test @Config(qualifiers = "w360dp-h2100dp-xxhdpi")
    fun dayLargeTransferBusExpanded() = shoot("review_day_large_transfer_bus", "bus_board", fontScale = 1.3f, d = transferData, t = transferTrip)

    @Test @Config(qualifiers = "w360dp-h1600dp-xxhdpi")
    fun dayLarge() = shoot("review_day_large", null, fontScale = 1.3f)

    @Test @Config(qualifiers = "w360dp-h1700dp-xxhdpi")
    fun dayLargeExpanded() = shoot("review_day_large_expanded", "metro_board", fontScale = 1.3f)

    /** 列车到站无预测：节点保持在地铁上车之前，展开后说明原因且不提供反馈 */
    @Test @Config(qualifiers = "w400dp-h1900dp-xxhdpi")
    fun dayNoTrainPrediction() = shoot("review_day_no_train", TripReview.TRAIN_ARR, d = transferData.copy(
        nodes = transferData.nodes.map { if (it.id == TripReview.TRAIN_ARR) it.copy(phoneAt = null) else it }), t = transferTrip)

    @Test @Config(qualifiers = "w360dp-h1700dp-xxhdpi")
    fun dayLargeTrainExpanded() = shoot("review_day_large_train", TripReview.TRAIN_ARR, fontScale = 1.3f)
}
