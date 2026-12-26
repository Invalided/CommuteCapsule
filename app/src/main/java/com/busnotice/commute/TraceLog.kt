package com.busnotice.commute

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellIdentityNr
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.sqrt

/**
 * 行程记录（只存手机本地，不上传）：为以后做「轨迹匹配 / 地下停站计数 / 基站序列匹配」攒真实数据。
 * 大部分只记录；加速度窗口另外留最近几分钟在内存里，给下地铁判断当佐证（AccMotion）。
 *
 * 每趟行程一个文件 traces/日期_行程.jsonl，每行一条：
 *  loc   定位点：lat lng acc provider spd
 *  cell  服务基站变化：type id tac pci dbm（只在换了基站时记）
 *  acc   加速度：每 2 秒一条，线性加速度幅值的均值 m 和标准差 sd（看列车启停），
 *        三轴均值 ax ay az、重力向量均值 gx gy gz（离线投影到水平面看加减速），ts = 按传感器时间戳算的窗口结束时刻
 *  env   磁场 + 气压：每 2 秒一条。mm/msd = 磁场幅值均值/标准差（μT，列车牵引电机启停时会大幅波动），
 *        p = 气压均值（hPa，下扶梯约 −0.1 hPa/米、进出隧道有压力波）；手机没有对应传感器就不写那一项
 *  step  计步芯片累计步数：n（开机以来累计）、ts（传感器时间），每 5 秒至多一条
 *  wifi  Wi-Fi 连接状态：on（是否连接）、bh（BSSID 加盐哈希，无权限读取时为 null）、rssi（信号强度，dBm）；
 *        只在连接状态或 BSSID 变化时记一条，不记 SSID、BSSID 明文
 *  ev    状态：上车、换段、判断下车、提醒、离开出发地（depart）、行程统计（trip_stats）、手动结束等
 * 记录不按天数过期。当天落盘时每行单独加密（格式见 [RecordFormat]，读写经由 [TraceStore]）；
 * 此前日期的文件在后台整理为压缩块（[TraceStore.compactAll]），读取与导出时透明还原为原始各行，导出为明文。
 */
object TraceLog {
    private const val CELL_EVERY_MS = 5_000L   // 地铁站间约 2 分钟，5 秒一查才不漏掉站台那一下的基站切换
    /** 离开出发地前的低功耗待命：基站与 Wi-Fi 查询间隔 */
    private const val CELL_STANDBY_MS = 15_000L

    private var writer: OutputStreamWriter? = null
    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private var sm: SensorManager? = null
    private var lastCell = ""
    private var app: Context? = null
    /** 正在写入的记录文件在 [TripFinalize] 中的登记值；正常关闭时据此清除登记 */
    private var openMark: String? = null

    // 2 秒窗口内的加速度统计（时间按传感器事件时间戳，批量上报时也不会挤成一个窗口）
    private var n = 0; private var sum = 0.0; private var sumSq = 0.0; private var winStart = 0L; private var lastT = 0L
    private var sx = 0.0; private var sy = 0.0; private var sz = 0.0
    private var gn = 0; private var gx = 0.0; private var gy = 0.0; private var gz = 0.0
    // 磁场 / 气压 2 秒窗口（只记录，暂不参与判断）
    private var mn = 0; private var msum = 0.0; private var msq = 0.0; private var pn = 0; private var psum = 0.0; private var envStart = 0L
    private const val LATENCY_US = 10_000_000   // 允许传感器攒 10 秒再报：息屏 doze 时数据也能到
    /** 低功耗待命时加速度与重力的批量上报延迟：60 秒（计步不受影响，仍按 [LATENCY_US]） */
    private const val STANDBY_LATENCY_US = 60_000_000
    private var accS: Sensor? = null
    private var gravS: Sensor? = null
    private var magS: Sensor? = null
    private var baroS: Sensor? = null

    /** 是否处于低功耗待命（离开出发地前）：加速度批量上报、暂停磁场与气压、基站与 Wi-Fi 查询放慢 */
    @Volatile var standby = false; private set
    private const val STEP_EVERY_MS = 5_000L   // 累计步数最短记录间隔

    // 最近约 15 分钟的窗口，给下车判断用
    private val recent = ArrayDeque<AccMotion.Win>()
    /** 最近 5 分钟的磁场波动（时刻, msd）：列车牵引电机一开，磁场会持续大幅抖动 */
    private val magRing = ArrayDeque<Pair<Long, Double>>()

    /**
     * [since] 之后第一次出现「列车在跑」的磁场特征（思路同大阪大学 StationSense：牵引电机工作时车厢磁场持续大幅抖动）：
     * 90 秒窗口里至少 8 个样本、跨度 ≥45 秒，且 ≥40% 的样本 msd ≥ 8 μT，返回窗口开头。
     * 按时间而不按样本数：熄屏后系统会把传感器节流到每分钟几条（实测），按 2 秒一条算会永远凑不够。
     */
    fun magTrainAt(since: Long): Long? {
        val xs = synchronized(magRing) { magRing.filter { it.first >= since } }
        for (i in xs.indices) {
            val end = xs[i].first + 90_000L
            val w = xs.subList(i, xs.size).takeWhile { it.first < end }
            if (w.size >= 8 && w.last().first - w.first().first >= 45_000L && w.count { it.second >= 8.0 } * 10 >= w.size * 4) return xs[i].first
        }
        return null
    }

    // 停站试验（只记录不参与判断）：磁场活跃后安静 ≥25 秒 → 记一条 mag_stop，之后和基站判的 metro_stop 对照
    private var magMoving = false
    private var magLastAct = 0L
    private fun magStopTick(t: Long, sd: Double) {
        if (sd >= 8.0) { magLastAct = t; magMoving = true }
        else if (magMoving && t - magLastAct >= 25_000L) { magMoving = false; event("mag_stop", "quietFrom" to magLastAct) }
    }
    private const val RECENT_MAX = 900   // 约 30 分钟：等车上车与换乘步行学习需回看下车以来的全部窗口

    fun recentWindows(): List<AccMotion.Win> = synchronized(recent) { recent.toList() }

    // 公交上车影子判定的输入（只读取已采集的数据，不新增传感器、不提高采样率）：
    // 约 30 分钟的加速度汇总行（含重力均值）、磁场汇总行、累计步数与定位
    private const val SHADOW_ROWS = 900
    private const val SHADOW_STEPS = 600
    private const val SHADOW_FIXES = 400
    private val shadowAcc = ArrayDeque<com.busnotice.commute.engine.BusBoardShadow.Acc>()
    private val shadowMag = ArrayDeque<com.busnotice.commute.engine.BusBoardShadow.Mag>()
    private val shadowSteps = ArrayDeque<com.busnotice.commute.engine.BusBoardShadow.Step>()
    private val shadowFixes = ArrayDeque<com.busnotice.commute.engine.BusBoardShadow.Fix>()

    private fun <T> ArrayDeque<T>.push(x: T, max: Int) = synchronized(this) { addLast(x); while (size > max) removeFirst() }

    /** 影子判定所需样本的快照 */
    fun shadowInput(): com.busnotice.commute.engine.BusBoardShadow.Input = com.busnotice.commute.engine.BusBoardShadow.Input(
        synchronized(shadowAcc) { shadowAcc.toList() }, synchronized(shadowSteps) { shadowSteps.toList() },
        synchronized(shadowMag) { shadowMag.toList() }, synchronized(shadowFixes) { shadowFixes.toList() },
    )

    private fun clearShadow() {
        synchronized(shadowAcc) { shadowAcc.clear() }; synchronized(shadowMag) { shadowMag.clear() }
        synchronized(shadowSteps) { shadowSteps.clear() }; synchronized(shadowFixes) { shadowFixes.clear() }
    }

    // 服务基站切换的时刻（最近 30 个）：坐地铁时列车在动 → 基站每一两分钟换一次；人不动 → 长时间不换。
    // 只在行程记录开着时更新（5 秒查一次）。
    private val cellChanges = ArrayDeque<Long>()
    @Volatile var cellSince = 0L; private set     // 当前服务基站从什么时候开始一直没换（记录开始时 = 开始时刻）

    @Synchronized private fun noteCellChange(t: Long) {
        cellChanges.addLast(t); while (cellChanges.size > 30) cellChanges.removeFirst()
        cellSince = t
    }

    /** t 之后第一次换基站的时刻；没有返回 null */
    @Synchronized fun cellChangeAfter(t: Long): Long? = cellChanges.firstOrNull { it > t }

    /** 基站已经多久没换了（毫秒）；记录没开返回 null */
    fun cellStillMs(now: Long): Long? = if (writer == null || cellSince == 0L) null else now - cellSince

    private fun dir(ctx: Context) = TraceStore.dir(ctx)

    /** 每次查基站（5 秒一次，不管变没变）都回调一次，给地铁进出站 / 基站学习用；在记录线程上调用 */
    @Volatile var onCell: ((CellSnap) -> Unit)? = null

    /** 每写一条累计步数回调一次（传感器时间、累计步数），给离开出发地识别用；在记录线程上调用 */
    @Volatile var onStep: ((Long, Long) -> Unit)? = null

    /**
     * Wi-Fi 连接状态（只在内存中传递）：[bssidHash]、[ssidHash] 为加盐哈希；[ssid] 为明文，仅供本机比对出发地 Wi-Fi，
     * 不写入行程记录。
     */
    data class WifiSnap(val t: Long, val on: Boolean, val bssidHash: String?, val ssidHash: String?, val ssid: String?, val rssi: Int?)

    /** Wi-Fi 连接状态变化时回调；在记录线程上调用 */
    @Volatile var onWifi: ((WifiSnap) -> Unit)? = null
    private var lastWifiKey: String? = null

    @Synchronized
    fun start(ctx: Context, tripId: String, tripName: String) {
        stop()
        val c = ctx.applicationContext; app = c
        TraceStore.compactLater(c)
        val f = File(dir(c), "${LocalDate.now()}_${tripId.take(8)}.jsonl")
        TraceStore.beginAppend(c, f)
        writer = OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8)
        openMark = runCatching { TripFinalize.markOpen(c, f.name) }.getOrNull()
        val t = HandlerThread("trace").apply { start() }; thread = t
        h = Handler(t.looper)
        lastCell = ""; lastWifiKey = null; standby = false
        clearShadow()
        write("ev", JSONObject().put("e", "start").put("trip", tripName))
        synchronized(this) { cellChanges.clear() }; cellSince = System.currentTimeMillis()
        h?.post(cellPoll)
        sm = c.getSystemService(SensorManager::class.java)
        // 优先用唤醒型传感器：息屏后也会按批量延迟把数据送上来（不另外持有唤醒锁）
        fun pick(type: Int) = sm?.getDefaultSensor(type, true) ?: sm?.getDefaultSensor(type)
        val s = pick(Sensor.TYPE_LINEAR_ACCELERATION) ?: pick(Sensor.TYPE_ACCELEROMETER)
        val g = pick(Sensor.TYPE_GRAVITY)
        accS = s; gravS = g
        resetWin(); synchronized(recent) { recent.clear() }
        if (s != null) sm?.registerListener(accel, s, SensorManager.SENSOR_DELAY_NORMAL, LATENCY_US, h)
        if (g != null) sm?.registerListener(accel, g, SensorManager.SENSOR_DELAY_NORMAL, LATENCY_US, h)
        val mag = pick(Sensor.TYPE_MAGNETIC_FIELD)
        val baro = pick(Sensor.TYPE_PRESSURE)
        magS = mag; baroS = baro
        resetEnv()
        if (mag != null) sm?.registerListener(env, mag, SensorManager.SENSOR_DELAY_NORMAL, LATENCY_US, h)
        if (baro != null) sm?.registerListener(env, baro, SensorManager.SENSOR_DELAY_NORMAL, LATENCY_US, h)
        // 计步芯片累计步数：低功耗，仅记录，供后续出行方式分类与回放评测使用
        val stepS = if (c.checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) pick(Sensor.TYPE_STEP_COUNTER) else null
        stepLastT = 0L; stepLastN = -1f
        if (stepS != null) sm?.registerListener(stepRec, stepS, SensorManager.SENSOR_DELAY_NORMAL, LATENCY_US, h)
        write("ev", JSONObject().put("e", "sensors").put("mag", mag != null).put("baro", baro != null)
            .put("lin", s?.type == Sensor.TYPE_LINEAR_ACCELERATION).put("step", stepS != null))
    }

    private var stepLastT = 0L
    private var stepLastN = -1f

    /** 累计步数：每 STEP_EVERY_MS 至多记录一条（含开机以来累计值与传感器时间） */
    private val stepRec = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val n = e.values[0]
            val t = evTime(e.timestamp)
            if (stepLastN >= 0f && t - stepLastT < STEP_EVERY_MS) return
            stepLastT = t; stepLastN = n
            write("step", JSONObject().put("n", n.toLong()).put("ts", t))
            shadowSteps.push(com.busnotice.commute.engine.BusBoardShadow.Step(t, n.toLong()), SHADOW_STEPS)
            onStep?.let { cb -> runCatching { cb(t, n.toLong()) } }
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun resetEnv() { mn = 0; msum = 0.0; msq = 0.0; pn = 0; psum = 0.0; envStart = 0L }

    private val env = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val t = evTime(e.timestamp)
            if (envStart == 0L) envStart = t
            if (e.sensor.type == Sensor.TYPE_PRESSURE) { pn++; psum += e.values[0] }
            else {
                val x = e.values[0].toDouble(); val y = e.values[1].toDouble(); val z = e.values[2].toDouble()
                val m = sqrt(x * x + y * y + z * z); mn++; msum += m; msq += m * m
            }
            if (t - envStart >= 2_000 || t < envStart) {
                val o = JSONObject().put("ts", t)
                if (mn > 0) {
                    val mean = msum / mn
                    val sd = sqrt((msq / mn - mean * mean).coerceAtLeast(0.0))
                    o.put("mm", r(mean, 10.0)).put("msd", r(sd, 100.0))
                    synchronized(magRing) { magRing.addLast(t to sd); while (magRing.size > 150) magRing.removeFirst() }
                    shadowMag.push(com.busnotice.commute.engine.BusBoardShadow.Mag(t, sd), SHADOW_ROWS)
                    magStopTick(t, sd)
                }
                if (pn > 0) o.put("p", r(psum / pn, 100.0))
                write("env", o)
                resetEnv()
            }
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    /**
     * 切换低功耗待命。待命时加速度与重力改为 60 秒批量上报（数据不丢，只是延后送达），暂停磁场与气压，
     * 基站与 Wi-Fi 改为 15 秒一查；退出待命即恢复。计步不受影响。
     */
    @Synchronized
    fun setStandby(on: Boolean) {
        if (writer == null || on == standby) return
        standby = on
        val m = sm ?: return
        runCatching { m.unregisterListener(accel) }
        runCatching { m.unregisterListener(env) }
        resetEnv()
        val lat = if (on) STANDBY_LATENCY_US else LATENCY_US
        accS?.let { m.registerListener(accel, it, SensorManager.SENSOR_DELAY_NORMAL, lat, h) }
        gravS?.let { m.registerListener(accel, it, SensorManager.SENSOR_DELAY_NORMAL, lat, h) }
        if (!on) {
            magS?.let { m.registerListener(env, it, SensorManager.SENSOR_DELAY_NORMAL, LATENCY_US, h) }
            baroS?.let { m.registerListener(env, it, SensorManager.SENSOR_DELAY_NORMAL, LATENCY_US, h) }
        }
    }

    @Synchronized
    fun stop() {
        if (writer == null) return
        write("ev", JSONObject().put("e", "stop"))
        runCatching { sm?.unregisterListener(accel) }
        runCatching { sm?.unregisterListener(env) }
        runCatching { sm?.unregisterListener(stepRec) }
        accS = null; gravS = null; magS = null; baroS = null; standby = false
        h?.removeCallbacksAndMessages(null)
        thread?.quitSafely(); thread = null; h = null
        runCatching { writer?.close() }; writer = null
        TraceStore.endAppend()
        val mark = openMark; openMark = null
        if (mark != null) app?.let { c -> runCatching { TripFinalize.markClosed(c, mark) } }
    }

    fun event(name: String, vararg kv: Pair<String, Any?>) {
        if (writer == null) return
        val o = JSONObject().put("e", name)
        kv.forEach { (k, v) -> o.put(k, v ?: JSONObject.NULL) }
        write("ev", o)
    }

    fun loc(l: Location) {
        if (writer == null) return
        write("loc", JSONObject()
            .put("lat", r(l.latitude, 1e6)).put("lng", r(l.longitude, 1e6))
            .put("acc", l.accuracy.toInt()).put("p", l.provider ?: "")
            .put("spd", if (l.hasSpeed()) r(l.speed.toDouble(), 10.0) else JSONObject.NULL)
            .put("ft", l.time))
        shadowFixes.push(com.busnotice.commute.engine.BusBoardShadow.Fix(l.time, l.latitude, l.longitude, l.accuracy.toDouble(),
            l.provider == android.location.LocationManager.GPS_PROVIDER, if (l.hasSpeed()) l.speed.toDouble() else null), SHADOW_FIXES)
    }

    private fun r(v: Double, f: Double) = Math.round(v * f) / f

    @Synchronized
    private fun write(type: String, o: JSONObject) {
        val w = writer ?: return
        val c = app ?: return
        runCatching {
            o.put("t", System.currentTimeMillis()).put("k", type)
            val line = LocalCrypto.encrypt(c, o.toString()) ?: return
            synchronized(TraceStore.lock) { w.write(line); w.write("\n"); w.flush() }
        }
    }

    private fun resetWin() {
        n = 0; sum = 0.0; sumSq = 0.0; winStart = 0L; lastT = 0L
        sx = 0.0; sy = 0.0; sz = 0.0
        gn = 0; gx = 0.0; gy = 0.0; gz = 0.0
    }

    /** 传感器时间戳（开机以来纳秒）换成墙钟毫秒；对不上就用现在 */
    private fun evTime(ts: Long): Long {
        val now = System.currentTimeMillis()
        val t = now - (SystemClock.elapsedRealtimeNanos() - ts) / 1_000_000
        return if (t > now + 5_000 || t < now - 10 * 60_000L) now else t
    }

    /** 收掉当前窗口：写一条 acc，并放进内存里的最近窗口 */
    private fun flush(end: Long) {
        if (n == 0) return
        val mean = sum / n
        val sd = sqrt((sumSq / n - mean * mean).coerceAtLeast(0.0))
        val o = JSONObject().put("m", r(mean, 1000.0)).put("sd", r(sd, 1000.0)).put("n", n)
            .put("ax", r(sx / n, 1000.0)).put("ay", r(sy / n, 1000.0)).put("az", r(sz / n, 1000.0))
            .put("ts", end)
        if (gn > 0) o.put("gx", r(gx / gn, 1000.0)).put("gy", r(gy / gn, 1000.0)).put("gz", r(gz / gn, 1000.0))
        write("acc", o)
        if (gn > 0) shadowAcc.push(com.busnotice.commute.engine.BusBoardShadow.Acc(end, gx / gn, gy / gn, gz / gn, sd), SHADOW_ROWS)
        synchronized(recent) {
            recent.addLast(AccMotion.Win(end, mean, sd))
            while (recent.size > RECENT_MAX) recent.removeFirst()
        }
        resetWin()
    }

    private val accel = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val x = e.values[0].toDouble(); val y = e.values[1].toDouble(); val z = e.values[2].toDouble()
            if (e.sensor.type == Sensor.TYPE_GRAVITY) { gn++; gx += x; gy += y; gz += z; return }
            val linear = e.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION
            var m = sqrt(x * x + y * y + z * z)
            if (!linear) m -= SensorManager.GRAVITY_EARTH
            val t = evTime(e.timestamp)
            // 传感器断档（息屏被挂起）：先把断档前的窗口收掉，别把空白算进一个窗口
            if (n > 0 && t - lastT > 4_000) flush(lastT)
            if (n == 0) winStart = t
            n++; sum += m; sumSq += m * m
            sx += x; sy += y; sz += z
            lastT = t
            if (t - winStart >= 2_000) flush(t)
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private val cellPoll = object : Runnable {
        override fun run() {
            runCatching { readCell() }
            runCatching { readWifi() }
            h?.postDelayed(this, if (standby) CELL_STANDBY_MS else CELL_EVERY_MS)
        }
    }

    /** 读取当前 Wi-Fi 连接；连接状态或 BSSID 变化时记一条 wifi 并回调 [onWifi] */
    @SuppressLint("MissingPermission")
    private fun readWifi() {
        val c = app ?: return
        @Suppress("DEPRECATION")
        val info = c.getSystemService(android.net.wifi.WifiManager::class.java)?.connectionInfo
        @Suppress("DEPRECATION")
        val on = info != null && info.networkId != -1
        val salt = PlaceWifi.salt(c)
        @Suppress("DEPRECATION")
        val bssid = info?.bssid?.takeIf { on && WifiHash.validBssid(it) }
        @Suppress("DEPRECATION")
        val ssid = info?.ssid?.trim('"')?.takeIf { on && it.isNotEmpty() && it != "<unknown ssid>" }
        val bh = bssid?.let { WifiHash.of(salt, it.lowercase()) }
        val key = if (on) "on:${bh ?: "?"}" else "off"
        if (key == lastWifiKey) return
        lastWifiKey = key
        @Suppress("DEPRECATION")
        val rssi = info?.rssi?.takeIf { on && it in -127..0 }
        val o = JSONObject().put("on", on)
        if (on) { o.put("bh", bh ?: JSONObject.NULL); rssi?.let { o.put("rssi", it) } }
        write("wifi", o)
        val snap = WifiSnap(System.currentTimeMillis(), on, bh, ssid?.let { WifiHash.of(salt, "ssid:$it") }, ssid, rssi)
        onWifi?.let { cb -> runCatching { cb(snap) } }
    }

    @SuppressLint("MissingPermission")
    private fun readCell() {
        val c = app ?: return
        val tm = c.getSystemService(TelephonyManager::class.java) ?: return
        val infos: List<CellInfo> = tm.allCellInfo ?: return
        val serving = infos.filter { it.isRegistered }
        if (serving.isEmpty()) return
        val arr = org.json.JSONArray()
        val keys = mutableListOf<String>()
        var nrTac: Int? = null; var nrId: Long? = null; var lteTac: Int? = null; var lteId: Int? = null
        fun okInt(v: Int) = v.takeIf { it in 0 until Int.MAX_VALUE }
        serving.forEach { ci ->
            val o = JSONObject()
            when (ci) {
                is CellInfoNr -> {
                    val id = ci.cellIdentity as CellIdentityNr
                    o.put("type", "nr").put("id", id.nci).put("tac", id.tac).put("pci", id.pci)
                        .put("dbm", ci.cellSignalStrength.dbm)
                    if (nrTac == null) { nrTac = okInt(id.tac); nrId = id.nci.takeIf { it in 0 until Long.MAX_VALUE } }
                }
                is CellInfoLte -> {
                    o.put("type", "lte").put("id", ci.cellIdentity.ci).put("tac", ci.cellIdentity.tac)
                        .put("pci", ci.cellIdentity.pci).put("dbm", ci.cellSignalStrength.dbm)
                    if (lteId == null) { lteId = okInt(ci.cellIdentity.ci); lteTac = okInt(ci.cellIdentity.tac) }
                }
                is CellInfoWcdma -> o.put("type", "wcdma").put("id", ci.cellIdentity.cid).put("tac", ci.cellIdentity.lac)
                    .put("dbm", ci.cellSignalStrength.dbm)
                is CellInfoGsm -> o.put("type", "gsm").put("id", ci.cellIdentity.cid).put("tac", ci.cellIdentity.lac)
                    .put("dbm", ci.cellSignalStrength.dbm)
                else -> o.put("type", ci.javaClass.simpleName)
            }
            arr.put(o); keys += "${o.optString("type")}:${o.opt("id")}:${o.opt("pci")}"
        }
        // 只在服务基站变化时记一条（信号强度变化不算）
        val key = keys.sorted().joinToString("|")
        val changed = key != lastCell
        onCell?.let { cb -> runCatching { cb(CellSnap(System.currentTimeMillis(), nrTac, nrId, lteTac, lteId, recorded = changed)) } }
        if (!changed) return
        val first = lastCell.isEmpty()
        lastCell = key
        if (!first) noteCellChange(System.currentTimeMillis())
        // 顺带记最强的几个邻区（只有 pci + 信号）：以后做「站点基站指纹」时比单个服务基站更稳
        val nb = org.json.JSONArray()
        infos.filter { !it.isRegistered }.mapNotNull { ci ->
            when (ci) {
                is CellInfoNr -> Triple("nr", (ci.cellIdentity as CellIdentityNr).pci, ci.cellSignalStrength.dbm)
                is CellInfoLte -> Triple("lte", ci.cellIdentity.pci, ci.cellSignalStrength.dbm)
                else -> null
            }
        }.filter { it.second in 0..1007 }.sortedByDescending { it.third }.take(4)
            .forEach { (ty, pci, dbm) -> nb.put(JSONObject().put("type", ty).put("pci", pci).put("dbm", dbm)) }
        val o = JSONObject().put("cells", arr)
        if (nb.length() > 0) o.put("nb", nb)
        write("cell", o)
    }

    private fun records(ctx: Context) = dir(ctx).listFiles { f -> f.isFile && !f.name.endsWith(RecordMigration.TMP_SUFFIX) }

    fun dayCount(ctx: Context): Int =
        records(ctx)?.map { it.name.take(10) }?.distinct()?.size ?: 0

    /**
     * 打包所有记录（解密为明文），用系统分享发出去（由用户自己选发到哪）。
     * 打包在后台线程进行；导出进行中再次触发时仅提示，不重复打包。
     */
    fun share(ctx: Context) {
        val app = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        if (!exporting.compareAndSet(false, true)) {
            Toast.makeText(app, "正在导出，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val ok = try { runCatching { export(app) }.getOrDefault(false) } finally { exporting.set(false) }
            if (!ok) main.post { Toast.makeText(app, "导出失败，请稍后再试", Toast.LENGTH_SHORT).show() }
        }.start()
    }

    /** 导出进行中标记：导出期间再次触发时不重复处理 */
    private val exporting = AtomicBoolean(false)

    private fun export(ctx: Context): Boolean {
        val files = records(ctx)?.filter { it.length() > 0 }?.sortedBy { it.name } ?: return false
        if (files.isEmpty()) return false
        val out = File(ctx.cacheDir, "export").apply { mkdirs() }
        // 每次导出使用独立文件名，避免覆盖接收方仍在读取的上一份文件；一小时前的旧导出文件顺带清理
        val cutoff = System.currentTimeMillis() - 3_600_000L
        out.listFiles { f -> f.name.startsWith("commute-traces-") && f.lastModified() < cutoff }?.forEach { it.delete() }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss"))
        val zip = File(out, "commute-traces-$stamp.zip")
        val tmp = File(out, "${zip.name}.tmp")
        ZipOutputStream(FileOutputStream(tmp)).use { z ->
            files.forEach { f ->
                z.putNextEntry(ZipEntry(f.name))
                TraceStore.readLines(ctx, f).forEach { z.write(it.toByteArray(Charsets.UTF_8)); z.write('\n'.code) }
                z.closeEntry()
            }
        }
        // 写完并关闭后再改名，分享的始终是完整文件
        if (!tmp.renameTo(zip)) { tmp.delete(); return false }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", zip)
        ctx.startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "导出行程记录")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
