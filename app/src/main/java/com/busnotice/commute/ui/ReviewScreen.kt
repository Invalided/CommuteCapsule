package com.busnotice.commute.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.busnotice.commute.CommuteService
import com.busnotice.commute.ReviewFeedback
import com.busnotice.commute.Trip
import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.TripStore
import com.busnotice.commute.engine.ReviewNode
import com.busnotice.commute.engine.TripReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** 提醒提前超过此分钟数视为过早，与离线成绩单一致 */
internal const val EARLY_MIN = 5.0

internal enum class Level { GOOD, FAIR, BAD, NONE }

internal fun level(n: ReviewNode, rerun: Boolean = false): Level {
    val d = if (rerun) n.rerunDeltaMin else n.deltaMin
    if ((if (rerun) n.rerunAt else n.phoneAt) == null) return if (n.alert && n.truthAt != null) Level.BAD else Level.NONE
    if (d == null) return Level.NONE
    return if (n.alert) when {
        d < 0 -> Level.BAD
        d > EARLY_MIN -> Level.FAIR
        else -> Level.GOOD
    } else when {
        Math.abs(d) <= 1.0 -> Level.GOOD
        Math.abs(d) <= 3.0 -> Level.FAIR
        else -> Level.BAD
    }
}

internal fun levelColor(l: Level, dark: Boolean) = when (l) {
    Level.GOOD -> Fuse.BusGreen
    Level.FAIR -> Fuse.Amber
    Level.BAD -> Fuse.MetroRed
    Level.NONE -> Fuse.dim(dark).copy(alpha = 0.5f)
}

internal fun fmtMin(x: Double) = if (x == Math.floor(x)) "%.0f".format(x) else "%.1f".format(x)

internal fun dayLabel(day: String): String {
    val today = LocalDate.now()
    return when (day) {
        today.toString() -> "今天"
        today.minusDays(1).toString() -> "昨天"
        else -> day.substring(5)
    }
}

/** 反馈选项：提醒类、预测类与判定类措辞不同，存储值见 [ReviewFeedback] */
internal fun options(n: ReviewNode) = when {
    n.id == TripReview.TRAIN_ARR -> listOf(ReviewFeedback.EARLY to "早了", ReviewFeedback.OK to "准确", ReviewFeedback.LATE to "晚了")
    n.alert -> listOf(ReviewFeedback.EARLY to "早了", ReviewFeedback.OK to "刚好", ReviewFeedback.LATE to "晚了")
    else -> listOf(ReviewFeedback.OK to "准确", ReviewFeedback.BEFORE to "实际更早", ReviewFeedback.AFTER to "实际更晚")
}

/** 行程进行中时的刷新间隔 */
private const val LIVE_REFRESH_MS = 30_000L

/**
 * 当天默认显示的行程：中午 12 点前显示当天最早出发的行程，之后显示最晚出发的行程；
 * 只在当天有记录的行程中选择。
 */
internal fun defaultTrip(tripsOnDay: List<Trip>, hour: Int): Trip? =
    if (hour < 12) tripsOnDay.minByOrNull { it.startMinute } else tripsOnDay.maxByOrNull { it.startMinute }

/** 行程回放：按天查看各项判定与提醒的时刻，与参考时刻对照，并逐项反馈 */
@Composable
fun ReviewScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val trips = remember { TripStore.all(ctx) }
    var tick by remember { mutableStateOf(0) }
    var daysByTrip by remember { mutableStateOf<Map<String, List<String>>?>(null) }
    LaunchedEffect(tick) {
        daysByTrip = withContext(Dispatchers.IO) { trips.associate { it.id to TripReviewStore.days(ctx, it) } }
    }
    val withData = trips.filter { daysByTrip?.get(it.id).orEmpty().isNotEmpty() }
    val allDays = daysByTrip?.values?.flatten()?.distinct()?.sortedDescending().orEmpty()
    var tripId by remember { mutableStateOf<String?>(null) }
    var dayPick by remember { mutableStateOf<String?>(null) }
    val day = dayPick?.takeIf { it in allDays } ?: allDays.firstOrNull()
    val tripsOnDay = trips.filter { day != null && day in daysByTrip?.get(it.id).orEmpty() }.sortedBy { it.startMinute }
    val trip: Trip? = tripsOnDay.firstOrNull { it.id == tripId } ?: defaultTrip(tripsOnDay, LocalTime.now().hour)
    val live = trip != null && day == LocalDate.now().toString() && CommuteService.runningTripId() == trip.id
    var result by remember(trip?.id, day) { mutableStateOf<TripReviewStore.Day?>(null) }
    LaunchedEffect(trip?.id, day, tick) {
        if (trip != null && day != null) {
            // 进行中的行程不做重跑：重跑需逐天回看历史，刷新频繁时代价过高；行程结束后打开即可查看
            val running = day == LocalDate.now().toString() && CommuteService.runningTripId() == trip.id
            result = withContext(Dispatchers.IO) { runCatching { TripReviewStore.load(ctx, trip, day, withRerun = !running) }.getOrNull() }
        }
    }
    // 行程进行中：停留在当天页时定时刷新
    LaunchedEffect(live) {
        while (live) { delay(LIVE_REFRESH_MS); tick++ }
    }
    var expanded by remember(trip?.id, day) { mutableStateOf<String?>(null) }
    var fbVer by remember { mutableStateOf(0) }
    var tab by remember { mutableStateOf(0) }

    var picking by remember { mutableStateOf(false) }

    GlassPage(title = "行程回放", onBack = onBack, actions = {
        if (trip != null && day != null) GlassChip(selected = false, onClick = { tab = 1 - tab }, label = if (tab == 0) "近期" else "当天")
    }) {
        if (daysByTrip == null) { item { ReviewHint("正在读取记录…") }; return@GlassPage }
        if (trip == null || day == null) { item { ReviewHint("暂无行程记录。胶囊运行一次后，此处将显示当天的判定与提醒时刻。") }; return@GlassPage }
        if (tab == 1) {
            item { ReviewTrend(withData) { t, d -> tripId = t.id; dayPick = d; tab = 0 } }
            return@GlassPage
        }
        val r = result
        if (r == null) {
            item { ReviewHint(if (live) "正在读取进行中的行程…" else "正在计算，首次打开需重跑此前的记录…") }
            return@GlassPage
        }
        reviewDayItems(
            trip, r, tripsOnDay, onPickTrip = { tripId = it.id },
            feedbackOf = { id -> fbVer.let { ReviewFeedback.get(ctx, trip, day, id) } },
            onFeedback = { id, v -> ReviewFeedback.set(ctx, trip, day, id, v); fbVer++ },
            expanded = expanded, onExpand = { expanded = it },
            onPickDay = { picking = true },
            live = live,
        )
    }
    if (picking && day != null) {
        DayPicker(allDays, day, onDismiss = { picking = false }) { d -> dayPick = d; picking = false }
    }
}

/** 日期选择：列出最近 30 个有记录的日期 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DayPicker(days: List<String>, curDay: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") } },
        title = { Text("选择日期") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    days.take(30).forEach { d ->
                        GlassChip(selected = d == curDay, onClick = { onPick(d) }, label = dayLabel(d) + " " + weekdayOf(d))
                    }
                }
            }
        },
    )
}

@Composable
internal fun ReviewHint(text: String) {
    val dark = isSystemInDarkTheme()
    Text(text, fontSize = 12.sp, color = Fuse.dim(dark), modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
}
