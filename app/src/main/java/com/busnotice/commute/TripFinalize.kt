package com.busnotice.commute

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 行程收尾补写。
 *
 * 行程正常结束时依次写入 trip_stats、finish 与 stop。进程在行程进行中被系统强制终止时
 * （含到站后的末段记录阶段：此阶段已清除中断恢复进度，重启后不会继续），这些收尾事件全部缺失。
 *
 * [TraceLog] 打开记录文件时登记文件名，正常关闭时清除登记。下次进程启动或下一趟行程开始前，若登记仍在、
 * 文件未在写入且该趟不会被恢复，则按记录中已有内容补写可重算的收尾事件：trip_stats（时长、定位次数、离开出发地方式）
 * 与 stop，时刻均取记录最后一行的时刻，并以 finalizedBy 标注。无法由记录重算的内容（定位请求与唤醒次数、待命时长）不补写。
 *
 * 只向记录文件末尾追加，不修改、不删除已有记录；不调用任何学习逻辑，学习数据不受影响。
 */
object TripFinalize {
    private const val PREFS = "trace_open"
    private const val KEY_FILE = "file"
    /** 收尾方式取值：进程被系统终止后，由下次启动按已有记录补写收尾事件 */
    const val FINALIZED_BY_RECOVERY = "recovery"
    private val markLock = Any()

    /**
     * [TraceLog] 打开记录文件时调用：登记正在写入的文件名（同步写入，进程随即被终止时登记仍保留）。
     * 登记值为「文件名|登记时刻」，同一文件的每次打开各不相同；返回登记值，关闭时凭此清除。
     */
    fun markOpen(ctx: Context, name: String): String {
        val mark = name + "|" + System.nanoTime()
        synchronized(markLock) { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_FILE, mark).commit() }
        return mark
    }

    /** 记录正常关闭或补写完成后调用：仅当登记值仍是 [mark] 时清除，避免清掉此后新的登记 */
    fun markClosed(ctx: Context, mark: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(markLock) { if (p.getString(KEY_FILE, null) == mark) p.edit().remove(KEY_FILE).commit() }
    }

    private fun pendingMark(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_FILE, null)

    /**
     * 检查登记的记录文件，需要时补写收尾事件。[keep] 对该文件返回 true 时（该趟仍可恢复）不处理，登记保留。
     * 密钥不可用、文件正在写入或读取后又有写入时不处理，登记保留，下次再试。可在任意线程调用。
     */
    @Synchronized
    fun runPending(ctx: Context, keep: (File) -> Boolean) {
        val mark = pendingMark(ctx) ?: return
        val f = File(TraceStore.dir(ctx), mark.substringBefore('|'))
        if (!f.exists()) { markClosed(ctx, mark); return }
        if (keep(f) || TraceStore.isOpen(f) || !LocalCrypto.ready(ctx)) return
        val len = f.length()
        val lines = TraceStore.readLines(ctx, f)
        if (lines.isEmpty()) return
        val out = backfill(lines)
        if (out.isEmpty() || TraceStore.appendIfIdle(ctx, f, out.map { it.toString() }, len)) markClosed(ctx, mark)
    }

    /** 由一个记录文件的各行生成需补写的收尾事件（按写入顺序）；该文件最后一次 start 之后已有 stop 时返回空列表 */
    fun backfill(lines: List<String>): List<JSONObject> {
        val rows = lines.mapNotNull { l -> runCatching { JSONObject(l) }.getOrNull()?.takeIf { it.has("t") } }
        fun isEv(o: JSONObject, e: String) = o.optString("k") == "ev" && o.optString("e") == e
        val lastStart = rows.indexOfLast { isEv(it, "start") }
        if (lastStart < 0 || rows.indexOfLast { isEv(it, "stop") } > lastStart) return emptyList()
        val since = rows.subList(lastStart, rows.size)
        val startAt = rows[lastStart].optLong("t")
        val endAt = since.maxOf { it.optLong("t") }
        val out = ArrayList<JSONObject>()

        // 资源统计：口径与在线一致，自本进程启动（最后一次 start）起算；定位请求、唤醒次数与待命时长无法由记录重算，不写
        if (since.none { isEv(it, "trip_stats") }) {
            val dep = since.lastOrNull { isEv(it, "depart") }
            val departAt = dep?.optLong("at", 0L)?.takeIf { it > 0L }
            out += JSONObject().put("e", "trip_stats")
                .put("durS", (endAt - startAt) / 1000)
                .put("locFix", since.count { it.optString("k") == "loc" })
                .put("preDepartS", ((departAt ?: endAt) - startAt).coerceAtLeast(0L) / 1000)
                .put("departBy", dep?.optString("by")?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
                .put("finalizedBy", FINALIZED_BY_RECOVERY)
        }

        out += JSONObject().put("e", "stop").put("finalizedBy", FINALIZED_BY_RECOVERY)
        out.forEach { it.put("t", endAt).put("k", "ev") }
        return out
    }
}
