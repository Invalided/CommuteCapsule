package com.busnotice.commute

import android.content.Context
import android.content.SharedPreferences
import com.busnotice.commute.engine.LearnRules
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 一次基站采样（TraceLog 每 5 秒查一次服务基站时给出；拿不到的项为 null）。
 * [recorded] 为 true 表示服务小区与上一次不同、本次采样写入了行程记录。
 */
data class CellSnap(val t: Long, val nrTac: Int?, val nrId: Long?, val lteTac: Int?, val lteId: Int?, val recorded: Boolean = false) {
    /** 4G 基站号（eNB）= 小区号去掉最后 8 位扇区号；同一个站台 / 隧道段的几个扇区归成一个 */
    val enb: Int? get() = lteId?.takeIf { it in 1..0x0FFFFFFF }?.let { it ushr 8 }
}

/**
 * 地面区号采样所附的定位信息。
 * @param provider 定位来源（LocationManager 的 provider 名）
 * @param speed 定位给出的速度（m/s），无速度为 null
 * @param accuracy 定位精度（米）
 * @param stationM 到本趟行程任一地铁段起终站的最近距离（米），站点无坐标时为 null
 */
data class SurfaceFix(val provider: String?, val speed: Float?, val accuracy: Float, val stationM: Double? = null)

/**
 * 地铁「地下专网区号」学习（纯逻辑，不依赖 Android，便于单测）。
 *
 * 乘地铁时手机基本全程驻留在同一个 5G 区号（TAC），进站时切入、出站后约一分钟内切出，地面上基本见不到。
 *
 * 地下计数：一趟地铁结束时，采样数 ≥ [MIN_SAMPLES]、采样覆盖时长 ≥ [MIN_SPAN_MS]，且同一区号占比 ≥ [SHARE]，
 * 该区号记一趟。按时长而非单纯按采样数判断，是因为后台被系统冻结时一趟只能采到十几个样本。
 *
 * 地面计数：乘公交途中，仅采用 GPS 定位（速度 ≥ [SURFACE_SPEED]、精度 ≤ [SURFACE_ACC_M]、
 * 距地铁站超过 [STATION_M]）时所见的区号；网络定位的速度在地铁站内常出现数十 m/s 的虚假值，不予采用。
 * 同一趟行程中某区号出现 ≥ [SURFACE_SAMPLES] 次且首末间隔 ≥ [SURFACE_SPAN_MS]，行程结束时记一趟。
 *
 * 判定：地下 ≥ [NEED_TRIPS] 趟且地面 < [NEED_TRIPS] 趟即视为地下区号；地下已达 [STABLE_TRIPS] 趟的区号，
 * 仅当地面趟数超过地下趟数且不少于 [REVOKE_MIN] 趟时才撤销，避免偶发误记导致永久失效。
 *
 * 存储格式带版本号 [VERSION]；读取旧版本数据时丢弃其地面计数（旧规则会把网络定位的虚假速度计为地面），地下计数保留。
 */
class MetroTacLearner(
    val rideTrips: MutableMap<Int, Int> = HashMap(),
    val surfaceTrips: MutableMap<Int, Int> = HashMap(),
) {
    private val rideCount = HashMap<Int, Int>()
    private var rideTotal = 0
    private var rideFirst = 0L
    private var rideLast = 0L
    /** 本趟行程地面采样：区号 → [次数, 首次时刻, 末次时刻] */
    private val surfaceSeen = HashMap<Int, LongArray>()

    /** 读取时是否由旧版本数据升级（地面计数已清空）；调用方保存后应复位 */
    var migrated = false

    /** 由无法解析的存储内容得到的空学习器：不得写回存储（见 MetroCells.save） */
    var unreadableSource = false

    /** 最近一次 [endRide] 的采样数与覆盖秒数（诊断用） */
    var lastRideSamples = 0; private set
    var lastRideSpanSec = 0L; private set

    /** 一次地面计数：区号、本趟采样数、首末间隔秒数、定位来源 */
    data class SurfaceHit(val tac: Int, val samples: Int, val spanSec: Long, val provider: String)

    fun sampleRide(s: CellSnap) {
        val t = s.nrTac ?: return
        if (rideTotal == 0) rideFirst = s.t
        rideLast = s.t
        rideTotal++; rideCount[t] = (rideCount[t] ?: 0) + 1
    }

    /** 记录一次地面采样；定位不符合条件时不记录并返回 false */
    fun sampleSurface(s: CellSnap, fix: SurfaceFix): Boolean {
        val tac = s.nrTac ?: return false
        if (fix.provider != GPS) return false
        if (fix.speed == null || fix.speed < SURFACE_SPEED || fix.accuracy > SURFACE_ACC_M) return false
        if (fix.stationM != null && fix.stationM <= STATION_M) return false
        val a = surfaceSeen[tac]
        if (a == null) surfaceSeen[tac] = longArrayOf(1, s.t, s.t) else { a[0]++; a[2] = s.t }
        return true
    }

    fun hasPendingSurface(): Boolean = surfaceSeen.isNotEmpty()

    /** 一趟地铁坐完；返回这趟计数的区号（不满足条件返回 null） */
    fun endRide(): Int? {
        val top = rideCount.maxByOrNull { it.value }
        val span = if (rideTotal > 0) rideLast - rideFirst else 0L
        val ok = top != null && rideTotal >= MIN_SAMPLES && span >= MIN_SPAN_MS && top.value >= rideTotal * SHARE
        val tac = if (ok) top!!.key else null
        if (tac != null) rideTrips[tac] = (rideTrips[tac] ?: 0) + 1
        lastRideSamples = rideTotal; lastRideSpanSec = span / 1000
        rideCount.clear(); rideTotal = 0; rideFirst = 0L; rideLast = 0L
        return tac
    }

    /** 一趟行程结束：结算地面采样，返回本趟计入地面的区号 */
    fun endSurface(): List<SurfaceHit> {
        val hits = surfaceSeen.entries
            .filter { (_, a) -> a[0] >= SURFACE_SAMPLES && a[2] - a[1] >= SURFACE_SPAN_MS }
            .map { (tac, a) -> SurfaceHit(tac, a[0].toInt(), (a[2] - a[1]) / 1000, GPS) }
        hits.forEach { surfaceTrips[it.tac] = (surfaceTrips[it.tac] ?: 0) + 1 }
        surfaceSeen.clear()
        return hits
    }

    fun isMetroTac(tac: Int?): Boolean {
        if (tac == null) return false
        val ride = rideTrips[tac] ?: 0
        val surface = surfaceTrips[tac] ?: 0
        if (ride < NEED_TRIPS) return false
        if (surface < NEED_TRIPS) return true
        return ride >= STABLE_TRIPS && !(surface > ride && surface >= REVOKE_MIN)
    }

    fun hasLearned(): Boolean = rideTrips.keys.any { isMetroTac(it) }

    fun toJson(): JSONObject = JSONObject()
        .put("v", VERSION)
        .put("ride", JSONObject(rideTrips.mapKeys { it.key.toString() }))
        .put("surface", JSONObject(surfaceTrips.mapKeys { it.key.toString() }))

    companion object {
        const val VERSION = 2
        const val GPS = "gps"
        const val MIN_SAMPLES = 8
        const val MIN_SPAN_MS = 150_000L
        const val SHARE = 0.8
        const val NEED_TRIPS = 2
        const val STABLE_TRIPS = 4
        const val REVOKE_MIN = 3
        const val SURFACE_SPEED = 4f
        const val SURFACE_ACC_M = 50f
        const val SURFACE_SAMPLES = 3
        const val SURFACE_SPAN_MS = 60_000L
        const val STATION_M = 300.0

        fun fromJson(o: JSONObject?): MetroTacLearner {
            fun read(x: JSONObject?): MutableMap<Int, Int> {
                val m = HashMap<Int, Int>()
                x?.keys()?.forEach { k -> k.toIntOrNull()?.let { m[it] = x.optInt(k) } }
                return m
            }
            val old = o != null && o.optInt("v", 1) < VERSION
            val l = MetroTacLearner(read(o?.optJSONObject("ride")), if (old) HashMap() else read(o?.optJSONObject("surface")))
            l.migrated = old
            return l
        }
    }
}

/**
 * 进出站判断（纯逻辑）：连续 2 次采样在地下区号 = 进站；进过之后连续 3 次采样在别的区号（约 15 秒）= 出站。
 * 没拿到 5G 区号（掉到 4G）不算离开，免得隧道里信号抖一下就判出站。
 */
class MetroGate(private val isMetro: (Int?) -> Boolean) {
    private var onN = 0
    private var offN = 0
    private var offSince = 0L
    var sawMetro = false; private set

    enum class Edge { ENTER, EXIT }

    fun feed(s: CellSnap): Pair<Edge, Long>? {
        val tac = s.nrTac ?: return null
        return if (isMetro(tac)) {
            onN++; offN = 0
            if (onN == 2) { sawMetro = true; Edge.ENTER to s.t } else null
        } else {
            if (offN == 0) offSince = s.t
            offN++; onN = 0
            if (offN == 3 && sawMetro) { sawMetro = false; Edge.EXIT to offSince } else null
        }
    }

    fun reset() { onN = 0; offN = 0; offSince = 0L; sawMetro = false }
}

/** 一趟地铁沿途的 4G 基站序列：(基站号, 第一次见到, 最后一次见到)。这版只记录，攒够几趟再拿来认站 */
class MetroFpRecorder {
    private val seq = ArrayList<LongArray>()

    /** metro = 这次采样连着地铁地下区号；只记地下的，出站后地面的基站不混进来 */
    fun sample(s: CellSnap, metro: Boolean = true) {
        if (!metro) return
        val e = s.enb?.toLong() ?: return
        val last = seq.lastOrNull()
        if (last != null && last[0] == e) last[2] = s.t else seq += longArrayOf(e, s.t, s.t)
    }

    fun isEmpty() = seq.isEmpty()

    /** 结束这一趟：少于 3 个基站（没真坐起来）返回 null */
    fun finish(): JSONArray? {
        val out = if (seq.size >= 3) JSONArray().apply { seq.forEach { put(JSONArray().put(it[0]).put(it[1]).put(it[2])) } } else null
        seq.clear()
        return out
    }
}

/**
 * E1：按基站估「离下车站还有多久」（纯逻辑）。
 * 每趟只看地下区号里的基站，最后出现的那个基站就是下车站；各趟里「最后一个」出现最多的当终点。
 * 每个基站：终点第一次出现 - 它第一次出现，取各趟中位数；至少 2 趟见过才用。
 */
object MetroEta {
    const val MIN_RIDES = 3

    /** 终点稳定性下限，与沿线模型、驶离模型共用 [LearnRules.TERMINAL_SHARE_PCT] */
    const val TERMINAL_SHARE_PCT = LearnRules.TERMINAL_SHARE_PCT

    /** rides：每趟按顺序的 (基站号, 第一次见到的毫秒) */
    fun build(rides: List<List<Pair<Long, Long>>>): Map<Long, Long> {
        val ok = rides.filter { it.size >= 3 }
        if (ok.size < MIN_RIDES) return emptyMap()
        // 终点不稳定（占比低于 TERMINAL_SHARE_PCT）不学
        val term = LearnRules.stableTerminal(ok) ?: return emptyMap()
        val rem = HashMap<Long, MutableList<Long>>()
        for (r in ok) {
            val tEnd = r.firstOrNull { it.first == term }?.second ?: continue
            for ((e, t) in r) if (t <= tEnd) rem.getOrPut(e) { ArrayList() } += tEnd - t
        }
        return rem.filterValues { it.size >= 2 }.mapValues { (_, v) -> v.sorted()[v.size / 2] }
    }

    /** 上车站基站判定：首次出现时刻距该次乘车首个地下样本的中位数不超过此值 */
    const val STATION_OFFSET_MS = 90_000L

    /**
     * 上车站（含进站通道与站台）范围内可见的基站。
     * 每次乘车自首个地下样本起，上车站基站在步行进站与候车期间即已出现（历史记录中不超过约 1.5 分钟），
     * 沿途基站须待列车开出后才出现（不少于约 2 分钟）。取出现次数不少于 2 次、首次出现偏移中位数
     * 不超过 [STATION_OFFSET_MS] 的基站。
     */
    fun stationCells(rides: List<List<Pair<Long, Long>>>): Set<Long> {
        val off = HashMap<Long, MutableList<Long>>()
        for (r in rides) {
            if (r.size < 3) continue
            val t0 = r.first().second
            for ((e, t) in r) off.getOrPut(e) { ArrayList() } += t - t0
        }
        return off.filterValues { it.size >= 2 && it.sorted()[(it.size - 1) / 2] <= STATION_OFFSET_MS }.keys
    }

    /** 一天的行程记录 → 地下基站序列（按时间，每个基站第一次出现）；地下样本间隔超过 10 分钟就分段，取最长的一段 */
    fun traceRide(lines: List<String>, isMetroTac: (Int?) -> Boolean): List<Pair<Long, Long>>? {
        val segs = ArrayList<ArrayList<Pair<Long, Long>>>()
        var lastT = 0L
        for (l in lines) {
            if (!l.contains("\"cell\"")) continue
            val o = runCatching { JSONObject(l) }.getOrNull() ?: continue
            if (o.optString("k") != "cell") continue
            val cells = o.optJSONArray("cells") ?: continue
            var nrTac: Int? = null; var lte: Long? = null
            for (i in 0 until cells.length()) {
                val c = cells.optJSONObject(i) ?: continue
                if (nrTac == null && c.optString("type") == "nr") nrTac = c.optInt("tac")
                if (lte == null && c.optString("type") == "lte") lte = c.optLong("id").takeIf { it in 1L..0x0FFFFFFFL }
            }
            if (!isMetroTac(nrTac) || lte == null) continue
            val t = o.optLong("t")
            if (segs.isEmpty() || t - lastT > 10 * 60_000L) segs.add(ArrayList())
            lastT = t
            val e = lte ushr 8
            val cur = segs.last()
            if (cur.none { it.first == e }) cur += e to t
        }
        return segs.maxByOrNull { it.size }?.takeIf { it.size >= 3 }
    }

    /**
     * 合并同一段地铁的历次乘车序列：[stored] 为本机存档（乘车日期 → 序列），[traced] 为从行程记录提取的序列（日期 → 序列）。
     * 同一天两者都有时采用行程记录：存档序列在判定下车时截止，末尾的地下基站可能缺失，致使各趟的终点基站不一致，
     * 终点稳定性检查不通过时 E1、沿线模型与驶离模型均为空；行程记录覆盖当天完整的地下时段，终点一致。
     * 没有行程记录的日期（超出回看范围或记录不可读）仍采用存档。存档本身不做修改。
     */
    fun mergeRides(
        stored: List<Pair<String, List<Pair<Long, Long>>>>,
        traced: Map<String, List<Pair<Long, Long>>>,
    ): List<List<Pair<Long, Long>>> {
        val kept = stored.filter { (day, _) -> day !in traced }.map { it.second }
        return kept + traced.toSortedMap().values
    }

    fun parse(ride: JSONObject): List<Pair<Long, Long>>? {
        if (!ride.optBoolean("mt")) return null   // 未标记为地铁的记录可能混有地面基站，跳过
        val a = ride.optJSONArray("seq") ?: return null
        val seen = HashSet<Long>()
        return (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { x -> x.optLong(0) to x.optLong(1) } }
            .filter { seen.add(it.first) }
    }
}

/** 本机存取（不进仓库、不上传）。
 *
 * 数据防护（见 [DataGuard]）：区号学习结果或乘车序列存档无法解析时，原数据保留并另存副本，此后不再写回，
 * 以免空结果覆盖已学到的数据；存档文件整体替换写入，读写经同一把锁串行执行。
 */
object MetroCells {
    private const val PREFS = "metro_cells"
    private const val KEY_TAC = "tac"
    const val KEEP_RIDES = 60

    /** 写入阻止所用的存储名 */
    const val STORE_TAC = "metro_cells/tac"
    const val STORE_FP = "metro_fp.json"

    /** 乘车序列存档的读写锁：追加（主线程）与读取（IO 线程）不得交错 */
    private val fpLock = Any()

    /**
     * 读取区号学习结果。内容无法解析时返回空学习器并标记 [MetroTacLearner.unreadableSource]：
     * 原值保留并另存副本，此学习器不会被 [save] 写回。
     */
    fun load(ctx: Context): MetroTacLearner = load(
        { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) },
        { ctx.getSharedPreferences(DataGuard.backupPrefsName(PREFS), Context.MODE_PRIVATE) },
    )

    /** [load] 的偏好操作部分：[prefs] 为学习结果所在偏好，[backup] 为损坏副本所在偏好 */
    fun load(prefs: () -> SharedPreferences, backup: () -> SharedPreferences): MetroTacLearner {
        var raw: String? = null
        val r = runCatching {
            raw = prefs().getString(KEY_TAC, null)
            parseLearner(raw).getOrThrow()
        }
        r.onSuccess { DataGuard.markReadable(STORE_TAC); return it }
        DataGuard.prefUnreadable(STORE_TAC, runCatching { backup() }.getOrNull(), KEY_TAC, raw, r.exceptionOrNull())
        return MetroTacLearner().also { it.unreadableSource = true }
    }

    /** 区号学习结果的解析（[load] 的纯数据部分）：未保存过为空学习器，内容无法解析为失败 */
    fun parseLearner(raw: String?): Result<MetroTacLearner> = runCatching { MetroTacLearner.fromJson(raw?.let { JSONObject(it) }) }

    /** 保存区号学习结果；来自无法解析的存储（或该存储仍处于写入阻止状态）时跳过，不覆盖原值 */
    fun save(ctx: Context, l: MetroTacLearner) {
        save(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE), l)
    }

    /** [save] 的偏好操作部分；返回是否写入 */
    fun save(prefs: SharedPreferences, l: MetroTacLearner): Boolean {
        if (l.unreadableSource || DataGuard.isBlocked(STORE_TAC)) { DataGuard.skipped(STORE_TAC); return false }
        prefs.edit().putString(KEY_TAC, l.toJson().toString()).apply()
        return true
    }

    private fun fpFile(ctx: Context) = File(ctx.filesDir, "metro_fp.json")

    /**
     * 读取存档全文（调用方持有 [fpLock]）：文件不存在为空对象；内容无法解析时原文件保留、另存副本，
     * 阻止此后写入并返回 null。
     */
    fun readStore(f: File): JSONObject? {
        if (!f.exists()) return JSONObject()
        return runCatching { JSONObject(f.readText()) }
            .onSuccess { DataGuard.markReadable(STORE_FP) }
            .getOrElse { DataGuard.fileUnreadable(STORE_FP, f, it); null }
    }

    /** 记一趟地铁的基站序列，按「行程 + 第几段」分开存，每段只留最近 60 趟 */
    fun appendRide(ctx: Context, key: String, ride: JSONObject) = appendRide(fpFile(ctx), key, ride)

    /**
     * [appendRide] 的文件操作部分：加锁读取、追加、整体替换写入。
     * 存档无法解析（或仍处于写入阻止状态）时不写入，返回失败；原文件不变。
     */
    fun appendRide(f: File, key: String, ride: JSONObject): Result<Unit> = runCatching {
        synchronized(fpLock) {
            val all = readStore(f) ?: throw IllegalStateException("乘车序列存档无法解析，已停止写入")
            if (DataGuard.isBlocked(STORE_FP)) throw IllegalStateException("乘车序列存档处于写入阻止状态")
            putRide(all, key, ride)
            if (!DataGuard.writeAtomic(f, all.toString().toByteArray(Charsets.UTF_8))) throw java.io.IOException("乘车序列存档写入失败")
        }
    }.onFailure { DataGuard.warn("乘车序列未能存档：$key", it) }

    /** 存档内容中追加一趟乘车（[appendRide] 的纯数据部分）：每段只保留最近 [KEEP_RIDES] 趟 */
    fun putRide(all: JSONObject, key: String, ride: JSONObject) {
        val arr = all.optJSONArray(key) ?: JSONArray()
        arr.put(ride)
        while (arr.length() > KEEP_RIDES) arr.remove(0)
        all.put(key, arr)
    }

    /**
     * 存档内容中某一段的乘车序列（[rides] 的纯数据部分）：(乘车日期, 序列)，日期按 [zone] 计。
     * 未标记为地铁或序列为空的记录跳过，不影响其余记录。
     */
    fun storedRides(all: JSONObject, key: String, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): List<Pair<String, List<Pair<Long, Long>>>> {
        val out = ArrayList<Pair<String, List<Pair<Long, Long>>>>()
        val arr = all.optJSONArray(key) ?: return out
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(MetroEta::parse)?.takeIf { it.isNotEmpty() }?.let {
            out += java.time.Instant.ofEpochMilli(it.first().second).atZone(zone).toLocalDate().toString() to it
        }
        return out
    }

    /**
     * E1 用：这一段学到的「基站 → 离下车站还有多少毫秒」。
     * [isMetroTac] 不为空（这趟行程只有一段地铁）时，同时读取每天的行程记录：只取连着地铁地下区号的基站，
     * 同一天以行程记录为准，未打地铁标记的历史记录也可据此使用。
     */
    fun eta(ctx: Context, key: String, isMetroTac: ((Int?) -> Boolean)? = null): Map<Long, Long> =
        runCatching { MetroEta.build(rides(ctx, key, isMetroTac)) }.getOrDefault(emptyMap())

    /**
     * 这一段历次乘车的地下基站序列，供 E1、沿线 HMM 与上车站驶离模型学习。
     * [isMetroTac] 不为空时同时读取行程记录，并按 [MetroEta.mergeRides] 与本机存档合并（同一天以行程记录为准）。
     */
    fun rides(ctx: Context, key: String, isMetroTac: ((Int?) -> Boolean)? = null): List<List<Pair<Long, Long>>> = runCatching {
        val all = synchronized(fpLock) { readStore(fpFile(ctx)) } ?: throw IllegalStateException("乘车序列存档无法解析")
        val stored = storedRides(all, key)
        if (isMetroTac == null) stored.map { it.second }
        else MetroEta.mergeRides(stored, fromTraces(ctx, TripKeys.trip8OfKey(key), isMetroTac))
    }.onFailure { DataGuard.warn("读取乘车序列失败，本段按无历史处理：$key", it) }.getOrDefault(emptyList())

    /**
     * 从 traces/日期_行程.jsonl 里抽出每天这趟地铁的地下基站序列（日期 → 序列；今天的不算，可能还没坐完）；
     * 只回看最近 [TraceStore.LEARN_DAYS] 天。
     */
    fun fromTraces(ctx: Context, trip8: String, isMetroTac: (Int?) -> Boolean): Map<String, List<Pair<Long, Long>>> {
        val today = java.time.LocalDate.now().toString()
        val from = TraceStore.learnFrom()
        val files = File(ctx.filesDir, "traces").listFiles { x -> x.name.endsWith(TripKeys.traceSuffixOf8(trip8)) } ?: return emptyMap()
        val out = HashMap<String, List<Pair<Long, Long>>>()
        for (file in files) {
            val day = file.name.substringBefore('_')
            if (day == today || day < from) continue
            runCatching { MetroEta.traceRide(TraceStore.readLines(ctx, file), isMetroTac) }.getOrNull()?.let { out[day] = it }
        }
        return out
    }

    fun rideCount(ctx: Context): Int = runCatching {
        val all = synchronized(fpLock) { readStore(fpFile(ctx)) } ?: return 0
        all.keys().asSequence().sumOf { all.optJSONArray(it)?.length() ?: 0 }
    }.getOrDefault(0)
}
