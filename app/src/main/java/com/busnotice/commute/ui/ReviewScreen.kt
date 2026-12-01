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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.busnotice.commute.ReviewFeedback
import com.busnotice.commute.Trip
import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.TripStore
import com.busnotice.commute.engine.ReviewNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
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

/** 反馈选项：提醒类与判定类措辞不同，存储值见 [ReviewFeedback] */
internal fun options(alert: Boolean) =
    if (alert) listOf(ReviewFeedback.EARLY to "早了", ReviewFeedback.OK to "刚好", ReviewFeedback.LATE to "晚了")
    else listOf(ReviewFeedback.OK to "准确", ReviewFeedback.BEFORE to "实际更早", ReviewFeedback.AFTER to "实际更晚")

/** 行程回放：按天查看各项判定与提醒的时刻，与参考时刻对照，并逐项反馈 */
@Composable
fun ReviewScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val trips = remember { TripStore.all(ctx) }
    val daysByTrip by produceState<Map<String, List<String>>?>(null) {
        value = withContext(Dispatchers.IO) { trips.associate { it.id to TripReviewStore.days(ctx, it) } }
    }
    val withData = trips.filter { daysByTrip?.get(it.id).orEmpty().isNotEmpty() }
    var tripId by remember { mutableStateOf<String?>(null) }
    var dayPick by remember { mutableStateOf<String?>(null) }
    // 默认打开最近一次有记录的行程
    val trip: Trip? = withData.firstOrNull { it.id == tripId }
        ?: withData.maxByOrNull { daysByTrip?.get(it.id)?.firstOrNull().orEmpty() }
    val days = trip?.let { daysByTrip?.get(it.id) }.orEmpty()
    val day = dayPick?.takeIf { it in days } ?: days.firstOrNull()
    val result by produceState<TripReviewStore.Day?>(null, trip?.id, day) {
        value = null
        if (trip != null && day != null) value = withContext(Dispatchers.IO) { runCatching { TripReviewStore.load(ctx, trip, day) }.getOrNull() }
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
            item { ReviewHint("正在计算，首次打开需重跑此前的记录…") }
            return@GlassPage
        }
        reviewDayItems(
            trip, r,
            feedbackOf = { id -> fbVer.let { ReviewFeedback.get(ctx, trip, day, id) } },
            onFeedback = { id, v -> ReviewFeedback.set(ctx, trip, day, id, v); fbVer++ },
            expanded = expanded, onExpand = { expanded = it },
            onPickDay = { picking = true },
        )
    }
    if (picking && trip != null) {
        DayPicker(withData, daysByTrip.orEmpty(), trip.id, day, onDismiss = { picking = false }) { t, d ->
            tripId = t.id; dayPick = d; picking = false
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
/** 行程与日期选择：每条行程列出最近 14 天有记录的日期 */
@Composable
private fun DayPicker(trips: List<Trip>, days: Map<String, List<String>>, curTrip: String, curDay: String?, onDismiss: () -> Unit, onPick: (Trip, String) -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") } },
        title = { Text("选择行程与日期") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                trips.forEach { t ->
                    Text(t.name, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        days[t.id].orEmpty().take(14).forEach { d ->
                            GlassChip(selected = t.id == curTrip && d == curDay, onClick = { onPick(t, d) }, label = dayLabel(d))
                        }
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
