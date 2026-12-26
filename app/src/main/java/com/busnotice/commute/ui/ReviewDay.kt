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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.busnotice.commute.Candidate
import com.busnotice.commute.ReviewShadow
import com.busnotice.commute.Trip
import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.engine.ReviewNode
import com.busnotice.commute.engine.TripReview
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 公交段在路线条上的颜色；不用绿色，以免与「准确」的绿色混淆 */
private val BusBlue = Color(0xFF3B7BE0)

private val WEEK = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

internal fun weekdayOf(day: String): String = WEEK[LocalDate.parse(day).dayOfWeek.value - 1]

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
    if (at == null) return if (n.id == TripReview.TRAIN_ARR) "无预测 · 上车前未显示进站"
        else if (n.alert) "未触发" else "未判定"
    val d = (if (rerun) n.rerunDeltaMin else n.deltaMin)
    if (n.id == TripReview.TRAIN_ARR) return "App 预测进站" + if (d == null) " · 无参考" else ""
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

/** 行程段的交通方式名称，用于「上车」「下车」节点标题 */
private fun legKind(l: com.busnotice.commute.Leg): String = when {
    l.isMetroOnly() -> "地铁"
    l.candidates.all { it.type == Candidate.Type.SHUTTLE } -> "班车"
    else -> "公交"
}

/** 时间轴的一项：节点或仅有参考时刻的端点 */
/** [key] 为排序时刻：无时刻的节点沿用行程顺序中相邻节点的时刻，保持在原位置显示 */
private class Entry(val at: Long?, val title: String, val node: ReviewNode?, val note: String? = null, val key: Long? = at)

/**
 * 当天页的全部内容（顶部日期与行程、路线条、时间轴、说明），供行程回放页与截图测试共用。
 * [tripsOnDay] 为当天有记录的行程，按出发时刻排序；[live] 为行程进行中，此时只显示已发生的节点。
 */
internal fun LazyListScope.reviewDayItems(
    trip: Trip,
    r: TripReviewStore.Day,
    tripsOnDay: List<Trip>,
    onPickTrip: (Trip) -> Unit,
    feedbackOf: (String) -> String?,
    onFeedback: (String, String?) -> Unit,
    expanded: String?,
    onExpand: (String?) -> Unit,
    onPickDay: (() -> Unit)?,
    live: Boolean = false,
    now: Long = System.currentTimeMillis(),
) {
    item { DayHeader(trip, r.day, tripsOnDay, onPickTrip, onPickDay) }
    if (trip.legs.isNotEmpty()) item { RouteBar(trip, r, live, now) }
    item { Timeline(trip, r, live, feedbackOf, onFeedback, expanded, onExpand) }
    item {
        ReviewHint(
            (if (live) "行程进行中，页面每 30 秒刷新一次，尚未发生的节点暂不显示。" else "") +
            (if (r.hasTruth) "左侧时刻：判定类为参考时刻，提醒类为提醒发出时刻。参考时刻由原始定位与基站记录推算，仅供对照，可能存在偏差。"
            else "当天未识别出地下时段，暂无参考时刻。") +
                "点按节点可查看详情、当前版本的重跑结果，并逐项反馈；反馈仅用于评估判定准确度，不会修改行程设置。"
        )
    }
}

/** 顶部一行：左侧日期（点按选择日期），右侧为当天有记录的行程 */
@Composable
private fun DayHeader(trip: Trip, day: String, tripsOnDay: List<Trip>, onPickTrip: (Trip) -> Unit, onPick: (() -> Unit)?) {
    val dark = isSystemInDarkTheme()
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.clip(CircleShape).background(Color.White.copy(alpha = if (dark) 0.08f else 0.5f))
                .border(1.dp, Fuse.hairline(dark), CircleShape)
                .let { if (onPick != null) it.clickable(onClick = onPick) else it }
                .padding(horizontal = 14.dp, vertical = 7.dp),
        ) {
            Text(dayTitle(day), fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        Spacer(Modifier.weight(1f).width(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (tripsOnDay.ifEmpty { listOf(trip) }).forEach { t ->
                GlassChip(selected = t.id == trip.id, onClick = { if (t.id != trip.id) onPickTrip(t) }, label = t.name)
            }
        }
    }
}

/**
 * 路线条的一段：[ride] 为所含乘车段的序号（-1 为步行与等车）；[merged] 为缺少边界时刻而合并了相邻步行或等车；
 * [missing] 为未记录的末段或前后时刻矛盾的段（时长未知，按固定宽度显示）
 */
private class Seg(val ms: Long, val ride: Int, val merged: Boolean, val open: Boolean = false, val missing: Boolean = false)

/** 「缺失」段在路线条上的固定宽度占比 */
private const val MISSING_WEIGHT = 0.14f

/**
 * 由实测时刻切分路线条；可用时刻不足两个时返回空表。
 * [liveNow] 非空（行程进行中）时，最后一个已知时刻至当前时刻另成一段，标为进行中。
 */
private fun segments(r: TripReviewStore.Day, legs: Int, liveNow: Long? = null): List<Seg> {
    // 依次为：出门（识别出的离开时刻，未识别时为胶囊启动时刻）、各段上车与下车、到达；下标 1 + 2i 为第 i 段上车，2 + 2i 为第 i 段下车
    val pts = ArrayList<Long?>()
    pts += r.leaveAt
    for (i in 0 until legs) { pts += r.legBoard.getOrNull(i); pts += r.legAlight.getOrNull(i) }
    pts += r.endAt
    val known = pts.indices.filter { pts[it] != null }
    val tail = known.lastOrNull()?.takeIf { liveNow != null && liveNow > pts[it]!! }?.let { last ->
        // 最后一个已知时刻为某段上车：进行中的一段为该段乘车，否则为步行或等车
        Seg(liveNow!! - pts[last]!!, if (last % 2 == 1 && last < 2 * legs + 1) (last - 1) / 2 else -1, false, open = true)
    }
    if (known.size + (if (tail != null) 1 else 0) < 2) return emptyList()
    return known.zipWithNext().map { (a, b) ->
        val rides = (0 until legs).filter { i -> a <= 1 + 2 * i && b >= 2 + 2 * i }
        val exact = rides.size == 1 && a == 1 + 2 * rides[0] && b == 2 + 2 * rides[0]
        val ride = rides.firstOrNull() ?: -1
        val ms = pts[b]!! - pts[a]!!
        // 前后时刻矛盾时不显示负数，按「缺失」处理
        if (ms < 0) Seg(0L, ride, false, missing = true) else Seg(ms, ride, ride >= 0 && !exact)
    } + listOfNotNull(tail)
}

@Composable
private fun RouteBar(trip: Trip, r: TripReviewStore.Day, live: Boolean, now: Long) {
    val dark = isSystemInDarkTheme()
    val legs = trip.legs
    fun color(i: Int) = when {
        i < 0 -> Fuse.dim(dark).copy(alpha = 0.32f)
        legs[i].isMetroOnly() -> Fuse.MetroRed
        legs[i].candidates.all { it.type == Candidate.Type.SHUTTLE } -> Fuse.Shuttle
        else -> BusBlue
    }
    val start = r.leaveAt
    val total = if (live) null else routeTotal(r, legs.size)
    val measured = segments(r, legs.size, if (live) now else null)
    // 已结束但缺少到达时刻：末尾追加「缺失」段
    val segs = if (total?.missingTail == true && measured.isNotEmpty()) measured + Seg(0L, -1, false, missing = true) else measured
    GlassCard(padding = 16.dp) {
        val (head, sub) = when {
            live && start != null -> "进行中 · 已 ${durationText(now - start)}" to "${hm(start)} 出门"
            live -> "全程时长未知" to "未记录出门时刻"
            else -> total!!.head to total.sub
        }
        Text(head, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(2.dp))
        Text(sub, fontSize = 13.sp, color = Fuse.dim(dark))
        Spacer(Modifier.height(12.dp))
        if (segs.isEmpty()) {
            Row(Modifier.fillMaxWidth()) {
                legs.forEachIndexed { i, l ->
                    Column(Modifier.weight(1f).padding(horizontal = 1.dp)) {
                        Text(l.title(), fontSize = 12.sp, color = Fuse.dim(dark), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        Box(Modifier.fillMaxWidth().height(6.dp).background(color(i), RoundedCornerShape(3.dp)))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("当天记录不足，未能得出各段时长。", fontSize = 12.sp, color = Fuse.dim(dark))
            return@GlassCard
        }
        val sum = segs.sumOf { it.ms }.coerceAtLeast(1L)
        // 宽度按实测时长；过短的段保留最小宽度以便辨认；「缺失」段为固定宽度
        val weights = segs.map { if (it.missing) MISSING_WEIGHT else maxOf(it.ms.toFloat() / sum, 0.1f) }
        val narrow = segs.map { !it.missing && it.ms.toFloat() / sum < 0.13f }
        Row(Modifier.fillMaxWidth()) {
            segs.forEachIndexed { i, sg ->
                Text(if (sg.ride >= 0 && !narrow[i]) legs[sg.ride].title() else "", fontSize = 12.sp, color = Fuse.dim(dark),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(weights[i]).padding(horizontal = 2.dp),
                    textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth()) {
            segs.forEachIndexed { i, sg ->
                val shape = RoundedCornerShape(4.dp)
                Box(Modifier.weight(weights[i]).padding(horizontal = 1.dp).height(if (sg.ride >= 0) 8.dp else 6.dp).let {
                    // 「缺失」段只画边框，与实测段区分
                    if (sg.missing) it.border(1.dp, Fuse.dim(dark).copy(alpha = 0.5f), shape)
                    else it.background(color(sg.ride).let { c -> if (sg.open) c.copy(alpha = c.alpha * 0.45f) else c }, shape)
                })
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth()) {
            segs.forEachIndexed { i, sg ->
                val m = Math.round(sg.ms / 60_000.0)
                val num = if (m == 0L) "<1" else m.toString()
                val text = if (sg.missing) "缺失" else (if (narrow[i]) "${num}分" else "$num 分") + if (sg.merged) "*" else ""
                Text(text, fontSize = 12.sp, fontWeight = if (sg.ride >= 0) FontWeight.Bold else FontWeight.Normal,
                    color = if (sg.ride >= 0) Fuse.ink(dark) else Fuse.dim(dark), style = TnumStyle,
                    maxLines = 1, overflow = TextOverflow.Clip, softWrap = false,
                    modifier = Modifier.weight(weights[i]), textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("彩色为乘车，灰色为步行与等车，数字为实测分钟数" +
            (if (segs.any { it.merged }) "；* 表示该段缺少上车或下车时刻，含相邻的步行与等车" else "") +
            (if (segs.any { it.open }) "；浅色末段为进行中，截至当前时刻" else "") +
            (if (segs.any { it.missing }) "；「缺失」为未记录或时刻先后矛盾的段，时长未知" else "") + "。",
            fontSize = 12.sp, color = Fuse.dim(dark))
    }
}

@Composable
private fun Timeline(
    trip: Trip,
    r: TripReviewStore.Day,
    live: Boolean,
    feedbackOf: (String) -> String?,
    onFeedback: (String, String?) -> Unit,
    expanded: String?,
    onExpand: (String?) -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val entries = buildList {
        add(Entry(r.leaveAt, "出门", null, TripReviewStore.departNote(r)))
        if (r.busStopAt != null) add(Entry(r.busStopAt, "到公交站", null, "参考时刻 · 由步数与位置推算"))
        if (r.inAt != null) add(Entry(r.inAt, "进地铁站", null, "参考时刻"))
        // 进行中：尚未发生的节点不显示
        val shown = r.nodes.filter { !live || it.phoneAt != null || it.truthAt != null }
        fun timeOf(n: ReviewNode) = if (n.alert) n.phoneAt ?: n.truthAt else n.truthAt ?: n.phoneAt
        shown.forEachIndexed { i, n ->
            val at = timeOf(n)
            // 无时刻的节点排在行程顺序中下一个有时刻的节点之前；其后均无时刻时排在上一个之后
            val key = at ?: shown.drop(i + 1).firstNotNullOfOrNull { timeOf(it) }?.minus(1)
                ?: shown.take(i).asReversed().firstNotNullOfOrNull { timeOf(it) }?.plus(1)
            add(Entry(at, n.label, n, key = key))
        }
        if (r.outAt != null) add(Entry(r.outAt, "出地铁站", null, "参考时刻"))
        // 各段下车：已有「下车判定」节点的地铁段不重复列出
        val legs = trip.legs
        legs.forEachIndexed { i, l ->
            val at = r.legAlight.getOrNull(i) ?: return@forEachIndexed
            if (l.isMetroOnly() && r.nodes.any { it.id == "alight" }) return@forEachIndexed
            add(Entry(at, legKind(l) + "下车", null, TripReviewStore.alightNote(r.legAlightBy.getOrNull(i), i == legs.lastIndex)))
        }
        if (r.endAt != null) add(Entry(r.endAt, "到达", null, TripReviewStore.endNote(r.endBy)))
        else if (!live) add(Entry(null, "到达", null, "未知 · " + TripReviewStore.endMissingText(r)))
    }.sortedWith(compareBy(nullsLast()) { it.key })
    // 时刻列宽度随系统字号放大，避免大字号下时刻折行
    val timeW = 54.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    GlassCard(padding = 16.dp) {
        entries.forEachIndexed { i, e ->
            val n = e.node
            val lv = n?.let { level(it) } ?: Level.NONE
            val fb = n?.let { feedbackOf(it.id) }
            val fbLabel = fb?.let { v -> n.let { options(it).firstOrNull { o -> o.first == v }?.second } }
            val open = n != null && expanded == n.id
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min)
                    .let { if (n != null) it.clickable { onExpand(if (open) null else n.id) } else it },
            ) {
                Text(hm(e.at), fontSize = 15.sp, fontWeight = FontWeight.Bold, style = TnumStyle, maxLines = 1, softWrap = false,
                    modifier = Modifier.width(timeW).padding(top = 3.dp))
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
                    // 公交上车：新规则（影子判定）与现判定并列，仅供对照
                    n?.let { ReviewShadow.line(it) }?.let { s ->
                        Spacer(Modifier.height(2.dp))
                        Text(s, fontSize = 13.sp, color = Fuse.dim(dark))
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
        Text((if (n.id == TripReview.TRAIN_ARR) "App 预测进站 " else if (n.alert) "提醒发出 " else "手机判定 ") + hms(n.phoneAt) + " · 参考 " + hms(n.truthAt), fontSize = 12.sp, color = Fuse.dim(dark))
        if (r.rerun && n.rerunAt != null) {
            val same = n.rerunAt == n.phoneAt
            val lv = level(n, true)
            Spacer(Modifier.height(4.dp))
            Text("当前版本重跑：" + if (same) "与当时一致" else resultText(n, true), fontSize = 12.sp,
                color = if (same || lv == Level.NONE) Fuse.dim(dark) else levelColor(lv, dark))
        }
        ReviewShadow.note(n)?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, fontSize = 12.sp, color = Fuse.dim(dark))
        }
        // 列车到站无预测时没有可评估的对象，不提供反馈
        if (n.id == TripReview.TRAIN_ARR && n.phoneAt == null) {
            Spacer(Modifier.height(4.dp))
            Text("列车在两次刷新之间进站，上车前未显示「进站」，此次无可评估的预测。", fontSize = 12.sp, color = Fuse.dim(dark))
            return@Column
        }
        Spacer(Modifier.height(8.dp))
        // 三个选项等分宽度，文字过长时折为两行；行高取三者最大值，保证任何字号下文字完整
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options(n).forEach { (v, label) ->
                // 再次点选已选项即撤回反馈
                SmallChip(selected = fb == v, label = label, dark = dark, modifier = Modifier.weight(1f).fillMaxHeight()) {
                    onFeedback(if (fb == v) null else v)
                }
            }
        }
    }
}

@Composable
private fun SmallChip(selected: Boolean, label: String, dark: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val bg = if (selected) Fuse.accent(dark) else Color.White.copy(alpha = if (dark) 0.08f else 0.6f)
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier.clip(shape).background(bg).border(1.dp, if (selected) Color.Transparent else Fuse.hairline(dark), shape)
            .clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 13.sp, maxLines = 2, textAlign = TextAlign.Center, lineHeight = 16.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) Fuse.onAccent(dark) else Fuse.ink(dark))
    }
}
