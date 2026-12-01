package com.busnotice.commute.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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

private fun deltaText(n: ReviewNode, rerun: Boolean = false): String {
    val at = if (rerun) n.rerunAt else n.phoneAt
    if (at == null) return if (n.alert) "未触发" else "未判定"
    val d = (if (rerun) n.rerunDeltaMin else n.deltaMin) ?: return "无参考"
    return if (n.alert) {
        if (d < 0) "晚到 ${fmtMin(-d)} 分" else "提前 ${fmtMin(d)} 分"
    } else when {
        d == 0.0 -> "与参考一致"
        d > 0 -> "判定晚 ${fmtMin(d)} 分"
        else -> "判定早 ${fmtMin(-d)} 分"
    }
}

private fun hm(t: Long?) = t?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalTime().let { x -> "%02d:%02d".format(x.hour, x.minute) } } ?: "—"

internal fun dayLabel(day: String): String {
    val today = LocalDate.now()
    return when (day) {
        today.toString() -> "今天"
        today.minusDays(1).toString() -> "昨天"
        else -> day.substring(5)
    }
}

/** 反馈选项：提醒类与判定类措辞不同，存储值见 [ReviewFeedback] */
private fun options(alert: Boolean) =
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

    GlassPage(title = "行程回放", onBack = onBack) {
        if (daysByTrip == null) { item { ReviewHint("正在读取记录…") }; return@GlassPage }
        if (trip == null || day == null) { item { ReviewHint("暂无行程记录。胶囊运行一次后，此处将显示当天的判定与提醒时刻。") }; return@GlassPage }
        item {
            Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassChip(selected = tab == 0, onClick = { tab = 0 }, label = "当天")
                GlassChip(selected = tab == 1, onClick = { tab = 1 }, label = "近期")
            }
        }
        if (tab == 1) {
            item { ReviewTrend(withData) { t, d -> tripId = t.id; dayPick = d; tab = 0 } }
            return@GlassPage
        }
        if (withData.size > 1) item {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                withData.forEach { t -> GlassChip(selected = t.id == trip.id, onClick = { tripId = t.id; dayPick = null }, label = t.name) }
            }
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (days.take(14) + listOfNotNull(day.takeIf { it !in days.take(14) })).forEach { d -> GlassChip(selected = d == day, onClick = { dayPick = d }, label = dayLabel(d)) }
            }
        }
        val r = result
        if (r == null) { item { ReviewHint("正在计算，首次打开需重跑此前的记录…") }; return@GlassPage }
        item {
            GlassCard(padding = 12.dp) {
                TimelineRow(dark, Level.NONE, "出门", hm(r.startAt), "胶囊启动", null, false) {}
                if (r.inAt != null) TimelineRow(dark, Level.NONE, "进站", hm(r.inAt), "参考时刻", null, false) {}
                r.nodes.forEach { n ->
                    val fb = remember(fbVer, trip.id, day, n.id) { ReviewFeedback.get(ctx, trip, day, n.id) }
                    val fbLabel = fb?.let { v -> options(n.alert).firstOrNull { it.first == v }?.second }
                    val sub = buildString {
                        append("手机 ").append(hm(n.phoneAt))
                        if (n.truthAt != null) append(" · 参考 ").append(hm(n.truthAt))
                        if (r.rerun && n.rerunAt != null) append(" · 重跑 ").append(hm(n.rerunAt))
                        if (fbLabel != null) append(" · 已反馈：").append(fbLabel)
                    }
                    // 重跑覆盖此节点且结果与手机当时不同时，在右侧第二行标出当前版本的偏差
                    val re = if (r.rerun && n.rerunAt != null && n.rerunAt != n.phoneAt) n else null
                    TimelineRow(dark, level(n), n.label, deltaText(n), sub, n, expanded == n.id,
                        rerunValue = re?.let { "当前版本：" + deltaText(it, true) }, rerunLevel = re?.let { level(it, true) }) {
                        expanded = if (expanded == n.id) null else n.id
                    }
                    if (expanded == n.id) {
                        Row(Modifier.padding(start = 26.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            options(n.alert).forEach { (v, label) ->
                                GlassChip(selected = fb == v, label = label, onClick = {
                                    // 再次点选已选项即撤回反馈
                                    ReviewFeedback.set(ctx, trip, day, n.id, if (fb == v) null else v); fbVer++
                                })
                            }
                        }
                    }
                }
                if (r.outAt != null) TimelineRow(dark, Level.NONE, "出站", hm(r.outAt), "参考时刻", null, false) {}
            }
        }
        item {
            ReviewHint(
                (if (r.hasTruth) "参考时刻由原始定位与基站记录推算，仅供对照，可能存在偏差。"
                else "当天未识别出地下时段，暂无参考时刻。") +
                    (if (r.rerun) "「当前版本」为用此前的记录学习后，以当前版本的判定规则重跑当天的结果。" else "") +
                    "点按节点可逐项反馈，反馈仅用于评估判定准确度，不会修改行程设置。"
            )
        }
    }
}

@Composable
private fun TimelineRow(
    dark: Boolean, level: Level, label: String, value: String, sub: String,
    node: ReviewNode?, expanded: Boolean,
    rerunValue: String? = null, rerunLevel: Level? = null, onClick: () -> Unit,
) {
    val m = Modifier.fillMaxWidth().let { if (node != null) it.clickable(onClick = onClick) else it }
    Row(m.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).background(levelColor(level, dark), CircleShape))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 15.sp, fontWeight = if (expanded) FontWeight.Bold else FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(sub, fontSize = 12.sp, color = Fuse.dim(dark))
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(value, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                color = if (level == Level.NONE) Fuse.dim(dark) else levelColor(level, dark))
            if (rerunValue != null && rerunLevel != null) {
                Spacer(Modifier.height(2.dp))
                Text(rerunValue, fontSize = 12.sp,
                    color = if (rerunLevel == Level.NONE) Fuse.dim(dark) else levelColor(rerunLevel, dark))
            }
        }
    }
}

@Composable
internal fun ReviewHint(text: String) {
    val dark = isSystemInDarkTheme()
    Text(text, fontSize = 12.sp, color = Fuse.dim(dark), modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
}
