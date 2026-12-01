package com.busnotice.commute

import android.content.Context
import java.security.SecureRandom
import java.time.LocalDate

/**
 * 家与公司的 Wi-Fi（只存本机）：行程开始后、离开出发地之前，人在家或公司且连续连接同一 Wi-Fi 满 [NEED_MS]，
 * 为该 Wi-Fi 记一天；不同日期满 [NEED_DAYS] 天即视为该地点的 Wi-Fi，用于离开出发地识别（[DepartDetector]）。
 *
 * 只保存加盐哈希（[WifiHash]），不保存 SSID、BSSID 明文；盐为本机随机生成。BSSID 与 SSID 分别计数：
 * 双频或多个路由器的同名网络切换 BSSID 时，按 SSID 仍可认出。
 * 与 [OfficeWifi]（「离开某地才启动」的行程使用的出发地 Wi-Fi）各自独立，互不覆盖；本对象不提供清除操作。
 * 数据存于 `leave_wifi`，随系统备份与迁移文件一并保存。
 */
object PlaceWifi {
    private const val PREFS = "leave_wifi"
    private const val KEY_SALT = "pw_salt"
    const val NEED_DAYS = 2
    const val NEED_MS = 5 * 60_000L
    private const val KEEP_DAYS = 30L

    @Synchronized
    fun salt(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.getString(KEY_SALT, null)?.let { return it }
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val s = b.joinToString("") { "%02x".format(it) }
        p.edit().putString(KEY_SALT, s).apply()
        return s
    }

    private fun key(label: Places.Label, kind: String, hash: String) = "pw_${label.name}_${kind}_$hash"

    /** 记一次：人在 [label] 且连续连接该 Wi-Fi 满 [NEED_MS] */
    fun observe(ctx: Context, label: Places.Label, bssidHash: String?, ssidHash: String?) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = LocalDate.now().toEpochDay()
        val e = p.edit()
        listOfNotNull(bssidHash?.let { key(label, "b", it) }, ssidHash?.let { key(label, "s", it) }).forEach { k ->
            val days = (p.getStringSet(k, emptySet()) ?: emptySet()).toMutableSet()
            days += today.toString()
            days.removeAll { (it.toLongOrNull() ?: 0L) < today - KEEP_DAYS }
            e.putStringSet(k, days)
        }
        e.apply()
    }

    /** 该 Wi-Fi 是否已学为 [label] 的 Wi-Fi */
    fun known(ctx: Context, label: Places.Label, bssidHash: String?, ssidHash: String?): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun days(k: String) = p.getStringSet(k, emptySet())?.size ?: 0
        return (bssidHash != null && days(key(label, "b", bssidHash)) >= NEED_DAYS) ||
            (ssidHash != null && days(key(label, "s", ssidHash)) >= NEED_DAYS)
    }
}

/**
 * 离开出发地的状态（只存本机，不随备份迁移）：
 *  - 「离开某地才启动」的行程，由 [Scheduler] 在判定离开时写入依据与时刻，行程启动时读取一次；
 *  - 当天已识别的离开时刻，服务被系统终止后重启时沿用，不重复识别。
 */
object DepartStore {
    private const val PREFS = "depart_state"
    private const val KEEP_MS = 3 * 60 * 60_000L
    private const val LEAVE_FRESH_MS = 10 * 60_000L

    fun markLeave(ctx: Context, tripId: String, by: String, at: Long) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("leaveBy_$tripId", by).putLong("leaveAt_$tripId", at).putLong("leaveMarked_$tripId", System.currentTimeMillis()).apply()

    /** 取出并清除「离开某地才启动」的依据；超过 [LEAVE_FRESH_MS] 的不用 */
    fun takeLeave(ctx: Context, tripId: String): Pair<Long, String>? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val by = p.getString("leaveBy_$tripId", null)
        val at = p.getLong("leaveAt_$tripId", 0L)
        val marked = p.getLong("leaveMarked_$tripId", 0L)
        p.edit().remove("leaveBy_$tripId").remove("leaveAt_$tripId").remove("leaveMarked_$tripId").apply()
        if (by == null || at <= 0L || System.currentTimeMillis() - marked > LEAVE_FRESH_MS) return null
        return at to by
    }

    fun save(ctx: Context, tripId: String, at: Long, by: String) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("at_$tripId", at).putString("by_$tripId", by).apply()

    /** 同一行程最近 [KEEP_MS] 内已识别的离开 */
    fun recent(ctx: Context, tripId: String): Pair<Long, String>? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = p.getLong("at_$tripId", 0L)
        val by = p.getString("by_$tripId", null) ?: return null
        val now = System.currentTimeMillis()
        if (at <= 0L || now - at > KEEP_MS || LocalDate.now().toEpochDay() != java.time.Instant.ofEpochMilli(at)
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()) return null
        return at to by
    }
}
