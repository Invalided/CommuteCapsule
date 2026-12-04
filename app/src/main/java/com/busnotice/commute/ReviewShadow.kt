package com.busnotice.commute

import com.busnotice.commute.engine.BusBoardShadow
import com.busnotice.commute.engine.ReviewNode
import java.time.Instant
import java.time.ZoneId

/** 行程回放中公交上车影子判定（新规则）的显示文字；不依赖界面框架，便于单元测试 */
object ReviewShadow {
    private fun hms(t: Long, zone: ZoneId) = Instant.ofEpochMilli(t).atZone(zone).toLocalTime()
        .let { "%02d:%02d:%02d".format(it.hour, it.minute, it.second) }

    private fun num(x: Double) = if (x == Math.floor(x)) "%.0f".format(x) else "%.1f".format(x)

    /** 数值与单位之间的不换行空格：窄屏或大字号折行时数值与单位保持在同一行 */
    private const val NB = "\u00A0"

    /**
     * 节点副行下方的一行：「新规则 hh:mm:ss · 早/晚 N 分」（与参考时刻比较）；无参考时与现判定比较；
     * 未判出时为「新规则未判出」。节点未做影子判定时返回 null。
     */
    fun line(n: ReviewNode, zone: ZoneId = ZoneId.systemDefault()): String? {
        val o = n.shadow ?: return null
        val at = o.result?.at ?: return "新规则未判出"
        val head = "新规则 " + hms(at, zone)
        n.shadowDeltaMin?.let { d ->
            return head + " · " + when {
                Math.abs(d) <= 0.5 -> "准"
                d > 0 -> "晚 ${num(d)}${NB}分"
                else -> "早 ${num(-d)}${NB}分"
            }
        }
        val v = n.shadowVsPhoneMin ?: return head
        return head + " · " + when {
            v == 0.0 -> "与现判定相同"
            v < 0 -> "较现判定早 ${num(-v)}${NB}分"
            else -> "较现判定晚 ${num(v)}${NB}分"
        }
    }

    /** 节点详情中的依据说明；节点未做影子判定时返回 null */
    fun note(n: ReviewNode, zone: ZoneId = ZoneId.systemDefault()): String? {
        val o = n.shadow ?: return null
        val r = o.result ?: return "新规则依据：" + when (o.miss) {
            BusBoardShadow.MISS_ANCHOR -> "未见 GPS 持续起步，也无现有判定，无法确定回溯范围。"
            BusBoardShadow.MISS_DATA -> "回溯范围内加速度记录不足，可能因进程被系统暂停而未采集。"
            else -> "回溯范围内未见成簇的上车动作（步行或手机姿态转动）。"
        }
        val upper = if (r.anchorBy == BusBoardShadow.ANCHOR_GPS) "GPS 持续起步 " + hms(r.anchor, zone)
            else "现有判定 " + hms(r.anchor, zone) + "（未见 GPS 持续起步）"
        val step = r.stepRate?.let { "步频 " + "%.1f".format(it) + NB + "步/秒" }
        val turn = "手机姿态转动 " + "%.0f".format(r.turnDeg) + "°/2" + NB + "秒"
        val act = when (r.by) {
            BusBoardShadow.BY_WALK -> "步行（" + (step ?: "步频未知") + "）"
            BusBoardShadow.BY_WALK_TURN -> "步行（" + (step ?: "步频未知") + "）并" + turn
            else -> turn
        }
        val extra = listOfNotNull(
            "前后 10${NB}秒内动作窗口 ${r.actions}${NB}个",
            r.magSd?.let { "磁场波动 " + "%.1f".format(it) + NB + "μT" },
            r.stopM?.let { "距上车站约 $it${NB}米" },
        ).joinToString("，")
        val tap = n.tapAt?.let { t -> "刷卡上车 " + hms(t, zone) + "，新规则相差 " + ((r.at - t) / 1000).let { s -> if (s >= 0) "+$s" else "$s" } + NB + "秒。" } ?: ""
        return "新规则依据：$upper 之前最后一次上车动作，$act；$extra。$tap"
    }
}
