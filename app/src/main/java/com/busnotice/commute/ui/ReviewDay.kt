package com.busnotice.commute.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.busnotice.commute.Candidate
import com.busnotice.commute.Trip
import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.engine.ReviewNode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 公交段在路线条上的颜色；不用绿色，以免与「准确」的绿色混淆 */
private val BusBlue = Color(0xFF3B7BE0)

private val WEEK = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

internal fun dayTitle(day: String): String {
    val d = LocalDate.parse(day)
    return "${day.substring(5)} ${WEEK[d.dayOfWeek.value - 1]}"
}

private fun local(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalTime()
internal fun hm(t: Long?) = t?.let { local(it).let { x -> "%02d:%02d".format(x.hour, x.minute) } } ?: "—"
private fun hms(t: Long?) = t?.let { local(it).let { x -> "%02d:%02d:%02d".format(x.hour, x.minute, x.second) } } ?: "—"

/** 偏差文字：提醒类为提前量，判定类为误差；|误差| ≤ 0.5 分记为「准」 */
private fun resultText(n: ReviewNode, rerun: Boolean): String {
    val at = if (rerun) n.rerunAt else n.phoneAt
    if (at == null) return if (n.alert) "未触发" else "未判定"
    val d = (if (rerun) n.rerunDeltaMin else n.deltaMin)
    if (n.alert) return when {
        d == null -> "已提醒 · 无参考"
        d < 0 -> "晚到 ${fmtMin(-d)} 分"
        else -> "提前 ${fmtMin(d)} 分"
    }
    val head = "判定 " + hms(at)
    return when {
        d == null -> "$head · 无参考"
        Math.abs(d) <= 0.5 -> "$head · 准"
        d > 0 -> "$head · 晚 ${fmtMin(d)} 分"
        else -> "$head · 早 ${fmtMin(-d)} 分"
    }
}

/** 时间轴的一项：节点或仅有参考时刻的端点 */
private class Entry(val at: Long?, val title: String, val node: ReviewNode?, val note: String? = null)

/** 当天页的全部内容（标题、路线条、时间轴、说明），供行程回放页与截图测试共用 */
internal fun LazyListScope.reviewDayItems(
    trip: Trip,
    r: TripReviewStore.Day,
    feedbackOf: (String) -> String?,
    onFeedback: (String, String?) -> Unit,
    expanded: String?,
    onExpand: (String?) -> Unit,
    onPickDay: (() -> Unit)?,
) {
    item { DayHeader(trip, r.day, onPickDay) }
    if (trip.legs.isNotEmpty()) item { RouteBar(trip) }
    item { Timeline(r, feedbackOf, onFeedback, expanded, onExpand) }
    item {
        ReviewHint(
            (if (r.hasTruth) "左侧时刻：判定类为参考时刻，提醒类为提醒发出时刻。参考时刻由原始定位与基站记录推算，仅供对照，可能存在偏差。"
            else "当天未识别出地下时段，暂无参考时刻。") +
                "点按节点可查看详情、当前版本的重跑结果，并逐项反馈；反馈仅用于评估判定准确度，不会修改行程设置。"
        )
    }
}

@Composable
private fun DayHeader(trip: Trip, day: String, onPick: (() -> Unit)?) {
    val dark = isSystemInDarkTheme()
    Column(Modifier.fillMaxWidth().let { if (onPick != null) it.clickable(onClick = onPick) else it }.padding(horizontal = 4.dp, vertical = 2.dp)) {
        Text("${trip.name} · ${dayTitle(day)}" + if (onPick != null) "  ▾" else "", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        val route = trip.legs.joinToString(" → ") { it.title() }
        if (route.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(route, fontSize = 14.sp, color = Fuse.dim(dark), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RouteBar(trip: Trip) {
    val dark = isSystemInDarkTheme()
    val legs = trip.legs
    val weights = legs.map { it.rideMin.coerceAtLeast(3).toFloat() }
    fun color(i: Int) = when {
        legs[i].isMetroOnly() -> Fuse.MetroRed
        legs[i].candidates.all { it.type == Candidate.Type.SHUTTLE } -> Fuse.Shuttle
        else -> BusBlue
    }
    GlassCard(padding = 16.dp) {
        Text("路线（按计划乘车时长示意）", fontSize = 13.sp, color = Fuse.dim(dark))
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
            legs.forEachIndexed { i, l ->
                Text("${l.title()} · 约 ${l.rideMin} 分", fontSize = 12.sp, color = Fuse.dim(dark), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(weights[i]).padding(horizontal = 6.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            legs.forEachIndexed { i, _ ->
                Stop(dark)
                Box(Modifier.weight(weights[i]).height(5.dp).background(color(i)))
            }
            Stop(dark)
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth()) {
            legs.forEachIndexed { i, _ ->
                Box(Modifier.weight(weights[i])) { Text(if (i == 0) "出发" else "换乘", fontSize = 13.sp) }
            }
            Text("到达", fontSize = 13.sp)
        }
    }
}

@Composable
private fun Stop(dark: Boolean) {
    Box(Modifier.size(18.dp).background(Fuse.surface(dark), CircleShape).border(3.dp, Fuse.ink(dark), CircleShape))
}

@Composable
private fun Timeline(
    r: TripReviewStore.Day,
    feedbackOf: (String) -> String?,
    onFeedback: (String, String?) -> Unit,
    expanded: String?,
    onExpand: (String?) -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val entries = buildList {
        add(Entry(r.startAt, "出门", null, "胶囊启动"))
        if (r.inAt != null) add(Entry(r.inAt, "进站", null, "参考时刻"))
        r.nodes.forEach { n -> add(Entry(if (n.alert) n.phoneAt ?: n.truthAt else n.truthAt ?: n.phoneAt, n.label, n)) }
        if (r.outAt != null) add(Entry(r.outAt, "出站", null, "参考时刻"))
    }.sortedWith(compareBy(nullsLast()) { it.at })
    GlassCard(padding = 16.dp) {
        entries.forEachIndexed { i, e ->
            val n = e.node
            val lv = n?.let { level(it) } ?: Level.NONE
            val fb = n?.let { feedbackOf(it.id) }
            val fbLabel = fb?.let { v -> n.let { options(it.alert).firstOrNull { o -> o.first == v }?.second } }
            val open = n != null && expanded == n.id
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min)
                    .let { if (n != null) it.clickable { onExpand(if (open) null else n.id) } else it },
            ) {
                Text(hm(e.at), fontSize = 15.sp, fontWeight = FontWeight.Bold, style = TnumStyle,
                    modifier = Modifier.width(54.dp).padding(top = 3.dp))
                Column(Modifier.width(24.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.width(2.dp).height(6.dp).background(if (i == 0) Color.Transparent else Fuse.hairline(dark).copy(alpha = 0.25f)))
                    Box(Modifier.size(14.dp).background(levelColor(lv, dark), CircleShape))
                    Box(Modifier.width(2.dp).weight(1f).background(if (i == entries.lastIndex) Color.Transparent else Fuse.hairline(dark).copy(alpha = 0.25f)))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f).padding(bottom = 18.dp)) {
                    Text(e.title, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    val sub = when {
                        n != null -> resultText(n, false) + (fbLabel?.let { " · 反馈：$it" } ?: "")
                        else -> e.note
                    }
                    if (sub != null) {
                        Spacer(Modifier.height(3.dp))
                        Text(sub, fontSize = 13.sp, color = if (lv == Level.NONE) Fuse.dim(dark) else levelColor(lv, dark))
                    }
                    if (open) Detail(r, n!!, fb, dark) { v -> onFeedback(n.id, v) }
                }
            }
        }
    }
}

@Composable
private fun Detail(r: TripReviewStore.Day, n: ReviewNode, fb: String?, dark: Boolean, onFeedback: (String?) -> Unit) {
    Column(
        Modifier.padding(top = 8.dp).fillMaxWidth()
            .background(Fuse.hairline(dark).copy(alpha = 0.04f), RoundedCornerShape(12.dp)).padding(10.dp),
    ) {
        Text((if (n.alert) "提醒发出 " else "手机判定 ") + hms(n.phoneAt) + " · 参考 " + hms(n.truthAt), fontSize = 12.sp, color = Fuse.dim(dark))
        if (r.rerun && n.rerunAt != null) {
            val same = n.rerunAt == n.phoneAt
            val lv = level(n, true)
            Spacer(Modifier.height(4.dp))
            Text("当前版本重跑：" + if (same) "与当时一致" else resultText(n, true), fontSize = 12.sp,
                color = if (same || lv == Level.NONE) Fuse.dim(dark) else levelColor(lv, dark))
        }
        Spacer(Modifier.height(8.dp))
        // 时间轴行按内容的固有高度绘制竖线，折行布局的固有高度不可靠，故用紧凑选项保持单行
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options(n.alert).forEach { (v, label) ->
                // 再次点选已选项即撤回反馈
                SmallChip(selected = fb == v, label = label, dark = dark) { onFeedback(if (fb == v) null else v) }
            }
        }
    }
}

@Composable
private fun SmallChip(selected: Boolean, label: String, dark: Boolean, onClick: () -> Unit) {
    val bg = if (selected) Fuse.accent(dark) else Color.White.copy(alpha = if (dark) 0.08f else 0.6f)
    Box(
        Modifier.background(bg, CircleShape).border(1.dp, if (selected) Color.Transparent else Fuse.hairline(dark), CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(label, fontSize = 13.sp, maxLines = 1, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) Fuse.onAccent(dark) else Fuse.ink(dark))
    }
}
