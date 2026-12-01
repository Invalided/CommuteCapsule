package com.busnotice.commute.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.busnotice.commute.ReviewFeedback
import com.busnotice.commute.Trip
import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.engine.ReviewNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** 近期汇总可切换的指标：节点编号 → 显示名；同一指标在不同行程中可能缺失 */
private val METRICS = listOf(
    listOf("xfer_alert") to "换乘提醒",
    listOf("metro_board") to "地铁上车",
    listOf("alight") to "下车判定",
)

/** 一格的状态：节点按反馈优先、其次按与参考时刻的偏差评级 */
private class Cell(val level: Level, val node: ReviewNode?)

private fun feedbackLevel(fb: String?, alert: Boolean): Level? = when (fb) {
    null -> null
    ReviewFeedback.OK -> Level.GOOD
    ReviewFeedback.LATE -> Level.BAD
    ReviewFeedback.EARLY -> Level.FAIR
    // 判定类反馈只给方向、不给幅度，记为略偏
    ReviewFeedback.BEFORE, ReviewFeedback.AFTER -> if (alert) null else Level.FAIR
    else -> null
}

private class Stats(val n: Int, val good: Int, val fair: Int, val bad: Int, val typical: Double?)

/** 典型值：提醒类取提前量中位数，判定类取绝对误差中位数 */
private fun stats(cells: List<Cell>, alert: Boolean): Stats {
    val scored = cells.filter { it.level != Level.NONE }
    val ds = scored.mapNotNull { it.node?.deltaMin }.map { if (alert) it else Math.abs(it) }.sorted()
    return Stats(scored.size, scored.count { it.level == Level.GOOD }, scored.count { it.level == Level.FAIR },
        scored.count { it.level == Level.BAD }, ds.getOrNull(ds.size / 2))
}

/**
 * 近期汇总：顶部一句结论与三个数，下方点阵日历（每天一列、每条行程一行），点按进入当天时间轴。
 * 不做重跑，只统计手机当时的判定。
 */
@Composable
fun ReviewTrend(trips: List<Trip>, onOpenDay: (Trip, String) -> Unit) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    var span by remember { mutableStateOf(14) }
    var metric by remember { mutableStateOf(0) }
    val today = remember { LocalDate.now() }
    // 多取一个周期，用于与前一周期比较
    val allDays = remember(span) { (0 until span * 2).map { today.minusDays(it.toLong()).toString() } }
    val data by produceState<Map<String, Map<String, TripReviewStore.Day>>?>(null, span) {
        value = null
        value = withContext(Dispatchers.IO) { trips.associate { it.id to TripReviewStore.period(ctx, it, allDays) } }
    }
    val (ids, metricName) = METRICS[metric]
    val alert = metricName.endsWith("提醒")

    fun cell(trip: Trip, day: String): Cell? {
        val d = data?.get(trip.id)?.get(day) ?: return null
        val n = d.nodes.firstOrNull { it.id in ids } ?: return Cell(Level.NONE, null)
        val fb = feedbackLevel(ReviewFeedback.get(ctx, trip, day, n.id), n.alert)
        return Cell(fb ?: level(n), n)
    }

    Column {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(7, 14, 30).forEach { s -> GlassChip(selected = span == s, onClick = { span = s }, label = "$s 天") }
            Spacer(Modifier.width(8.dp))
            METRICS.forEachIndexed { i, m -> GlassChip(selected = metric == i, onClick = { metric = i }, label = m.second) }
        }
        val map = data
        if (map == null) { ReviewHint("正在统计…"); return@Column }
        val cur = allDays.take(span); val prev = allDays.drop(span)
        val now = stats(trips.flatMap { t -> cur.mapNotNull { cell(t, it) } }, alert)
        val before = stats(trips.flatMap { t -> prev.mapNotNull { cell(t, it) } }, alert)
        Spacer(Modifier.height(8.dp))
        GlassCard(padding = 14.dp) {
            if (now.n == 0) {
                Text("近 $span 天暂无可评估的$metricName。", fontSize = 15.sp)
            } else {
                val head = if (alert) "近 $span 天${metricName}准时 ${now.good} 次，晚到 ${now.bad} 次"
                else "近 $span 天${metricName}判定准确 ${now.good} 次，偏差较大 ${now.bad} 次"
                Text(head, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                // 与前一周期比较：按偏差较大（晚到）的占比，样本不足 3 次不比较
                if (before.n >= 3) {
                    val a = now.bad.toDouble() / now.n; val b = before.bad.toDouble() / before.n
                    val trend = when {
                        a < b - 0.05 -> "较前 $span 天改善"
                        a > b + 0.05 -> "较前 $span 天变差"
                        else -> "与前 $span 天持平"
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(trend, fontSize = 13.sp, color = if (a < b - 0.05) Fuse.BusGreen else if (a > b + 0.05) Fuse.MetroRed else Fuse.dim(dark))
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    if (alert) {
                        Figure("${now.bad}", "晚到次数", Fuse.MetroRed)
                        Figure("${now.fair}", "过早次数", Fuse.Amber)
                        Figure(now.typical?.let { if (it < 0) "晚 ${fmtMin(-it)} 分" else "${fmtMin(it)} 分" } ?: "—", "典型提前量", null)
                    } else {
                        Figure("${now.bad}", "偏差较大", Fuse.MetroRed)
                        Figure("${now.fair}", "略有偏差", Fuse.Amber)
                        Figure(now.typical?.let { "${fmtMin(it)} 分" } ?: "—", "典型误差", null)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        GlassCard(padding = 12.dp) {
            val scroll = rememberScrollState()
            LaunchedEffect(span, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Row(verticalAlignment = Alignment.Top) {
                Column {
                    Spacer(Modifier.height(18.dp))
                    trips.forEach { t ->
                        Box(Modifier.height(22.dp), contentAlignment = Alignment.CenterStart) {
                            Text(t.name, fontSize = 13.sp, maxLines = 1)
                        }
                    }
                }
                Spacer(Modifier.width(10.dp))
                Row(Modifier.horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    cur.reversed().forEach { day ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            val ld = LocalDate.parse(day)
                            Text(if (ld.dayOfMonth == 1 || day == cur.last()) "${ld.monthValue}/${ld.dayOfMonth}" else "${ld.dayOfMonth}",
                                fontSize = 10.sp, color = Fuse.dim(dark), modifier = Modifier.width(18.dp).height(18.dp), textAlign = TextAlign.Center)
                            trips.forEach { t ->
                                val c = cell(t, day)
                                Box(Modifier.size(18.dp, 22.dp).let { m -> if (c != null) m.clickable { onOpenDay(t, day) } else m },
                                    contentAlignment = Alignment.Center) {
                                    when {
                                        c == null -> Box(Modifier.size(10.dp).border(1.dp, Fuse.hairline(dark).copy(alpha = 0.6f), CircleShape))
                                        else -> Box(Modifier.size(12.dp).background(levelColor(c.level, dark), CircleShape))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        ReviewHint("绿色为准确，黄色为" + (if (alert) "过早" else "略有偏差") + "，红色为" + (if (alert) "晚到或未触发" else "偏差较大") +
            "，灰色为无参考，空心为当天无记录。有反馈的节点以反馈为准。点按圆点可查看当天时间轴。")
    }
}

@Composable
private fun Figure(value: String, label: String, color: androidx.compose.ui.graphics.Color?) {
    val dark = isSystemInDarkTheme()
    Column {
        Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = color ?: Fuse.ink(dark))
        Text(label, fontSize = 12.sp, color = Fuse.dim(dark))
    }
}
