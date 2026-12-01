package com.busnotice.commute.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.busnotice.commute.Candidate
import com.busnotice.commute.Leg
import com.busnotice.commute.Trip
import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.engine.ReviewNode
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
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h1300dp-xxhdpi")
class ReviewScreenshotTest {
    private val day = "2026-11-30"
    private fun at(h: Int, m: Int, s: Int = 0) =
        LocalDate.parse(day).atTime(h, m, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val trip = Trip(
        name = "上班",
        legs = listOf(
            Leg(listOf(Candidate(Candidate.Type.METRO, "星河线", "云杉路", Double.NaN, Double.NaN)), rideMin = 18),
            Leg(listOf(Candidate(Candidate.Type.BUS, "K7", "望湖站", Double.NaN, Double.NaN)), rideMin = 12),
        ),
    )

    private val data = TripReviewStore.Day(
        day = day, startAt = at(8, 12), inAt = at(8, 21), outAt = at(8, 41),
        nodes = listOf(
            ReviewNode("metro_board", "地铁上车", false, at(8, 25, 30), at(8, 24), rerunAt = at(8, 24, 20)),
            ReviewNode("xfer_alert", "换乘提醒", true, at(8, 39), at(8, 41)),
            ReviewNode("alight", "下车判定", false, at(8, 41, 10), at(8, 41)),
            ReviewNode("bus_board", "公交上车", false, at(8, 47), null),
            ReviewNode("arrive_alert", "到站提醒", true, at(8, 58), at(8, 59)),
        ),
        hasTruth = true, rerun = true,
    )

    private fun shoot(name: String, open: String?) = captureRoboImage("build/outputs/roborazzi/$name.png") {
        AppTheme {
            var fb by remember { mutableStateOf(mapOf("xfer_alert" to com.busnotice.commute.ReviewFeedback.OK)) }
            GlassPage(title = "行程回放", onBack = {}, actions = { GlassChip(selected = false, onClick = {}, label = "近期") }) {
                reviewDayItems(trip, data, { fb[it] }, { id, v -> fb = fb + (id to (v ?: "")) }, open, {}, onPickDay = {})
            }
        }
    }

    @Test fun day() = shoot("review_day", null)

    @Test fun dayExpanded() = shoot("review_day_expanded", "metro_board")
}
