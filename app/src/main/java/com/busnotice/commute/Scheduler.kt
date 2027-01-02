package com.busnotice.commute

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** 用精确闹钟在每个时间窗开始前唤醒：不常驻后台，也就不怕被杀 */
object Scheduler {
    private const val TAG = "Scheduler"
    const val EXTRA_PLAN_ID = "tripId"
    const val EXTRA_WATCH = "watch"
    const val WATCH_EVERY_MS = 2 * 60_000L

    fun rescheduleAll(ctx: Context) {
        TripStore.all(ctx).forEach { schedule(ctx, it) }
        PlaceSampler.ensure(ctx)
        BusSampler.schedule(ctx)
    }

    fun schedule(ctx: Context, plan: Trip) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = alarmIntent(ctx, plan.id)
        am.cancel(pi)
        GeoWatch.register(ctx, plan)
        BusSampler.schedule(ctx)
        if (!plan.enabled || plan.dayMask == 0 || plan.legs.isEmpty()) return
        // 「离开某地才弹」：保存时正好在窗口里，一分钟后就开始留意
        if (plan.leaveMode() && inWindow(plan, LocalDateTime.now(), ctx) && !ranToday(ctx, plan.id)) {
            scheduleWatch(ctx, plan, System.currentTimeMillis() + 60_000L)
        }
        val at = nextTrigger(plan, LocalDateTime.now(), ctx) ?: return
        val millis = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        }
        Log.i(TAG, "${plan.name} 下次唤醒 $at")
    }

    /** 这趟今天已经跑过（自动或手动启动过）：当天不再「留意离开」自动拉起，免得到家后又被重新开始 */
    fun markRan(ctx: Context, planId: String) {
        ctx.getSharedPreferences("ran_day", Context.MODE_PRIVATE).edit().putLong(planId, LocalDate.now().toEpochDay()).apply()
        DepartAdvisor.current.value = null
    }

    /** 误启动（没出发就收起）：撤销「今天已经走过」 */
    fun unmarkRan(ctx: Context, planId: String) {
        ctx.getSharedPreferences("ran_day", Context.MODE_PRIVATE).edit().remove(planId).apply()
    }

    fun ranToday(ctx: Context, planId: String): Boolean =
        ctx.getSharedPreferences("ran_day", Context.MODE_PRIVATE).getLong(planId, -1L) == LocalDate.now().toEpochDay()

    /** 窗口内、今天还没跑过的行程（刷卡弹窗 / Wi-Fi 断开时用来直接启动） */
    fun pendingInWindow(ctx: Context): Trip? {
        val now = LocalDateTime.now()
        return TripStore.all(ctx).firstOrNull { it.enabled && it.legs.isNotEmpty() && inWindow(it, now, ctx) && !ranToday(ctx, it.id) }
    }

    /** 马上做一次「离开了没有」检查（Wi-Fi 断开时由无障碍服务叫） */
    fun watchNow(ctx: Context, plan: Trip) {
        runCatching { watchIntent(ctx, plan.id).send() }
    }

    fun cancel(ctx: Context, planId: String) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am.cancel(alarmIntent(ctx, planId)); am.cancel(watchIntent(ctx, planId))
        GeoWatch.unregister(ctx, planId)
    }

    /** 是否处于时间窗内；传入 ctx 时按法定节假日与调休调整（见 [WorkCalendar]），否则仅按星期几判断 */
    fun inWindow(plan: Trip, now: LocalDateTime, ctx: Context? = null): Boolean {
        val m = now.hour * 60 + now.minute
        return WorkCalendar.runsOn(ctx, plan, now.toLocalDate()) && m >= plan.startMinute && m < plan.endMinute
    }

    /** Wi-Fi 断开回调：马上看一次 */
    fun watchNow(ctx: Context, planId: String) {
        runCatching { watchIntent(ctx, planId).send() }
    }

    /** 窗口内的下一次「看看离开没有」 */
    fun scheduleWatch(ctx: Context, plan: Trip, atMillis: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = watchIntent(ctx, plan.id)
        if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
    }

    private fun watchIntent(ctx: Context, planId: String): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, planId.hashCode() + 1,
            Intent(ctx, AlarmReceiver::class.java).putExtra(EXTRA_PLAN_ID, planId).putExtra(EXTRA_WATCH, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** 下一次「时间窗开始 - 预热」的时刻；如果此刻正处于窗口内，返回 null 由调用方立即启动 */
    fun nextTrigger(plan: Trip, now: LocalDateTime, ctx: Context? = null): LocalDateTime? {
        // 向后查找 31 天：长假（如 9 天春节）期间仍能排到假期后的第一个工作日
        for (d in 0..31) {
            val day: LocalDate = now.toLocalDate().plusDays(d.toLong())
            if (!WorkCalendar.runsOn(ctx, plan, day)) continue
            val warm = if (plan.leaveMode()) 0 else plan.warmupMin
            // 学到了这天通常几点走：晚点再弹，不在公司白挂着胶囊
            val learned = if (ctx != null && !plan.leaveMode()) Learn.learnedStart(ctx, plan, day.dayOfWeek.value) else null
            val t = day.atStartOfDay().plusMinutes((learned ?: (plan.startMinute - warm)).toLong())
            if (t.isAfter(now)) return t
        }
        return null
    }

    fun nextTriggerText(plan: Trip, ctx: Context? = null): String {
        val t = nextTrigger(plan, LocalDateTime.now(), ctx) ?: return "未安排"
        val days = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        val today = LocalDate.now()
        // 今日为法定节假日：说明今天不自动启动，需要时可手动开始
        val holidayPrefix = if (ctx != null && WorkCalendar.skippedToday(ctx, plan, today)) "今日为法定节假日，不自动启动 · 下次 " else ""
        val far = t.toLocalDate().isAfter(today.plusDays(6))
        val dayText = when (t.toLocalDate()) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            else -> if (far) "${t.monthValue} 月 ${t.dayOfMonth} 日" else days[t.dayOfWeek.value - 1]
        }
        if (plan.leaveMode()) {
            if (inWindow(plan, LocalDateTime.now(), ctx)) return "正在留意离开出发地"
            return holidayPrefix + "$dayText %02d:%02d 起留意离开出发地".format(t.hour, t.minute)
        }
        val learned = ctx != null && Learn.learnedStart(ctx, plan, t.dayOfWeek.value) != null
        return holidayPrefix + "$dayText %02d:%02d ${if (learned) "按习惯弹出" else "预热"}".format(t.hour, t.minute)
    }

    private fun alarmIntent(ctx: Context, planId: String): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, planId.hashCode(),
            Intent(ctx, AlarmReceiver::class.java).putExtra(EXTRA_PLAN_ID, planId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra(Scheduler.EXTRA_PLAN_ID) ?: return
        val plan = TripStore.get(ctx, id) ?: return
        if (!intent.getBooleanExtra(Scheduler.EXTRA_WATCH, false)) Scheduler.schedule(ctx, plan) // 排下一天
        if (plan.leaveMode()) {
            // 不固定的出发时间：粗定位一次，走出范围才启动胶囊，否则几分钟后再看
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try { watch(ctx, plan) } finally { pending.finish() }
            }
            return
        }
        Diag.mark(ctx, "闹钟已触发")
        start(ctx, plan)
    }

    private suspend fun watch(ctx: Context, plan: Trip) {
        if (CommuteService.instance != null) return
        if (Scheduler.ranToday(ctx, plan.id)) { Diag.mark(ctx, "${plan.name}：今天已经走过，不再自动启动"); return }
        val now = LocalDateTime.now()
        if (!Scheduler.inWindow(plan, now, ctx)) {
            Diag.mark(ctx, "${plan.name}：窗口内一直没离开出发地"); return
        }
        // 出发地 Wi-Fi：还连着 → 人还在，不用定位；刚才还连着、现在断了 → 已经离开
        val ssid = OfficeWifi.current(ctx)
        fun log(what: String, vararg kv: Pair<String, Any?>) = BusSampler.write(ctx, org.json.JSONObject()
            .put("t", System.currentTimeMillis()).put("k", "watch").put("trip", plan.name).put("what", what)
            .apply { kv.forEach { (k, v) -> put(k, v ?: org.json.JSONObject.NULL) } })
        // 已连上上车站基站且处于地下区号：人已进站，直接开始（地下取不到精确定位，不等定位）
        if (GeoWatch.atBoardStation(ctx, plan)) {
            OfficeWifi.clearLost(ctx, plan.id); OfficeWifi.unlisten(ctx)
            log("leave_by_cell")
            Diag.mark(ctx, "已连上上车站基站，判断已进站，自动启动")
            withContext(Dispatchers.Main) { start(ctx, plan) }
            return
        }
        if (ssid != null && OfficeWifi.known(ctx, plan.id, ssid)) {
            OfficeWifi.markOn(ctx, plan.id); OfficeWifi.clearLost(ctx, plan.id)
            OfficeWifi.listen(ctx, plan.id)
            log("on_wifi")
            Scheduler.scheduleWatch(ctx, plan, System.currentTimeMillis() + Scheduler.WATCH_EVERY_MS)
            return
        }
        // 出发地 Wi-Fi 断了：可能只是切了流量。先记下断开时的步数，之后走了 30 步以上才算离开；没走动就继续按定位判断
        if (ssid == null && OfficeWifi.wasOnRecently(ctx, plan.id)) {
            val steps = StepCount.read(ctx)
            val lost = OfficeWifi.lost(ctx, plan.id)
            if (lost == null) {
                OfficeWifi.markLost(ctx, plan.id, System.currentTimeMillis(), steps ?: -1f)
                log("wifi_lost", "steps" to steps)
                Scheduler.scheduleWatch(ctx, plan, System.currentTimeMillis() + 45_000L)
                return
            }
            val walked = if (steps != null && lost.second >= 0f) steps - lost.second else null
            if (walked != null && walked >= 30f) {
                OfficeWifi.clearOn(ctx, plan.id); OfficeWifi.clearLost(ctx, plan.id); OfficeWifi.unlisten(ctx)
                TraceLog.event("leave_by_wifi")
                log("leave_by_wifi", "walked" to walked, "sinceLostS" to (System.currentTimeMillis() - lost.first) / 1000)
                // 离开时刻取首次发现出发地 Wi-Fi 断开的时刻，供行程记录「出门」节点使用
                DepartStore.markLeave(ctx, plan.id, DepartDetector.BY_LEAVE_WIFI, lost.first)
                Diag.mark(ctx, "出发地 Wi-Fi 断开并且走动了 ${walked.toInt()} 步，判断已离开，自动启动")
                withContext(Dispatchers.Main) { start(ctx, plan) }
                return
            }
            log("wifi_lost_wait", "walked" to walked)
        }
        // 外层超时要比 Loc.current 里的 8 秒长，否则现取的位置永远拿不到；超过 2 分钟的旧位置不算数
        val loc = withTimeoutOrNull(12_000) { Loc.current(ctx) }
            ?.takeIf { System.currentTimeMillis() - it.time < 120_000 }
        val d = loc?.let { Geo.distanceM(it.latitude, it.longitude, plan.leaveLat, plan.leaveLng) }
        val slack = (loc?.accuracy ?: 0f).coerceAtMost(50f)
        log("loc", "d" to d?.toInt(), "acc" to loc?.accuracy?.toInt(), "p" to loc?.provider)
        if (d != null && d > plan.leaveRadiusM + slack) {
            OfficeWifi.clearLost(ctx, plan.id); OfficeWifi.unlisten(ctx)
            DepartStore.markLeave(ctx, plan.id, DepartDetector.BY_LEAVE_LOC, loc?.time ?: System.currentTimeMillis())
            // 带上判断依据（距离 / 精度 / 半径 / 定位来源），误启动时能从行程记录里看出是哪个定位点惹的
            Diag.mark(ctx, "已离开出发地，自动启动（距 %d 米 · 精度 %d 米 · 半径 %d 米 · %s · %d 秒前）".format(
                d.toInt(), loc?.accuracy?.toInt() ?: -1, plan.leaveRadiusM, loc?.provider ?: "?", (System.currentTimeMillis() - (loc?.time ?: 0L)) / 1000))
            withContext(Dispatchers.Main) { start(ctx, plan) }
        } else {
            // 人在出发地范围内：顺便记下连着的 Wi-Fi（满 2 天就当出发地 Wi-Fi 用）
            if (d != null && ssid != null) OfficeWifi.observe(ctx, plan.id, ssid)
            if (loc == null) Diag.mark(ctx, "留意离开中：这次没拿到位置")
            val soon = OfficeWifi.lost(ctx, plan.id) != null && OfficeWifi.wasOnRecently(ctx, plan.id)
            Scheduler.scheduleWatch(ctx, plan, System.currentTimeMillis() + if (soon) 45_000L else Scheduler.WATCH_EVERY_MS)
        }
    }

    private fun start(ctx: Context, plan: Trip) {
        try {
            CommuteService.start(ctx, plan.id, manual = false)
        } catch (e: Exception) {
            Diag.mark(ctx, "系统不让后台启动：${e.javaClass.simpleName}")
            LiveNotifier.fallback(ctx, plan)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Scheduler.rescheduleAll(ctx)
    }
}

/** 记录最近一次自动启动发生了什么，首页显示，方便排查被系统拦截 */
object Diag {
    fun mark(ctx: Context, what: String) {
        TraceLog.event("diag", "msg" to what)
        note(ctx, what)
    }

    /** 只记到首页诊断，不写行程记录（供记录读写路径内部调用，避免重入） */
    fun note(ctx: Context, what: String) {
        val t = java.time.LocalDateTime.now()
        ctx.getSharedPreferences("diag", Context.MODE_PRIVATE).edit()
            .putString("last", "%d/%d %02d:%02d %s".format(t.monthValue, t.dayOfMonth, t.hour, t.minute, what)).apply()
    }

    fun last(ctx: Context): String? = ctx.getSharedPreferences("diag", Context.MODE_PRIVATE).getString("last", null)
}
