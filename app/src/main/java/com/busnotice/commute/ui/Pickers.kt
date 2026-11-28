@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.busnotice.commute.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.busnotice.commute.Candidate
import com.busnotice.commute.Transit
import com.busnotice.commute.NearStop
import com.busnotice.commute.LineDir
import com.busnotice.commute.LineDetail
import com.busnotice.commute.StopPoint
import com.busnotice.commute.SearchResult
import com.busnotice.commute.SearchStation
import com.busnotice.commute.SubwayDir
import com.busnotice.commute.Loc
import com.busnotice.commute.ManualEntry
import com.busnotice.commute.StationCheck
import com.busnotice.commute.StationMatch
import com.busnotice.commute.RouteDef
import com.busnotice.commute.RouteSearch
import com.busnotice.commute.RouteStore
import com.busnotice.commute.StopSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ------------------------------------------------------------------ 公共小部件

/** 公交加「路」，地铁线（数据源里也能查到）标出「地铁」 */
fun lineText(name: String) = when {
    Candidate.looksLikeMetro(name) -> "$name · 地铁"
    name.endsWith("线") || name.startsWith("线路") -> name
    else -> "${name}路"
}

@Composable
private fun PickerScaffold(title: String, onBack: () -> Unit, content: LazyListScope.() -> Unit) {
    GlassPage(title = title, onBack = onBack, content = content)
}

@Composable
private fun SearchField(value: String, hint: String, onChange: (String) -> Unit) {
    GlassField(
        value = value, onValueChange = onChange, singleLine = true,
        placeholder = hint,
        leadingIcon = { Icon(Icons.Default.Search, null) },
        trailingIcon = { if (value.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Icons.Default.Clear, "清空") } },
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun LazyListScope.header(text: String) = sectionHeader(text)

private fun LazyListScope.loading() = item {
    val dark = isSystemInDarkTheme()
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = Fuse.accent(dark))
    }
}

private fun LazyListScope.hint(text: String) = item {
    val dark = isSystemInDarkTheme()
    Text(text, fontSize = 14.sp, color = Fuse.dim(dark), modifier = Modifier.padding(horizontal = 6.dp, vertical = 12.dp))
}

/** 搜索结果、站点列表左边的定位小图标 */
@Composable
private fun PinIcon() {
    val dark = isSystemInDarkTheme()
    Icon(Icons.Default.LocationOn, null, tint = Fuse.dim(dark), modifier = Modifier.size(22.dp))
}

/** 线路牌：公交绿、地铁红 */
@Composable
private fun NameBadge(name: String) = LineBadge(shortLine(name), lineColor(null, name))

/** 一排小线路牌（附近站点经过的线路） */
@Composable
private fun BadgeStrip(names: List<String>, max: Int = 6) {
    val dark = isSystemInDarkTheme()
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        names.take(max).forEach { NameBadge(it) }
        if (names.size > max) Text("+${names.size - max}", fontSize = 12.sp, color = Fuse.dim(dark))
    }
}

/** 站序号小圆 */
@Composable
private fun OrderDot(n: Int) {
    val dark = isSystemInDarkTheme()
    Box(
        Modifier.size(28.dp).clip(CircleShape).background(Fuse.hairline(dark)),
        contentAlignment = Alignment.Center,
    ) { Text("$n", fontSize = 12.sp, color = Fuse.dim(dark), style = TnumStyle) }
}

private fun distText(m: Int) = if (m >= 1000) "%.1f 公里".format(m / 1000.0) else "$m 米"

/** 列表顶部：从「我的线路」中选择（没有该方式的线路时不显示） */
private fun LazyListScope.routeEntry(onClick: (() -> Unit)?) {
    if (onClick == null) return
    item(key = "route-entry") {
        GlassCard {
            GlassRow(headline = "从我的线路选择", supporting = "选择线路后指定上车站与下车站", onClick = onClick)
        }
    }
}

/** 搜索结果中「我的线路」的匹配项：线路名命中时进入选择上车站，站名命中时直接以该站上车 */
private fun LazyListScope.routeHits(hits: List<RouteSearch.Hit>, onHit: ((RouteDef, String?) -> Unit)?) {
    if (onHit == null || hits.isEmpty()) return
    sectionHeader("我的线路")
    glassGroup(hits, key = "my-routes") { h ->
        GlassRow(
            headline = h.stop ?: h.route.fullName(),
            supporting = if (h.stop != null) "${h.route.fullName()} · 由此上车" else "${h.route.stops.first()} → ${h.route.stops.last()} · ${h.route.stops.size} 个站点",
            leading = { PinIcon() },
            onClick = { onHit(h.route, h.stop) },
        )
    }
}

/** 数据源搜索结果的分组标题：「数据源 · 名称」；与「我的线路」区分来源 */
private fun LazyListScope.sourceHeader() = header("数据源 · ${StopSearch.title()}")

/**
 * 搜索结果末尾：「找不到？直接记下」。
 * [elsewhere] 为真表示其他来源（如「我的线路」）已有命中，此时标题只说明数据源中没有，避免与上方结果矛盾。
 */
private fun LazyListScope.manualEntryRow(query: String, emphasize: Boolean, what: String, elsewhere: Boolean = false, onClick: () -> Unit) = item(key = "manual-entry") {
    val dark = isSystemInDarkTheme()
    GlassCard {
        Text(when {
                emphasize && elsewhere -> "数据源中没有「${query.trim()}」"
                emphasize -> "没有查到「${query.trim()}」"
                else -> "未找到所需$what？"
            },
            fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Fuse.ink(dark))
        Spacer(Modifier.height(4.dp))
        Text("可直接记下线路名和站名。没有位置信息时按时间估算，上车点位置将根据行程记录逐步学习。",
            fontSize = 12.sp, lineHeight = 17.sp, color = Fuse.dim(dark))
        Spacer(Modifier.height(10.dp))
        PillButton(secondary = !emphasize, onClick = onClick) { Text("直接记下「${query.trim()}」") }
    }
}

/** 直接记下的说明（表单底部） */
@Composable
private fun ManualNote() {
    val dark = isSystemInDarkTheme()
    Text("直接记下的线路没有位置信息：不会按上车站自动开始，也不按距离判断到站，按时间和刷卡估算，界面上标注「位置学习中」。" +
        "上车时会将当时的定位写入本机行程记录，用于学习上车点。",
        fontSize = 12.sp, lineHeight = 17.sp, color = Fuse.dim(dark))
}

/**
 * 下车站输入框：边输边和数据源比对（地铁比地铁站、公交比公交站）。
 * 完全一致时提示已匹配；不一致时给出相近的站名，点一下替换；数据源里没有时说明到站提醒按时长估算。
 */
@Composable
fun AlightField(value: String, onChange: (String) -> Unit, metro: Boolean, label: String = "下车站（可选，用于到站提醒和回程）") {
    val dark = isSystemInDarkTheme()
    val canCheck = remember { StopSearch.available() }
    var check by remember { mutableStateOf<StationCheck?>(null) }
    LaunchedEffect(value) {
        val q = ManualEntry.stationKey(value)
        if (q.isEmpty() || !canCheck) { check = null; return@LaunchedEffect }
        delay(400)
        check = withContext(Dispatchers.IO) {
            val keys = listOf(q) + (if (q.length > 2) listOf(q.take(2)) else emptyList())
            val names = keys.flatMap { k -> StopSearch.search(k)?.stations.orEmpty() }
                .filter { it.isSubway == metro }.map { it.name }
            StationMatch.check(q, names)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GlassField(value, onChange, label = label, singleLine = true, modifier = Modifier.fillMaxWidth())
        val c = check
        when {
            c == null || value.isBlank() -> {}
            c.exact != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("已匹配数据源中的「${c.exact}」", fontSize = 12.sp, color = Fuse.BusGreen, modifier = Modifier.weight(1f))
                if (c.exact != value.trim()) GlassChip(selected = false, onClick = { onChange(c.exact) }, label = "使用「${c.exact}」")
            }
            c.suggestions.isNotEmpty() -> {
                Text("数据源中没有完全一致的站名，是否为：", fontSize = 12.sp, color = Fuse.Amber)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    c.suggestions.forEach { n -> GlassChip(selected = false, onClick = { onChange(n) }, label = n) }
                }
            }
            else -> Text("数据源中没有此站：到站提醒按乘车时长估算", fontSize = 12.sp, color = Fuse.dim(dark))
        }
    }
}

// ------------------------------------------------------------------ 公交

private sealed interface BusStage {
    data object Search : BusStage
    data class Station(val title: String, val siteId: String, val sameNameId: String, val fallback: List<NearStop>) : BusStage
    data class Line(val name: String, val dirs: List<LineDir>, val dirIndex: Int) : BusStage
    data class Alight(val detail: LineDetail, val board: StopPoint) : BusStage
    data class Manual(val line: String, val stop: String) : BusStage
}

/** 选公交：搜线路/站点，或从附近站点进入 → 选上车站 → 选下车站（可跳过） */
@Composable
fun BusPicker(
    onBack: () -> Unit, onPicked: (Candidate) -> Unit, onFromRoutes: (() -> Unit)? = null,
    onRouteHit: ((RouteDef, String?) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val myRoutes = remember { RouteStore.all(ctx) }
    val scope = rememberCoroutineScope()
    // 没有可查询的数据源：直接进入「直接记下」
    val searchable = remember { StopSearch.available() }
    var stage by remember { mutableStateOf<BusStage>(if (searchable) BusStage.Search else BusStage.Manual("", "")) }
    var query by remember { mutableStateOf("") }
    var nearby by remember { mutableStateOf<List<NearStop>?>(null) }
    var nearbyError by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<SearchResult?>(null) }
    var searching by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!searchable) return@LaunchedEffect
        val loc = Loc.current(ctx)
        if (loc == null) { nearbyError = "无法获取位置，请使用搜索"; return@LaunchedEffect }
        nearby = withContext(Dispatchers.IO) {
            runCatching { Transit.nearbyStops(loc.latitude, loc.longitude) }.getOrNull()
        }?.filter { !it.isSubway && it.lines.isNotEmpty() }
        if (nearby == null) nearbyError = "附近站点加载失败，请使用搜索"
    }
    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) { result = null; return@LaunchedEffect }
        delay(350)
        searching = true
        result = withContext(Dispatchers.IO) { runCatching { StopSearch.search(q) }.getOrNull() }
        searching = false
    }

    /** 选定了上车站：拉线路详情拿坐标，进入「选下车站」 */
    fun board(lineId: String, order: Int, stopId: String) {
        if (busy) return
        busy = true
        scope.launch {
            val d = withContext(Dispatchers.IO) { runCatching { Transit.lineDetail(lineId) }.getOrNull() }
            busy = false
            val st = d?.stations?.firstOrNull { it.order == order } ?: d?.stations?.firstOrNull { it.stopId == stopId }
            if (d == null || st == null) Toast.makeText(ctx, "线路详情加载失败", Toast.LENGTH_SHORT).show()
            else stage = BusStage.Alight(d, st)
        }
    }

    fun finish(d: LineDetail, b: StopPoint, alight: String): Unit {
        val a = d.stations.firstOrNull { it.name == alight && it.order > b.order }
        onPicked(Candidate.normalize(
            Candidate(
                type = Candidate.Type.BUS, name = d.name, stopName = b.name, lat = b.lat, lng = b.lng,
                lineId = d.lineId, stationId = b.stopId, lastStop = d.lastStop, stopIndex = b.order, alightName = alight,
                alightLat = a?.lat ?: Double.NaN, alightLng = a?.lng ?: Double.NaN,
            )
        ))
    }

    fun manualFrom(q: String) = if (ManualEntry.looksLikeLine(q)) BusStage.Manual(q.trim(), "") else BusStage.Manual("", q.trim())

    when (val s = stage) {
        is BusStage.Manual -> {
            var line by remember(s) { mutableStateOf(s.line) }
            var stop by remember(s) { mutableStateOf(s.stop) }
            var alight by remember(s) { mutableStateOf("") }
            PickerScaffold("直接记下公交", { if (searchable) stage = BusStage.Search else onBack() }) {
            routeEntry(onFromRoutes)
                item {
                    GlassCard {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            GlassField(line, { line = it }, label = "线路，如 105", singleLine = true, modifier = Modifier.fillMaxWidth())
                            GlassField(stop, { stop = it }, label = "上车站", singleLine = true, modifier = Modifier.fillMaxWidth())
                            AlightField(alight, { alight = it }, metro = false, label = "下车站（可选，用于回程）")
                            ManualNote()
                            PillButton(onClick = {
                                when {
                                    line.isBlank() -> Toast.makeText(ctx, "请填写线路", Toast.LENGTH_SHORT).show()
                                    stop.isBlank() -> Toast.makeText(ctx, "请填写上车站", Toast.LENGTH_SHORT).show()
                                    else -> onPicked(ManualEntry.bus(line, stop, alight))
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("记下", fontWeight = FontWeight.Bold) }
                        }
                    }
                }
            }
        }

        BusStage.Search -> PickerScaffold("添加公交", onBack) {
            item { SearchField(query, "搜索线路号或站名") { query = it } }
            val myHits = if (query.isBlank() || onRouteHit == null) emptyList() else RouteSearch.search(myRoutes, Candidate.Type.BUS, query)
            if (query.isBlank()) routeEntry(onFromRoutes) else routeHits(myHits, onRouteHit)
            if (busy) loading()
            if (query.isBlank()) {
                header("附近站点")
                when {
                    nearby != null && nearby!!.isEmpty() -> hint("附近没有公交站，请使用搜索")
                    nearby != null -> glassGroup(nearby!!.groupBy { it.name }.values.toList(), key = "nearby") { group ->
                        val st = group.first()
                        GlassRow(
                            headline = st.name,
                            supportingContent = { BadgeStrip(group.flatMap { it.lines }.map { it.name }.distinct().take(8)) },
                            trailing = { Text(distText(group.minOf { it.distanceM }), fontSize = 13.sp, color = Fuse.dim(isSystemInDarkTheme())) },
                            leading = { PinIcon() },
                            onClick = { stage = BusStage.Station(st.name, st.siteId, st.sameNameId, group) },
                        )
                    }
                    nearbyError != null -> hint(nearbyError!!)
                    else -> loading()
                }
            } else {
                val r = result
                when {
                    searching && r == null -> loading()
                    r == null -> {
                        if (searchable) sourceHeader()
                        hint("搜索失败，请检查网络连接")
                        manualEntryRow(query, emphasize = true, what = "线路", elsewhere = myHits.isNotEmpty()) { stage = manualFrom(query) }
                    }
                    else -> {
                        val lines = r.lines.filter { !it.isSubway }
                        val stations = r.stations.filter { !it.isSubway }
                        val none = lines.isEmpty() && stations.isEmpty()
                        if (searchable) sourceHeader()
                        glassGroup(lines, key = "lines") { l ->
                            GlassRow(
                                headline = lineText(l.name), bold = true,
                                supporting = l.dirs.first().let { "${it.firstStop} ⇄ ${it.lastStop}" },
                                leading = { NameBadge(l.name) },
                                onClick = { stage = BusStage.Line(l.name, l.dirs, 0) },
                            )
                        }
                        glassGroup(stations, key = "stations") { st ->
                            GlassRow(
                                headline = st.name,
                                leading = { PinIcon() },
                                onClick = { stage = BusStage.Station(st.name, st.siteId, st.sameNameId, emptyList()) },
                            )
                        }
                        if (!searching) manualEntryRow(query, emphasize = none, what = "线路", elsewhere = myHits.isNotEmpty()) { stage = manualFrom(query) }
                    }
                }
            }
        }

        is BusStage.Station -> {
            var platforms by remember(s) { mutableStateOf<List<NearStop>?>(null) }
            var failed by remember(s) { mutableStateOf(false) }
            LaunchedEffect(s) {
                val r = if (s.siteId.isNotEmpty()) withContext(Dispatchers.IO) {
                    runCatching { Transit.stationLines(s.siteId, s.sameNameId) }.getOrNull()
                } else null
                platforms = (r?.takeIf { it.isNotEmpty() } ?: s.fallback).filter { it.lines.isNotEmpty() }
                failed = platforms!!.isEmpty()
            }
            PickerScaffold(s.title, { stage = BusStage.Search }) {
                if (busy) loading()
                val ps = platforms
                when {
                    ps == null -> loading()
                    failed -> {
                        hint("未查询到经过此站的线路")
                        manualEntryRow(s.title, emphasize = true, what = "线路") { stage = BusStage.Manual("", s.title) }
                    }
                    else -> ps.forEachIndexed { i, p ->
                        header(if (ps.size > 1) "站台 ${i + 1}" else "经过的线路")
                        glassGroup(p.lines, key = "platform$i") { l ->
                            GlassRow(
                                headline = lineText(l.name), bold = true,
                                supporting = "开往 ${l.lastStop}",
                                leading = { NameBadge(l.name) },
                                onClick = { board(l.lineId, l.stopIndex, p.stopId) },
                            )
                        }
                    }
                }
            }
        }

        is BusStage.Line -> {
            val dir = s.dirs[s.dirIndex]
            var detail by remember(dir.lineId) { mutableStateOf<LineDetail?>(null) }
            var failed by remember(dir.lineId) { mutableStateOf(false) }
            LaunchedEffect(dir.lineId) {
                detail = withContext(Dispatchers.IO) { runCatching { Transit.lineDetail(dir.lineId) }.getOrNull() }
                failed = detail == null
            }
            PickerScaffold("${lineText(s.name)} · 选择上车站", { stage = BusStage.Search }) {
                if (s.dirs.size > 1) item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        s.dirs.forEachIndexed { i, d ->
                            GlassChip(selected = i == s.dirIndex, onClick = { stage = s.copy(dirIndex = i) },
                                label = "开往 ${d.lastStop}")
                        }
                    }
                }
                val d = detail
                when {
                    failed -> hint("线路详情加载失败")
                    d == null -> loading()
                    else -> glassGroup(d.stations, key = "line-stations") { st ->
                        GlassRow(
                            headline = st.name,
                            leading = { OrderDot(st.order) },
                            onClick = { stage = BusStage.Alight(d, st) },
                        )
                    }
                }
            }
        }

        is BusStage.Alight -> PickerScaffold("选择下车站", { stage = BusStage.Search }) {
            item {
                val dark = isSystemInDarkTheme()
                GlassCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        NameBadge(s.detail.name)
                        Spacer(Modifier.width(10.dp))
                        Text("${lineText(s.detail.name)} · ${s.board.name} 上车 · 开往 ${s.detail.lastStop}",
                            fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Fuse.ink(dark))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("选择下车站后可一键生成回程，也可跳过", fontSize = 12.sp, color = Fuse.dim(dark))
                    Spacer(Modifier.height(10.dp))
                    PillButton(secondary = true, onClick = { finish(s.detail, s.board, "") }) { Text("跳过") }
                }
            }
            glassGroup(s.detail.stations.filter { it.order > s.board.order }, key = "alight") { st ->
                GlassRow(
                    headline = st.name,
                    supporting = "${st.order - s.board.order} 站",
                    leading = { OrderDot(st.order - s.board.order) },
                    onClick = { finish(s.detail, s.board, st.name) },
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 地铁

/** 地铁没有实时数据：选站 + 填线路名、发车间隔和下车站；查不到的站可以直接记下 */
@Composable
fun MetroPicker(
    onBack: () -> Unit, onPicked: (Candidate) -> Unit, onFromRoutes: (() -> Unit)? = null,
    onRouteHit: ((RouteDef, String?) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val myRoutes = remember { RouteStore.all(ctx) }
    val searchable = remember { StopSearch.available() }
    var query by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<List<SearchStation>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<SearchStation?>(null) }
    // 直接记下：没有数据源时一进来就是这个表单
    var manual by remember { mutableStateOf(!searchable) }
    var manualStop by remember { mutableStateOf("") }
    var lineName by remember { mutableStateOf("") }
    var headway by remember { mutableStateOf(5) }
    var offPeak by remember { mutableStateOf(8) }
    var alight by remember { mutableStateOf("") }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) { result = null; return@LaunchedEffect }
        delay(350)
        searching = true
        result = withContext(Dispatchers.IO) { runCatching { StopSearch.search(q)?.stations }.getOrNull() }
            ?.filter { it.isSubway }
        searching = false
    }

    fun startManual(q: String) {
        if (ManualEntry.looksLikeLine(q) && Candidate.looksLikeMetro(q)) lineName = q.trim() else manualStop = q.trim()
        manual = true
    }

    @Composable
    fun ScheduleFields() {
        val dark = isSystemInDarkTheme()
        Stepper("高峰发车间隔（分钟）", headway, 1, 30) { headway = it }
        Stepper("平峰发车间隔（分钟）", offPeak, 1, 30) { offPeak = it }
        Text("数据源没有地铁实时位置，按本站首班 + 间隔推算，显示为「约 X 分」。高峰指工作日早 7 点到 9 点、晚 17 点到 19 点半。",
            fontSize = 12.sp, lineHeight = 17.sp, color = Fuse.dim(dark))
    }

    val c = chosen
    if (manual) {
        PickerScaffold("直接记下地铁", { if (searchable) manual = false else onBack() }) {
            routeEntry(onFromRoutes)
            item {
                GlassCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        GlassField(manualStop, { manualStop = it }, label = "上车地铁站", singleLine = true,
                            modifier = Modifier.fillMaxWidth())
                        GlassField(lineName, { lineName = it }, label = "线路，如 2号线", singleLine = true,
                            modifier = Modifier.fillMaxWidth())
                        AlightField(alight, { alight = it }, metro = true)
                        ScheduleFields()
                        ManualNote()
                        PillButton(onClick = {
                            if (manualStop.isBlank()) Toast.makeText(ctx, "请填写上车站", Toast.LENGTH_SHORT).show()
                            else onPicked(ManualEntry.metro(lineName, manualStop, alight, headway, offPeak))
                        }, modifier = Modifier.fillMaxWidth()) { Text("记下", fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    } else if (c == null) {
        PickerScaffold("添加地铁", onBack) {
            item { SearchField(query, "搜索地铁站名") { query = it } }
            val myHits = if (query.isBlank() || onRouteHit == null) emptyList() else RouteSearch.search(myRoutes, Candidate.Type.METRO, query)
            if (query.isBlank()) routeEntry(onFromRoutes) else routeHits(myHits, onRouteHit)
            val r = result
            when {
                query.isBlank() -> hint("请输入上车的地铁站")
                searching && r == null -> loading()
                r == null -> {
                    if (searchable) sourceHeader()
                    hint("搜索失败，请检查网络连接")
                    manualEntryRow(query, emphasize = true, what = "地铁站", elsewhere = myHits.isNotEmpty()) { startManual(query) }
                }
                else -> {
                    if (searchable) sourceHeader()
                    glassGroup(r, key = "metro-stations") { st ->
                        GlassRow(
                            headline = st.name,
                            leading = { LineBadge("M", Fuse.MetroRed) },
                            onClick = { chosen = st },
                        )
                    }
                    if (!searching) manualEntryRow(query, emphasize = r.isEmpty(), what = "地铁站", elsewhere = myHits.isNotEmpty()) { startManual(query) }
                }
            }
        }
    } else {
        var dirs by remember(c) { mutableStateOf<List<SubwayDir>?>(null) }
        var dir by remember(c) { mutableStateOf("") }
        LaunchedEffect(c) {
            dirs = withContext(Dispatchers.IO) { runCatching { Transit.subwayDirs(c.lat, c.lng, c.name) }.getOrNull() } ?: emptyList()
        }
        PickerScaffold("${c.name} 上车", { chosen = null }) {
            item {
                GlassCard {
                  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val dark = isSystemInDarkTheme()
                    val ds = dirs
                    val lines = ds?.map { it.shortName.ifEmpty { it.line } }?.distinct().orEmpty()
                    if (lines.isNotEmpty()) {
                        SectionLabel("线路")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            lines.forEach { l ->
                                GlassChip(selected = lineName == l, onClick = { lineName = l; dir = "" }, label = l)
                            }
                        }
                    } else {
                        GlassField(lineName, { lineName = it }, label = "线路，如 2号线", singleLine = true,
                            modifier = Modifier.fillMaxWidth())
                    }
                    val lineDirs = ds.orEmpty().filter { Transit.sameLine(lineName, it) }
                    if (lineDirs.isNotEmpty()) {
                        SectionLabel("方向")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            lineDirs.forEach { d ->
                                GlassChip(selected = dir == d.dest, onClick = { dir = d.dest },
                                    label = "开往 ${d.dest}")
                            }
                        }
                        Text("本站首班 " + lineDirs.joinToString("，") { "往${it.dest} ${hhmm(it.firstMin.coerceAtLeast(0))}" },
                            fontSize = 12.sp, color = Fuse.dim(dark))
                    }
                    AlightField(alight, { alight = it }, metro = true)
                    ScheduleFields()
                    PillButton(onClick = {
                        onPicked(Candidate(
                            type = Candidate.Type.METRO, name = lineName.trim().ifEmpty { "地铁" },
                            stopName = c.name, lat = c.lat, lng = c.lng, headwayMin = headway, offPeakHeadwayMin = offPeak,
                            metroDir = dir, alightName = alight.trim(),
                        ))
                    }, modifier = Modifier.fillMaxWidth()) { Text("添加", fontWeight = FontWeight.Bold) }
                  }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 自定义通勤车

private val TIME_RE = Regex("(\\d{1,2})\\s*[:：.]\\s*(\\d{2})")

/** 自定义通勤车：名称、上车点、发车时刻 */
@Composable
fun ShuttleEditor(initial: Candidate?, onBack: () -> Unit, onDone: (Candidate) -> Unit, onFromRoutes: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(initial?.name ?: "通勤车") }
    var stopName by remember { mutableStateOf(initial?.stopName ?: "") }
    var lat by remember { mutableStateOf(initial?.lat) }
    var lng by remember { mutableStateOf(initial?.lng) }
    var times by remember { mutableStateOf(initial?.departures?.sorted()?.joinToString(" ") { hhmm(it) } ?: "") }
    val locate = rememberLocateAction { l ->
        lat = l.latitude; lng = l.longitude; if (stopName.isEmpty()) stopName = "通勤车上车点"
    }
    var query by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<List<SearchStation>?>(null) }
    var pickDep by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) { result = null; return@LaunchedEffect }
        delay(350)
        result = withContext(Dispatchers.IO) { runCatching { StopSearch.search(q)?.stations }.getOrNull() }
    }
    val parsed = TIME_RE.findAll(times).mapNotNull { m ->
        val h = m.groupValues[1].toInt(); val mi = m.groupValues[2].toInt()
        if (h in 0..23 && mi in 0..59) h * 60 + mi else null
    }.distinct().sorted().toList()

    if (pickDep) {
        // 默认停在最后一班之后 20 分钟，没有就 07:00
        val init = parsed.lastOrNull()?.let { (it + 20).coerceAtMost(23 * 60 + 59) } ?: (7 * 60)
        TimeWheelSheet(
            title = "发车时刻", initialMinute = init,
            onDismiss = { pickDep = false },
            onConfirm = { m ->
                if (m !in parsed) times = (times.trimEnd() + " " + hhmm(m)).trim()
                pickDep = false
            },
        )
    }
    PickerScaffold(if (initial == null) "添加通勤车" else "编辑通勤车", onBack) {
            routeEntry(onFromRoutes)
        item {
            GlassCard {
              Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val dark = isSystemInDarkTheme()
                GlassField(name, { name = it }, label = "名称", singleLine = true, modifier = Modifier.fillMaxWidth())
                GlassField(
                    times, { times = it }, label = "发车时刻，如 07:20 07:40 08:00", singleLine = false,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    supportingText = { Text(if (parsed.isEmpty()) "尚未识别到发车时刻" else "共 ${parsed.size} 班：" + parsed.joinToString(" ") { hhmm(it) }) },
                    modifier = Modifier.fillMaxWidth(),
                )
                // 也可以用滚轮选一个时刻，追加到上面
                PillButton(secondary = true, onClick = { pickDep = true }) { Text("+ 添加时刻") }
              }
            }
        }
        item {
            GlassCard {
              Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val dark = isSystemInDarkTheme()
                SectionLabel("上车点")
                Text(
                    if (lat != null && stopName.isNotEmpty()) "已选：$stopName" else if (lat != null) "已用当前位置" else "未选择",
                    fontSize = 15.sp, color = Fuse.ink(dark),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    PillButton(secondary = true, onClick = { locate.start() }) {
                        Text(if (locate.busy) "定位中…" else "使用当前位置")
                    }
                }
                GlassField(stopName, { stopName = it }, label = "上车点名称", singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                SearchField(query, "搜索上车点附近的站点，使用其位置") { query = it }
              }
            }
        }
        result?.let { r ->
            glassGroup(r.take(10), key = "shuttle-search") { st ->
                GlassRow(
                    headline = st.name,
                    supporting = if (st.isSubway) "地铁站" else "公交站",
                    leading = { if (st.isSubway) LineBadge("M", Fuse.MetroRed) else PinIcon() },
                    onClick = { lat = st.lat; lng = st.lng; stopName = st.name; query = "" },
                )
            }
        }
        item {
            PillButton(
                onClick = {
                    val la = lat; val ln = lng
                    when {
                        parsed.isEmpty() -> Toast.makeText(ctx, "请填写发车时刻", Toast.LENGTH_SHORT).show()
                        la == null || ln == null -> Toast.makeText(ctx, "请选择上车点", Toast.LENGTH_SHORT).show()
                        else -> onDone(Candidate(
                            type = Candidate.Type.SHUTTLE, name = name.trim().ifEmpty { "通勤车" },
                            stopName = stopName.trim().ifEmpty { "通勤车上车点" }, lat = la, lng = ln, departures = parsed,
                        ))
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            ) { Text("保存", fontWeight = FontWeight.Bold) }
        }
    }
}
