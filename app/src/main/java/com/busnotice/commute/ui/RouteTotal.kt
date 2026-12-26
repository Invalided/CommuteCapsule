package com.busnotice.commute.ui

import com.busnotice.commute.TripReviewStore
import com.busnotice.commute.engine.TripReview
import java.time.Instant
import java.time.ZoneId

/**
 * 行程回放路线条顶部的整趟时长。
 * [head] 为标题，[sub] 为副标题；[missingTail] 为 true 时路线条末尾追加一段「缺失」，表示最后一个已知时刻至到达之间未记录。
 */
internal data class RouteTotal(val head: String, val sub: String, val missingTail: Boolean = false)

/** 时长文字：不足 60 分钟为「N 分」，否则为「H 小时 M 分」 */
internal fun durationText(ms: Long): String {
    val m = Math.round(ms / 60_000.0).toInt().coerceAtLeast(0)
    return when {
        m < 60 -> "$m 分"
        m % 60 == 0 -> "${m / 60} 小时"
        else -> "${m / 60} 小时 ${m % 60} 分"
    }
}

private fun clock(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalTime().let { "%02d:%02d".format(it.hour, it.minute) }

/**
 * 已结束行程的整趟时长。
 * - 有出门与到达时刻：「全程 N 分」；
 * - 缺少到达时刻：按出门至最后一个已知时刻（各段上车、下车）加和，写作「全程至少 N 分」，副标题写明缺失的部分与原因；
 * - 缺少出门时刻：「全程时长未知」。
 */
internal fun routeTotal(r: TripReviewStore.Day, legs: Int): RouteTotal {
    val start = r.leaveAt ?: return RouteTotal("全程时长未知", "未记录出门时刻")
    r.endAt?.let {
        if (it < start) return RouteTotal("全程时长缺失", "${clock(start)} 出门 · ${clock(it)} 到达，两者先后矛盾")
        return RouteTotal("全程 ${durationText(it - start)}", "${clock(start)} 出门 · ${clock(it)} 到达")
    }
    val reason = when (r.endMissing) {
        TripReview.Missing.CUT -> "记录" + (r.cutAt?.let { "于 " + clock(it) + " " } ?: "") + "中断"
        TripReview.Missing.NO_ALIGHT -> "缺少最后一段的下车时刻"
        else -> "下车后未检测到停留，也未进入家或公司范围"
    }
    // 依次为各段上车与下车；取出门之后最后一个已知时刻
    val pts = (0 until legs).flatMap { i -> listOf(r.legBoard.getOrNull(i), r.legAlight.getOrNull(i)) }
    val lastIdx = pts.indices.lastOrNull { pts[it] != null && pts[it]!! > start }
        ?: return RouteTotal("全程时长缺失", "${clock(start)} 出门 · 之后各段时刻缺失（$reason）", missingTail = true)
    val last = pts[lastIdx]!!
    val part = if (lastIdx == 2 * legs - 1) "末段步行" else clock(last) + " 之后各段"
    return RouteTotal("全程至少 ${durationText(last - start)}", "${clock(start)} 出门 · ${part}缺失（$reason）", missingTail = true)
}
