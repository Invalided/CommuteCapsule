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
            ReviewNode("bus_board", "公交上车", false, at(8, 47), null),
            ReviewNode("home_alert", "到达提醒", true, at(9, 3), at(9, 4)),
        ),
        hasTruth = true, rerun = true,
        legBoard = listOf(at(8, 24), at(8, 47)), legAlight = listOf(at(8, 41), at(9, 5)), endAt = at(9, 14),
        busStopAt = at(8, 45),
    )

    /** 行程进行中：只发生到地铁上车，下车与到达尚未记录 */
    private val liveData = data.copy(
        nodes = data.nodes.take(2) + data.nodes.drop(2).map { it.copy(phoneAt = null, truthAt = null, rerunAt = null) },
        outAt = null, legBoard = listOf(at(8, 24), null), legAlight = listOf(null, null), endAt = null, busStopAt = null,
        rerun = false, ended = false,
    )

    private fun shoot(name: String, open: String?, fontScale: Float = 1f, d: TripReviewStore.Day = data, live: Boolean = false) =
        captureRoboImage("build/outputs/roborazzi/$name.png") {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                AppTheme {
                    var fb by remember { mutableStateOf(mapOf("xfer_alert" to ReviewFeedback.OK)) }
                    GlassPage(title = "行程回放", onBack = {}, actions = { GlassChip(selected = false, onClick = {}, label = "近期") }) {
                        reviewDayItems(trip, d, listOf(trip, back), {}, { fb[it] }, { id, v -> fb = fb + (id to (v ?: "")) }, open, {},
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

    @Test @Config(qualifiers = "w360dp-h1600dp-xxhdpi")
    fun dayLarge() = shoot("review_day_large", null, fontScale = 1.3f)

    @Test @Config(qualifiers = "w360dp-h1700dp-xxhdpi")
    fun dayLargeExpanded() = shoot("review_day_large_expanded", "metro_board", fontScale = 1.3f)

    @Test @Config(qualifiers = "w360dp-h1700dp-xxhdpi")
    fun dayLargeTrainExpanded() = shoot("review_day_large_train", TripReview.TRAIN_ARR, fontScale = 1.3f)
}
