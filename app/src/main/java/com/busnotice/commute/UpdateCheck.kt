package com.busnotice.commute

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 检查更新的判定逻辑，不依赖 Android，便于单元测试。
 *
 * 依次尝试多个来源，任一来源给出确定结果（有新版本或已是最新版）即停止；全部来源失败时返回 [Result.Failed]，
 * 并列出每个来源的失败原因。只有响应被成功解析并完成比较，才可能得出「已是最新版」。
 *
 * 来源：
 * - [Source.GITHUB_API]：GitHub REST API，正式版取 /releases/latest，测试版渠道取最近 10 个 Release；
 * - [Source.GITHUB_PAGE]：github.com 发布页的 Atom 订阅（releases.atom），不经过 api.github.com，也不受其匿名限流影响；
 *   安装包地址按发布产物的固定命名推出；
 * - [Source.JSDELIVR]：jsDelivr CDN 上的 dist 分支，含 stable.json / beta.json 与安装包，由发版流程写入，附 SHA-256。
 */
object UpdateCheck {

    enum class Source(val label: String, val shortLabel: String) {
        GITHUB_API("GitHub API", "GitHub"),
        GITHUB_PAGE("发布页", "发布页"),
        JSDELIVR("jsDelivr", "jsDelivr"),
    }

    /** 更新来源设置 */
    enum class Mode(val key: String, val title: String, val summary: String, val sources: List<Source>) {
        AUTO("auto", "自动", "GitHub，失败时依次改用发布页与 jsDelivr",
            listOf(Source.GITHUB_API, Source.GITHUB_PAGE, Source.JSDELIVR)),
        GITHUB("github", "仅 GitHub", "仅使用 GitHub API 与发布页", listOf(Source.GITHUB_API, Source.GITHUB_PAGE)),
        JSDELIVR("jsdelivr", "仅 jsDelivr", "仅使用 jsDelivr 镜像，适用于无法访问 GitHub 的网络", listOf(Source.JSDELIVR));

        companion object {
            fun of(key: String?): Mode = entries.firstOrNull { it.key == key } ?: AUTO
        }
    }

    /** 一次 HTTP 响应；[location] 为重定向目标（未跟随重定向时） */
    data class Response(val code: Int, val body: String, val location: String? = null)

    /** 网络访问抽象：GET 指定地址，不自动跟随重定向；连接失败时抛出异常 */
    fun interface Http {
        @Throws(IOException::class)
        fun get(url: String): Response
    }

    /** 可供下载的版本 */
    data class Release(
        val name: String,
        val version: SemVer,
        val prerelease: Boolean,
        val apkUrl: String,
        val sha256: String?,
        val notes: String,
        val source: Source,
        /** 安装包字节数（来源提供时）；下载响应未给出长度时用于计算进度 */
        val size: Long? = null,
    )

    /** 单个来源的尝试记录；[detail] 为界面显示的结论（如「返回 404」「连接超时」） */
    data class Attempt(
        val source: Source,
        val ok: Boolean,
        val detail: String,
        val httpCode: Int? = null,
        val bytes: Int? = null,
        val head: String? = null,
        val error: String? = null,
        val ms: Long = 0,
    )

    sealed interface Result {
        val attempts: List<Attempt>

        /** 有比当前更新的版本 */
        data class Available(val release: Release, override val attempts: List<Attempt>) : Result

        /** 已是最新版：[latest] 为该来源给出的最新版本号 */
        data class UpToDate(val latest: String, val source: Source, override val attempts: List<Attempt>) : Result

        /** 所有来源都未能给出结果 */
        data class Failed(override val attempts: List<Attempt>) : Result
    }

    /** 单个来源的解析结论：拿到最新版本，或失败原因 */
    private sealed interface Outcome {
        data class Got(val release: Release?) : Outcome
        data class Fail(val detail: String) : Outcome
    }

    fun apiUrl(repo: String, includePrerelease: Boolean) =
        "https://api.github.com/repos/$repo/releases" + if (includePrerelease) "?per_page=10" else "/latest"

    fun atomUrl(repo: String) = "https://github.com/$repo/releases.atom"

    fun releasesPage(repo: String) = "https://github.com/$repo/releases"

    /** 单个版本的发布页 */
    fun releaseTagPage(repo: String, name: String) = "https://github.com/$repo/releases/tag/v$name"

    /** 版本说明保留的最大长度（字符） */
    const val NOTES_MAX = 8000

    /** 版本说明中的一个板块：标题（可为空）与条目 */
    data class NoteSection(val title: String, val items: List<String>)

    private val MD_LINK = Regex("""\[([^\]]+)]\([^)]*\)""")

    /** 去除行内 Markdown 标记：链接只保留文字，去掉加粗与行内代码标记 */
    private fun plain(s: String) = MD_LINK.replace(s, "$1").replace("**", "").replace("`", "").trim()

    /**
     * 将 Release 说明（Markdown）整理为板块列表：`#` 开头的行为板块标题，`-`、`*` 开头的行为条目，
     * 其余非空行按条目处理；没有条目的板块不保留。
     */
    fun parseNotes(body: String): List<NoteSection> {
        val out = mutableListOf<NoteSection>()
        var title = ""
        var items = mutableListOf<String>()
        fun flush() { if (items.isNotEmpty()) out += NoteSection(title, items); items = mutableListOf() }
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("#") -> { flush(); title = plain(line.trimStart('#')) }
                line.startsWith("- ") || line.startsWith("* ") -> plain(line.substring(2)).takeIf { it.isNotEmpty() }?.let { items += it }
                else -> plain(line).takeIf { it.isNotEmpty() }?.let { items += it }
            }
        }
        flush()
        return out
    }

    fun repoPage(repo: String) = "https://github.com/$repo"

    fun mirrorBase(repo: String) = "https://cdn.jsdelivr.net/gh/$repo@dist"

    fun mirrorJsonUrl(repo: String, includePrerelease: Boolean) =
        mirrorBase(repo) + if (includePrerelease) "/beta.json" else "/stable.json"

    /** 发布产物的固定命名（见 .github/workflows/build.yml 的 Rename outputs 步骤） */
    fun releaseApkUrl(repo: String, name: String) =
        "https://github.com/$repo/releases/download/v$name/CommuteCapsule-$name.apk"

    /**
     * 依次尝试 [sources]，返回第一个确定结果；全部失败时返回 [Result.Failed]。
     * [currentName] 为当前安装的版本号；[skipName] 为「跳过此版」记录的版本号（[force] 为 true 时忽略）。
     */
    fun run(
        http: Http,
        repo: String,
        sources: List<Source>,
        includePrerelease: Boolean,
        currentName: String,
        skipName: String? = null,
        force: Boolean = true,
        clock: () -> Long = System::currentTimeMillis,
    ): Result {
        val current = SemVer.parse(currentName)
        val attempts = mutableListOf<Attempt>()
        for (s in sources) {
            val url = when (s) {
                Source.GITHUB_API -> apiUrl(repo, includePrerelease)
                Source.GITHUB_PAGE -> atomUrl(repo)
                Source.JSDELIVR -> mirrorJsonUrl(repo, includePrerelease)
            }
            val t0 = clock()
            val resp = try {
                http.get(url)
            } catch (e: Exception) {
                attempts += Attempt(s, false, describe(e), error = e.javaClass.simpleName + (e.message?.let { ": " + it.take(120) } ?: ""),
                    ms = clock() - t0)
                continue
            }
            val ms = clock() - t0
            val head = resp.body.take(80).replace(Regex("\\s+"), " ")
            val outcome = if (resp.code != 200) Outcome.Fail(describeCode(resp)) else parse(s, resp.body, repo, includePrerelease)
            when (outcome) {
                is Outcome.Fail -> attempts += Attempt(s, false, outcome.detail, resp.code, resp.body.length, head, ms = ms)
                is Outcome.Got -> {
                    val r = outcome.release
                    if (r == null) {
                        attempts += Attempt(s, false, "没有可用的版本", resp.code, resp.body.length, head, ms = ms)
                        continue
                    }
                    val newer = current == null || r.version > current
                    attempts += Attempt(s, true, "最新 v${r.name}", resp.code, resp.body.length, head, ms = ms)
                    return if (newer && (force || r.name != skipName)) Result.Available(r, attempts.toList())
                    else Result.UpToDate(r.name, s, attempts.toList())
                }
            }
        }
        return Result.Failed(attempts.toList())
    }

    private fun parse(s: Source, body: String, repo: String, includePrerelease: Boolean): Outcome {
        if (body.isBlank()) return Outcome.Fail("内容为空")
        return try {
            when (s) {
                Source.GITHUB_API -> parseApi(body, includePrerelease)
                Source.GITHUB_PAGE -> parseAtom(body, repo, includePrerelease)
                Source.JSDELIVR -> parseMirror(body, repo)
            }
        } catch (e: Exception) {
            Outcome.Fail("内容无法解析")
        }
    }

    private fun parseApi(body: String, includePrerelease: Boolean): Outcome {
        val t = body.trimStart()
        if (includePrerelease) {
            if (!t.startsWith("[")) return Outcome.Fail("内容无法解析")
            val list = JSONArray(t)
            var best: Release? = null
            var withoutApk = 0
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val r = parseApiRelease(o)
                if (r == null) { if (SemVer.parse(o.optString("tag_name")) != null && !o.optBoolean("draft")) withoutApk++; continue }
                if (best == null || r.version > best.version) best = r
            }
            return if (best == null && withoutApk > 0) Outcome.Fail("没有安装包") else Outcome.Got(best)
        }
        if (!t.startsWith("{")) return Outcome.Fail("内容无法解析")
        val o = JSONObject(t)
        if (SemVer.parse(o.optString("tag_name")) == null) return Outcome.Fail("内容无法解析")
        val r = parseApiRelease(o) ?: return Outcome.Fail("没有安装包")
        return Outcome.Got(r.takeIf { !it.prerelease })
    }

    /** 解析单个 Release：跳过草稿、标签不是语义化版本或没有 APK 附件的 */
    fun parseApiRelease(r: JSONObject): Release? {
        if (r.optBoolean("draft", false)) return null
        val tag = r.optString("tag_name")
        val v = SemVer.parse(tag) ?: return null
        val assets = r.optJSONArray("assets") ?: return null
        for (j in 0 until assets.length()) {
            val a = assets.optJSONObject(j) ?: continue
            if (!a.optString("name").endsWith(".apk")) continue
            val url = a.optString("browser_download_url").takeIf { it.isNotEmpty() } ?: continue
            val sha = a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
            val pre = r.optBoolean("prerelease", false) || v.isPrerelease
            val size = a.optLong("size", 0L).takeIf { it > 0L }
            return Release(tag.trim().removePrefix("v"), v, pre, url, sha, r.optString("body").take(NOTES_MAX), Source.GITHUB_API, size)
        }
        return null
    }

    private val ATOM_TAG = Regex("""/releases/tag/(v[0-9A-Za-z.+-]+)""")

    /** 发布页 Atom 订阅：从各条目链接中取标签，按语义化版本取最高者；带后缀的标签视为测试版 */
    private fun parseAtom(body: String, repo: String, includePrerelease: Boolean): Outcome {
        if (!body.contains("<feed")) return Outcome.Fail("内容无法解析")
        var best: SemVer? = null
        var bestTag = ""
        for (m in ATOM_TAG.findAll(body)) {
            val tag = m.groupValues[1]
            val v = SemVer.parse(tag) ?: continue
            if (v.isPrerelease && !includePrerelease) continue
            if (best == null || v > best) { best = v; bestTag = tag }
        }
        val v = best ?: return Outcome.Got(null)
        val name = bestTag.removePrefix("v")
        return Outcome.Got(Release(name, v, v.isPrerelease, releaseApkUrl(repo, name), null, "", Source.GITHUB_PAGE))
    }

    /** jsDelivr 镜像的版本文件：{"version", "versionCode", "apk", "sha256", "notes"}，apk 为相对 dist 分支根目录的路径 */
    private fun parseMirror(body: String, repo: String): Outcome {
        val t = body.trimStart()
        if (!t.startsWith("{")) return Outcome.Fail("内容无法解析")
        val o = JSONObject(t)
        val name = o.optString("version")
        val v = SemVer.parse(name) ?: return Outcome.Fail("内容无法解析")
        val apk = o.optString("apk").takeIf { it.isNotEmpty() } ?: return Outcome.Fail("没有安装包")
        val sha = o.optString("sha256").takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) } ?: return Outcome.Fail("缺少校验值")
        val url = if (apk.startsWith("https://")) apk else mirrorBase(repo) + "/" + apk.removePrefix("/")
        return Outcome.Got(Release(name.removePrefix("v"), v, v.isPrerelease, url, sha.lowercase(), o.optString("notes").take(NOTES_MAX), Source.JSDELIVR))
    }

    private fun describe(e: Exception): String = when (e) {
        is SocketTimeoutException -> "连接超时"
        is UnknownHostException -> "无法解析域名"
        is javax.net.ssl.SSLException -> "安全连接失败"
        is java.net.ConnectException -> "无法连接"
        else -> "网络错误"
    }

    private fun describeCode(r: Response): String = when {
        r.code == 403 && r.body.contains("rate limit", ignoreCase = true) -> "请求过于频繁（403）"
        r.code == 429 -> "请求过于频繁（429）"
        r.code in 300..399 -> "被重定向（${r.code}）"
        else -> "返回 ${r.code}"
    }
}
