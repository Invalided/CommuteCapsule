package com.busnotice.commute

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * 学习数据的读写防护。
 *
 * - 已保存的学习数据无法解析时：原数据保留不动，另存一份带时间戳的副本，记录错误，并在本进程内阻止
 *   对该数据的覆盖写入（读取方照常按无数据处理）；之后再次读取成功即自动解除。任何情况下都不删除已保存的数据。
 * - 文件形式的学习数据一律先写同目录临时文件并同步落盘，再整体替换（[writeAtomic]）。
 * - SharedPreferences 形式的学习数据：单次提交由系统保证整体替换；读取—修改—写入由各存储对象加锁串行执行。
 *
 * 本文件只依赖 JVM 与 android.content.SharedPreferences 接口。
 */
object DataGuard {
    const val TAG = "DataGuard"

    /** 损坏副本的名称后缀：文件为「原文件名.corrupt-时间戳」，偏好项为「原键名.corrupt-时间戳」 */
    const val CORRUPT_SUFFIX = ".corrupt-"

    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** 当前被阻止写入的存储：存储名 → 原因 */
    private val blocked = ConcurrentHashMap<String, String>()

    /** 发现无法解析的学习数据时的附加通知（诊断记录用）；为空时只写系统日志 */
    @Volatile var onCorrupt: ((store: String, detail: String) -> Unit)? = null

    /** 偏好项损坏副本所在的偏好文件名（与原偏好文件分开，不参与系统备份） */
    fun backupPrefsName(prefs: String): String = prefs + "_corrupt"

    fun stamp(now: Long, zone: ZoneId = ZoneId.systemDefault()): String = STAMP.format(Instant.ofEpochMilli(now).atZone(zone))

    /** 该存储当前是否禁止写入（此前读取到无法解析的内容） */
    fun isBlocked(store: String): Boolean = blocked.containsKey(store)

    fun blockedStores(): Map<String, String> = HashMap(blocked)

    /** 读取成功：解除该存储的写入阻止 */
    fun markReadable(store: String) {
        if (blocked.remove(store) != null) warn("存储恢复可读，解除写入阻止：$store", null)
    }

    /**
     * 文件内容无法解析：原文件保留不动，在同目录另存「原文件名.corrupt-时间戳」（已有内容相同的副本时不重复保存），
     * 记录错误并阻止此后对 [store] 的覆盖写入。返回副本文件；复制失败时为 null（原文件仍保留、写入仍被阻止）。
     */
    fun fileUnreadable(store: String, f: File, err: Throwable?, now: Long = System.currentTimeMillis()): File? {
        val copy = runCatching { backupFile(f, now) }.getOrNull()
        block(store, "文件无法解析：${f.name}，副本：${copy?.name ?: "未能保存"}", err)
        return copy
    }

    /** 另存文件副本（纯操作，供 [fileUnreadable] 与测试使用）；已有内容相同的副本时直接返回该副本 */
    fun backupFile(f: File, now: Long): File? {
        if (!f.exists()) return null
        val bytes = f.readBytes()
        val dir = f.parentFile ?: return null
        val prefix = f.name + CORRUPT_SUFFIX
        dir.listFiles { x -> x.name.startsWith(prefix) && x.length() == bytes.size.toLong() }.orEmpty()
            .firstOrNull { it.readBytes().contentEquals(bytes) }?.let { return it }
        val base = prefix + stamp(now)
        var target = File(dir, base)
        var i = 1
        while (target.exists()) target = File(dir, "$base-${i++}")
        return if (writeAtomic(target, bytes)) target else null
    }

    /**
     * 偏好项内容无法解析：原值保留不动，在 [backup]（[backupPrefsName]）中另存「原键名.corrupt-时间戳」
     * （已有相同内容的副本时不重复保存），记录错误并阻止此后对 [store] 的覆盖写入。返回副本键名。
     */
    fun prefUnreadable(store: String, backup: SharedPreferences?, key: String, raw: String?, err: Throwable?,
                       now: Long = System.currentTimeMillis()): String? {
        val copy = if (backup == null || raw == null) null else runCatching { backupPref(backup, key, raw, now) }.getOrNull()
        block(store, "偏好项无法解析：$key，副本：${copy ?: "未能保存"}", err)
        return copy
    }

    /** 另存偏好项副本（纯操作）；已有相同内容的副本时返回该副本的键名 */
    fun backupPref(backup: SharedPreferences, key: String, raw: String, now: Long): String? {
        val prefix = key + CORRUPT_SUFFIX
        backup.all.entries.firstOrNull { (k, v) -> k.startsWith(prefix) && v == raw }?.let { return it.key }
        val base = prefix + stamp(now)
        var k = base
        var i = 1
        while (backup.getString(k, null) != null) k = "$base-${i++}"
        return if (backup.edit().putString(k, raw).commit()) k else null
    }

    /**
     * 偏好项读取结果的统一处理：[ok] 为 true 时解除写入阻止并返回 true；否则原值保留、另存副本（[backupPrefsName]），
     * 阻止此后写入并返回 false。存储名为「偏好文件名/键名」。
     */
    fun checkPref(ctx: Context, prefs: String, key: String, raw: String?, ok: Boolean, err: Throwable? = null): Boolean {
        val store = "$prefs/$key"
        if (ok) { markReadable(store); return true }
        val backup = runCatching { ctx.getSharedPreferences(backupPrefsName(prefs), Context.MODE_PRIVATE) }.getOrNull()
        prefUnreadable(store, backup, key, raw, err)
        return false
    }

    /** 以 [sep] 分隔的列表中，每个非空条目都已解析（共 [parsed] 条）时为 true */
    fun allTokensParsed(raw: String?, sep: Char, parsed: Int): Boolean =
        (raw ?: "").split(sep).count { it.isNotBlank() } == parsed

    /** 先写同目录临时文件并同步落盘，再整体替换 [f]；失败时 [f] 不变、临时文件删除 */
    fun writeAtomic(f: File, bytes: ByteArray): Boolean {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        return runCatching {
            FileOutputStream(tmp).use { it.write(bytes); it.flush(); it.fd.sync() }
            tmp.renameTo(f) || run { tmp.delete(); false }
        }.getOrElse { tmp.delete(); false }
    }

    /** 写入被阻止时调用：记录一次跳过（不抛出） */
    fun skipped(store: String) = warn("学习数据此前读取失败，已跳过本次写入以免覆盖原数据：$store（${blocked[store] ?: ""}）", null)

    private fun block(store: String, detail: String, err: Throwable?) {
        val first = blocked.put(store, detail) == null
        if (first) {
            error("$store：$detail；已停止写入", err)
            runCatching { onCorrupt?.invoke(store, detail) }
        }
    }

    /** 系统日志；在没有 Android 运行时的环境（单元测试）中静默 */
    fun warn(msg: String, err: Throwable?) {
        runCatching { if (err != null) android.util.Log.w(TAG, msg, err) else android.util.Log.w(TAG, msg) }
    }

    private fun error(msg: String, err: Throwable?) {
        runCatching { if (err != null) android.util.Log.e(TAG, msg, err) else android.util.Log.e(TAG, msg) }
    }
}
