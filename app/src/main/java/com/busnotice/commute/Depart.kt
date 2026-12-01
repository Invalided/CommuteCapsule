package com.busnotice.commute

import java.security.MessageDigest
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * 离开出发地（出门）识别。纯逻辑，不依赖 Android，在线判定与离线回放共用。
 *
 * 输入：累计步数（计步芯片）、出发地 Wi-Fi 的连接状态、服务基站变化、定位；判定一次后不再变化。
 * 判定依据（[Result.by]）：
 *  - [BY_WIFI]：此前连着出发地 Wi-Fi，断开前 [WIFI_LEAD_MS] 至断开后 [WIFI_WALK_WINDOW_MS] 内出现持续步行
 *    （步频 ≥ [WALK_RATE] 步/秒，持续 ≥ [WIFI_WALK_MS]）。离开时刻取该段步行的起点。
 *  - [BY_MOVE]：没有出发地 Wi-Fi 信息或已断开时，持续步行 ≥ [WALK_MS]，且定位有净位移：
 *    距出发地中心（扣除精度）≥ [MOVE_M]，或距步行开始前最后一个定位（扣除精度）≥ [MOVE_M]。
 *  - [BY_CELL]：同上但步行开始后没有可用定位，持续步行 ≥ [WALK_CELL_ONLY_MS] 且步行期间服务基站至少变化 [CELL_ONLY_CHANGES] 次。
 *  - [BY_LEAVE_WIFI]、[BY_LEAVE_LOC]、[BY_AWAY]：由外部给出（「离开某地才启动」的行程、启动时已不在出发地），见 [markExternal]。
 *
 * 防误判：连着出发地 Wi-Fi 时一律不判定；出发地内来回走动没有净位移，也凑不够持续步行时长。
 * 出发地中心与车站很近时（例如车站在出发地判定半径之内），位移阈值仍取小值，不依赖出发地半径。
 */
class DepartDetector(
    /** 出发地中心（WGS-84）；未学到时为 null，只按步行起点前后的位移判断 */
    var center: Pair<Double, Double>? = null,
) {
    data class Result(
        /** 离开时刻（持续步行的起点或 Wi-Fi 断开时刻） */
        val at: Long,
        /** 作出判定的时刻 */
        val decidedAt: Long,
        val by: String,
        /** 判定时已持续步行的秒数 */
        val walkS: Int = 0,
        /** 判定所用的净位移（米，已扣除精度）；未用位置时为 null */
        val moveM: Int? = null,
        /** 步行期间服务基站是否变化 */
        val cell: Boolean = false,
    )

    data class Fix(val t: Long, val lat: Double, val lng: Double, val acc: Float)

    companion object {
        const val WALK_RATE = 0.8
        /** 两条步数记录相隔不超过此值时，按 [WALK_RATE] 判断是否在步行 */
        const val STEP_GAP_MS = 15_000L
        /**
         * 进程被系统冻结时步数记录会出现长间隔：间隔不超过 [STEP_LONG_GAP_MS] 且平均步频 ≥ [WALK_RATE_LONG]
         * （即间隔内至少约三分之二的时间在步行）时仍按持续步行计；更长的间隔视为中断。
         */
        const val STEP_LONG_GAP_MS = 180_000L
        const val WALK_RATE_LONG = 1.2
        const val WIFI_WALK_MS = 30_000L
        const val WIFI_LEAD_MS = 60_000L
        const val WIFI_WALK_WINDOW_MS = 90_000L
        const val WALK_MS = 45_000L
        const val WALK_CELL_ONLY_MS = 90_000L
        const val CELL_ONLY_CHANGES = 2
        const val MOVE_M = 35.0
        /** 参与位移判断的定位精度上限（米）：室内网络定位与搜星中的 GPS 漂移较大，不采用 */
        const val FIX_ACC_M = 60f
        /** 步行开始前的参照定位最多回看多久 */
        const val ANCHOR_BACK_MS = 3 * 60_000L

        const val BY_WIFI = "wifi_walk"
        const val BY_MOVE = "walk_move"
        const val BY_CELL = "walk_cell"
        const val BY_LEAVE_WIFI = "leave_wifi"
        const val BY_LEAVE_LOC = "leave_loc"
        const val BY_AWAY = "start_away"

        fun distM(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
            val dy = (aLat - bLat) * 110_540.0
            val dx = (aLng - bLng) * 111_320.0 * cos(Math.toRadians((aLat + bLat) / 2))
            return sqrt(dx * dx + dy * dy)
        }
    }

    var result: Result? = null; private set

    // ---------- 步行 ----------
    private var lastStepT = 0L
    private var lastStepN = -1L
    /** 当前（或最近一段）持续步行的起止；runStart = 0 表示尚无步行段 */
    var runStart = 0L; private set
    var runLast = 0L; private set
    /** 当前是否处于持续步行中（最近一段步数间隔满足步频） */
    var walking = false; private set
    /** 最近一次有实际步数增加（≥ 3 步）的时刻 */
    var lastStepAt = 0L; private set
    /** 最近一条累计步数；没有记录时为 -1 */
    val steps: Long get() = lastStepN

    /** 刚结束的步行段在此时长内仍参与判定（定位常晚于步行到达） */
    private val RECENT_RUN_MS = 60_000L

    /** 当前或刚结束（[RECENT_RUN_MS] 内）的步行段时长，毫秒；没有时为 0 */
    fun walkMs(now: Long = lastStepT): Long =
        if (runStart > 0L && (walking || now - runLast <= RECENT_RUN_MS)) runLast - runStart else 0L

    fun step(t: Long, n: Long) {
        if (lastStepN < 0 || t <= lastStepT) { if (lastStepN < 0) { lastStepT = t; lastStepN = n }; return }
        val dt = t - lastStepT
        val dn = n - lastStepN
        if (dn >= 3) lastStepAt = t
        val rate = dn * 1000.0 / dt
        val walk = if (dt <= STEP_GAP_MS) rate >= WALK_RATE else dt <= STEP_LONG_GAP_MS && rate >= WALK_RATE_LONG
        if (walk) {
            if (!walking) { runStart = lastStepT; walking = true }
            runLast = t
        } else {
            walking = false
        }
        lastStepT = t; lastStepN = n
        check(t)
    }

    // ---------- 出发地 Wi-Fi ----------
    /** 当前是否连着出发地 Wi-Fi；null 为未知（无 Wi-Fi 记录或尚未学到出发地 Wi-Fi） */
    var onPlaceWifi: Boolean? = null; private set
    private var everOnPlaceWifi = false
    private var wifiOffAt = 0L

    fun wifi(t: Long, onPlace: Boolean) {
        if (onPlace) { everOnPlaceWifi = true; wifiOffAt = 0L }
        else if (onPlaceWifi == true) wifiOffAt = t
        onPlaceWifi = onPlace
        check(t)
    }

    // ---------- 基站与定位 ----------
    private val cellChanges = ArrayDeque<Long>()
    private val fixes = ArrayDeque<Fix>()

    fun cellChange(t: Long) {
        cellChanges.addLast(t); while (cellChanges.size > 20) cellChanges.removeFirst()
        check(t)
    }

    fun fix(t: Long, lat: Double, lng: Double, acc: Float) {
        if (acc.isNaN() || acc > FIX_ACC_M) return
        fixes.addLast(Fix(t, lat, lng, acc))
        while (fixes.size > 60 || (fixes.isNotEmpty() && t - fixes.first().t > 15 * 60_000L)) fixes.removeFirst()
        check(t)
    }

    /** 外部给出的离开（离开某地才启动的行程、启动时已不在出发地）；已判定过则忽略 */
    fun markExternal(at: Long, by: String): Result? {
        if (result != null) return null
        return Result(at, at, by).also { result = it }
    }

    /** 按当前输入尝试判定；判定成功返回结果（只返回一次） */
    fun check(now: Long): Result? {
        if (result != null) return null
        // 连着出发地 Wi-Fi：人仍在出发地，出发地内走动不算离开
        if (onPlaceWifi == true) return null
        val walkMs = walkMs(now)
        if (walkMs <= 0L) return null
        // 1. 出发地 Wi-Fi 断开前后出现持续步行
        if (everOnPlaceWifi && wifiOffAt > 0L) {
            val from = maxOf(runStart, wifiOffAt - WIFI_LEAD_MS)
            if (runLast <= wifiOffAt + WIFI_WALK_WINDOW_MS && runLast - from >= WIFI_WALK_MS) {
                val at = if (runStart >= wifiOffAt - 2 * WIFI_LEAD_MS) minOf(runStart, wifiOffAt) else wifiOffAt
                return Result(at, now, BY_WIFI, (walkMs / 1000).toInt(), null, cellSince(runStart)).also { result = it }
            }
        }
        // 2. 持续步行 + 净位移
        if (walkMs >= WALK_MS) {
            val moved = moveM()
            if (moved != null && moved >= MOVE_M)
                return Result(runStart, now, BY_MOVE, (walkMs / 1000).toInt(), moved.toInt(), cellSince(runStart)).also { result = it }
            // 3. 没有可用定位：更长的持续步行 + 基站变化
            if (walkMs >= WALK_CELL_ONLY_MS && cellChanges.count { it >= runStart - 30_000L } >= CELL_ONLY_CHANGES && !fixAfterRun())
                return Result(runStart, now, BY_CELL, (walkMs / 1000).toInt(), null, true).also { result = it }
        }
        return null
    }

    private fun cellSince(t: Long) = cellChanges.any { it >= t - 30_000L }

    private fun fixAfterRun() = fixes.any { it.t > runStart + 15_000L }

    /** 步行开始后最新一个定位的净位移（米，扣除精度）：取「距出发地中心」与「距步行前参照定位」两者较大者 */
    private fun moveM(): Double? {
        val last = fixes.lastOrNull { it.t > runStart + 10_000L } ?: return null
        val c = center
        val fromCenter = c?.let { distM(it.first, it.second, last.lat, last.lng) - last.acc }
        // 参照定位取步行开始前回看窗口内精度最好的一个（精度相同取较晚者）
        val anchor = fixes.filter { it.t <= runStart + 5_000L && it.t >= runStart - ANCHOR_BACK_MS }
            .minWithOrNull(compareBy<Fix> { it.acc }.thenByDescending { it.t })
        val fromAnchor = anchor?.let { distM(it.lat, it.lng, last.lat, last.lng) - maxOf(it.acc, last.acc) }
        return listOfNotNull(fromCenter, fromAnchor).maxOrNull()
    }
}

/**
 * 离开出发地后在首段公交上车站附近等车，以及等车后随车离站。纯逻辑，在线判定与单元测试共用。
 *
 * 出发地离车站很近时（车站在出发地判定半径之内），常规的「走到站牌 [CommuteService] 120 米内」可能一直不成立；
 * 已识别离开、步行停止 [STILL_MS] 以上、且定位在首段上车站 [RADIUS_M] 米内时，视为在站等车。
 * 在站等车后，满足以下全部条件即判定已随车离站（上车）：
 *  - 可信 GPS 车速 > [LEAVE_SPD] 米/秒；
 *  - 距等车位置 ≥ [LEAVE_M] 米；
 *  - 自最后一次在站定位以来步数 ≤ [LEAVE_STEPS]（步行或跑步离开不算）；
 *  - 距最后一次在站定位不超过 [LEAVE_WINDOW_MS]；超过时（进程被冻结、定位稀疏）放宽到 [LEAVE_LONG_MS]，
 *    但须有步数记录且定位不偏离本段线路。
 * 上车时刻取最后一次在站定位的时刻；间隔超过 [LEAVE_WINDOW_MS] 时按 [EST_BUS_SPD] 由离站距离倒推，且不早于最后一次在站定位。
 */
object StopWait {
    const val STILL_MS = 60_000L
    const val RADIUS_M = 250.0
    const val LEAVE_SPD = 6f
    const val LEAVE_M = 250.0
    const val LEAVE_WINDOW_MS = 4 * 60_000L
    const val LEAVE_LONG_MS = 15 * 60_000L
    const val LEAVE_STEPS = 30L
    /** 倒推上车时刻所用的公交平均车速（米/秒，含停站） */
    const val EST_BUS_SPD = 6.0
    /** 判定「仍在站上」的半径：等车位置 [AT_STOP_M] 米 + 定位精度 */
    const val AT_STOP_M = 60.0

    /** 是否进入在站等车：已离开出发地、步行已停止足够久、定位在上车站附近 */
    fun atStop(now: Long, departed: Boolean, lastStepAt: Long, departAt: Long, stopDistM: Double?, acc: Float): Boolean {
        if (!departed || stopDistM == null || acc.isNaN() || acc > 100f) return false
        val quietFrom = maxOf(lastStepAt, departAt)
        return now - quietFrom >= STILL_MS && stopDistM <= RADIUS_M + minOf(acc, 50f).toDouble()
    }

    /** 定位是否仍在等车位置 */
    fun stillAtStop(waitLat: Double, waitLng: Double, lat: Double, lng: Double, acc: Float): Boolean =
        acc <= 100f && DepartDetector.distM(waitLat, waitLng, lat, lng) <= AT_STOP_M + acc

    /**
     * 是否已随车离站；成立时返回上车时刻，否则返回 null。
     * [onRoute] 为本次定位是否贴近本段线路，没有线路数据时为 null。
     */
    fun leftStop(fixT: Long, spd: Float?, trusted: Boolean, distFromWaitM: Double, lastAtStopT: Long, stepsSinceAtStop: Long?,
                 onRoute: Boolean? = null): Long? {
        if (!trusted || spd == null || spd <= LEAVE_SPD || distFromWaitM < LEAVE_M || lastAtStopT <= 0L) return null
        if (stepsSinceAtStop != null && stepsSinceAtStop > LEAVE_STEPS) return null
        val gap = fixT - lastAtStopT
        if (gap < 0L) return null
        if (gap <= LEAVE_WINDOW_MS) return lastAtStopT
        if (gap > LEAVE_LONG_MS || stepsSinceAtStop == null || onRoute == false) return null
        return maxOf(lastAtStopT, fixT - (distFromWaitM / EST_BUS_SPD * 1000).toLong())
    }
}

/** Wi-Fi 标识的加盐哈希：行程记录与本机学习只保存哈希，不保存 SSID、BSSID 明文 */
object WifiHash {
    /** 取 SHA-256 的前 12 位十六进制；盐为本机随机生成，不同设备之间的哈希不可比对 */
    fun of(salt: String, value: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest("$salt|$value".toByteArray(Charsets.UTF_8))
        return d.take(6).joinToString("") { "%02x".format(it) }
    }

    /** 系统在无权限时返回的占位 BSSID，视为未知 */
    fun validBssid(b: String?): Boolean = !b.isNullOrEmpty() && b != "02:00:00:00:00:00" && b != "00:00:00:00:00:00"
}

/** 一次行程的资源统计，结束时写入 `trip_stats` */
class TripStats {
    var locRequests = 0
    var locFixes = 0
    var wakes = 0
    private var standbyFrom = 0L
    var standbyMs = 0L; private set

    fun standby(on: Boolean, now: Long) {
        if (on && standbyFrom == 0L) standbyFrom = now
        else if (!on && standbyFrom > 0L) { standbyMs += now - standbyFrom; standbyFrom = 0L }
    }

    fun standbyTotal(now: Long) = standbyMs + if (standbyFrom > 0L) now - standbyFrom else 0L

    fun reset() { locRequests = 0; locFixes = 0; wakes = 0; standbyFrom = 0L; standbyMs = 0L }
}
