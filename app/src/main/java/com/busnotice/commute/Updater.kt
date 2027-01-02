package com.busnotice.commute

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 检查更新与下载安装（仓库由 CI 注入，本地构建不检查）。判定逻辑见 [UpdateCheck]。
 *
 * - 默认只看正式版；开启「接收测试版更新」后同时考虑预发布版本，按语义化版本取最高者；
 * - 来源按「更新来源」设置依次尝试，全部失败时如实显示失败原因，不显示「已是最新版」；
 * - 每次检查的各来源结果写入本机诊断记录（至多 300 行），不上传；
 * - 下载后先核对 SHA-256（来源提供时），再核对包名、版本号与签名证书，任一不符即删除安装包并停止安装。
 */
object Updater {
    private const val CHECK_GAP = 15 * 60_000L
    private const val PREFS = "updater"
    private const val KEY_PRERELEASE = "prerelease"
    private const val KEY_SKIP_NAME = "skip_name"
    private const val KEY_MODE = "mode"
    private const val KEY_LAST = "last"
    private const val KEY_RESULT = "result_json"
    private const val LOG_FILE = "update-check.log"
    private const val LOG_MAX_LINES = 300

    val repo: String get() = BuildConfig.UPDATE_REPO

    /** 待提示的新版本：非空时由 UpdateDialog 弹出 */
    val pending = mutableStateOf<UpdateCheck.Release?>(null)

    /** 正在检查 */
    val checking = mutableStateOf(false)

    /** 最近一次检查结果（含时间），界面据此显示状态；进程重启后从本机恢复 */
    val last = mutableStateOf<Saved?>(null)

    private val lock = Mutex()

    /** 保存的检查结果：kind = available / latest / failed */
    data class Saved(val at: Long, val kind: String, val name: String?, val source: String?, val attempts: List<String>)

    fun includePrerelease(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PRERELEASE, false)

    /** 切换后清除节流时间，下一次检查立即按新设置进行 */
    fun setIncludePrerelease(ctx: Context, on: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_PRERELEASE, on).remove(KEY_LAST).apply()

    fun mode(ctx: Context): UpdateCheck.Mode = UpdateCheck.Mode.of(prefs(ctx).getString(KEY_MODE, null))

    fun setMode(ctx: Context, m: UpdateCheck.Mode) = prefs(ctx).edit().putString(KEY_MODE, m.key).remove(KEY_LAST).apply()

    fun currentName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    fun currentBuild(ctx: Context): Long {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }

    /** 读取保存的上次检查结果 */
    fun restore(ctx: Context): Saved? {
        last.value?.let { return it }
        val s = prefs(ctx).getString(KEY_RESULT, null) ?: return null
        return runCatching {
            val o = JSONObject(s)
            val a = o.optJSONArray("attempts") ?: JSONArray()
            Saved(o.getLong("at"), o.getString("kind"), o.optString("name").ifEmpty { null },
                o.optString("source").ifEmpty { null }, List(a.length()) { a.getString(it) })
        }.getOrNull()?.also { last.value = it }
    }

    /**
     * 检查更新。force=false（打开 App、回到前台时）15 分钟内只查一次，失败时不打扰；
     * force=true（「检查更新」按钮）立即检查并忽略「跳过此版」。有新版本时写入 [pending]。
     * 本地构建（未配置仓库）返回 null。
     */
    suspend fun check(ctx: Context, force: Boolean = false): UpdateCheck.Result? = withContext(Dispatchers.IO) {
        if (repo.isBlank()) return@withContext null
        val sp = prefs(ctx)
        val now = System.currentTimeMillis()
        if (!force && now - sp.getLong(KEY_LAST, 0) < CHECK_GAP) return@withContext null
        if (!lock.tryLock()) return@withContext null
        checking.value = true
        try {
            sp.edit().putLong(KEY_LAST, now).apply()
            val r = UpdateCheck.run(
                http = RealHttp(currentName(ctx)), repo = repo, sources = mode(ctx).sources,
                includePrerelease = includePrerelease(ctx), currentName = currentName(ctx),
                skipName = sp.getString(KEY_SKIP_NAME, null), force = force,
            )
            save(ctx, now, r)
            log(ctx, now, force, r)
            if (r is UpdateCheck.Result.Available) pending.value = r.release
            r
        } finally {
            checking.value = false
            lock.unlock()
        }
    }

    private fun save(ctx: Context, at: Long, r: UpdateCheck.Result) {
        val saved = when (r) {
            is UpdateCheck.Result.Available -> Saved(at, "available", r.release.name, r.release.source.shortLabel, emptyList())
            is UpdateCheck.Result.UpToDate -> Saved(at, "latest", r.latest, r.source.shortLabel, emptyList())
            is UpdateCheck.Result.Failed -> Saved(at, "failed", null, null, r.attempts.map { "${it.source.label}：${it.detail}" })
        }
        last.value = saved
        val o = JSONObject().put("at", saved.at).put("kind", saved.kind).put("name", saved.name ?: "")
            .put("source", saved.source ?: "").put("attempts", JSONArray(saved.attempts))
        prefs(ctx).edit().putString(KEY_RESULT, o.toString()).apply()
    }

    /** 诊断记录：每个来源一行，含 HTTP 状态码、响应长度、开头内容、异常类型与耗时 */
    @Synchronized
    private fun log(ctx: Context, at: Long, force: Boolean, r: UpdateCheck.Result) {
        runCatching {
            val f = File(ctx.filesDir, LOG_FILE)
            val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(at))
            val outcome = when (r) {
                is UpdateCheck.Result.Available -> "available v${r.release.name} via ${r.release.source.name}"
                is UpdateCheck.Result.UpToDate -> "latest v${r.latest} via ${r.source.name}"
                is UpdateCheck.Result.Failed -> "failed"
            }
            val lines = mutableListOf("$ts check force=$force pre=${includePrerelease(ctx)} mode=${mode(ctx).key} " +
                "current=${currentName(ctx)} -> $outcome")
            r.attempts.forEach { a ->
                lines += "  ${a.source.name} ok=${a.ok} code=${a.httpCode ?: "-"} bytes=${a.bytes ?: "-"} ms=${a.ms} " +
                    "detail=${a.detail}" + (a.error?.let { " error=$it" } ?: "") + (a.head?.let { " head=$it" } ?: "")
            }
            val old = if (f.exists()) f.readLines() else emptyList()
            f.writeText((old + lines).takeLast(LOG_MAX_LINES).joinToString("\n", postfix = "\n"))
        }
    }

    /** 导出诊断记录：版本与系统信息 + 更新检查记录，由用户通过系统分享自行发送 */
    fun shareDiagnostics(ctx: Context): Boolean = runCatching {
        val out = File(ctx.cacheDir, "export").apply { mkdirs() }
        val f = File(out, "commute-diagnostics-${java.time.LocalDate.now()}.txt")
        val log = File(ctx.filesDir, LOG_FILE).takeIf { it.exists() }?.readText() ?: "（暂无更新检查记录）\n"
        f.writeText(buildString {
            appendLine("通勤胶囊 v${currentName(ctx)} (versionCode ${currentBuild(ctx)})")
            appendLine("构建 ${BuildConfig.GIT_SHA} · ${BuildConfig.BUILD_DATE} · 仓库 ${repo.ifBlank { "未配置" }}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("接收测试版：${includePrerelease(ctx)} · 更新来源：${mode(ctx).key}")
            appendLine()
            appendLine("== 更新检查记录 ==")
            append(log)
        })
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        ctx.startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "导出诊断记录")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /** 「跳过此版」：按版本名记录，测试版与同号正式版分别记录 */
    fun skip(ctx: Context, r: UpdateCheck.Release) = prefs(ctx).edit().putString(KEY_SKIP_NAME, r.name).apply()

    /** 下载结果：成功给出文件，失败给出原因 */
    sealed interface Download {
        data class Ok(val file: File) : Download
        data class Fail(val reason: String) : Download
    }

    /**
     * 下载 APK 并校验。onProgress 给出已下载字节数与总字节数；总长未知时为 -1（界面显示不定进度）。
     * 总长取响应的 Content-Length，分块传输未给出时改用来源列表中的文件大小。
     */
    suspend fun download(ctx: Context, r: UpdateCheck.Release, onProgress: (Long, Long) -> Unit): Download = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val f = File(dir, "CommuteCapsule-${r.name}.apk")
        val ok = runCatching {
            // 手动跟随重定向（GitHub 附件跳转到对象存储），至多 5 次
            fun open(u: String) = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", userAgent(currentName(ctx)))
            }
            var url = r.apkUrl
            var c = open(url)
            var hops = 0
            while (c.responseCode in 300..399 && hops < 5) {
                url = URL(URL(url), c.getHeaderField("Location")).toString()
                c.disconnect(); c = open(url); hops++
            }
            if (c.responseCode != 200) { c.disconnect(); return@runCatching false }
            val total = c.contentLengthLong.takeIf { it > 0 } ?: r.size ?: -1L
            onProgress(0L, total)
            var lastReport = 0L
            val md = MessageDigest.getInstance("SHA-256")
            c.inputStream.use { inp ->
                f.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val k = inp.read(buf); if (k < 0) break
                        out.write(buf, 0, k); md.update(buf, 0, k); done += k
                        // 约每 100 毫秒回报一次，避免频繁刷新界面
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 100) { lastReport = now; onProgress(done, total) }
                    }
                }
            }
            onProgress(f.length(), total)
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (r.sha256 != null && !sha.equals(r.sha256, ignoreCase = true)) { f.delete(); return@withContext Download.Fail("安装包校验值不符，已删除") }
            true
        }.getOrDefault(false)
        if (!ok) { f.delete(); return@withContext Download.Fail("下载失败，请稍后重试") }
        verifyPackage(ctx, f)?.let { f.delete(); return@withContext Download.Fail(it) }
        Download.Ok(f)
    }

    /** 核对安装包：包名一致、版本号更高、签名证书与当前安装的一致；不符时返回原因 */
    private fun verifyPackage(ctx: Context, f: File): String? {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val pkg = pm.getPackageArchiveInfo(f.path, flags) ?: return "安装包无法读取，已删除"
        if (pkg.packageName != ctx.packageName) return "安装包与当前应用不符，已删除"
        if (pkg.longVersionCode <= currentBuild(ctx)) return "安装包版本不高于当前版本，已删除"
        val mine = pm.getPackageInfo(ctx.packageName, flags).signingInfo?.apkContentsSigners?.map { certHash(it.toByteArray()) }?.toSet()
        val theirs = pkg.signingInfo?.apkContentsSigners?.map { certHash(it.toByteArray()) }?.toSet()
        if (mine.isNullOrEmpty() || theirs.isNullOrEmpty() || mine != theirs) return "安装包签名与当前版本不一致，已删除"
        return null
    }

    /** 拉起系统安装器；没有「安装未知应用」权限时先跳去设置，返回 false */
    fun install(ctx: Context, f: File): Boolean {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    private fun certHash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun userAgent(ver: String) = "CommuteCapsule/$ver (Android ${Build.VERSION.RELEASE})"

    /** HttpURLConnection 实现：不跟随重定向，读取至多 1 MB 响应，错误响应同样读取正文 */
    private class RealHttp(private val ver: String) : UpdateCheck.Http {
        override fun get(url: String): UpdateCheck.Response {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8000; c.readTimeout = 8000; c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", userAgent(ver))
                if (url.startsWith("https://api.github.com/")) c.setRequestProperty("Accept", "application/vnd.github+json")
                val code = c.responseCode
                val stream = if (code >= 400) c.errorStream else c.inputStream
                val body = stream?.use { s ->
                    val buf = java.io.ByteArrayOutputStream()
                    val b = ByteArray(16 * 1024)
                    while (buf.size() < 1_048_576) { val k = s.read(b); if (k < 0) break; buf.write(b, 0, k) }
                    buf.toString(Charsets.UTF_8.name())
                } ?: ""
                return UpdateCheck.Response(code, body, c.getHeaderField("Location"))
            } finally {
                c.disconnect()
            }
        }
    }
}
