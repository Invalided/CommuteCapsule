package com.busnotice.commute

import com.busnotice.commute.UpdateCheck.Response
import com.busnotice.commute.UpdateCheck.Result
import com.busnotice.commute.UpdateCheck.Source
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 检查更新的来源解析与判定。重点覆盖失败分支：任何未能成功解析的响应都不得判为「已是最新版」。
 */
class UpdateCheckTest {
    private val repo = "owner/app"
    private val all = UpdateCheck.Mode.AUTO.sources
    private val sha = "a".repeat(64)

    private fun release(tag: String, prerelease: Boolean = tag.contains('-'), draft: Boolean = false, apk: Boolean = true) =
        JSONObject()
            .put("tag_name", tag)
            .put("prerelease", prerelease)
            .put("draft", draft)
            .put("body", "notes $tag")
            .put("assets", JSONArray().apply {
                put(JSONObject().put("name", "CommuteCapsule-${tag.removePrefix("v")}-mapping.txt")
                    .put("browser_download_url", "https://example.invalid/$tag/mapping.txt"))
                if (apk) put(JSONObject().put("name", "CommuteCapsule-${tag.removePrefix("v")}.apk")
                    .put("browser_download_url", "https://example.invalid/$tag/app.apk")
                    .put("digest", "sha256:$sha"))
            })

    private fun atom(vararg tags: String) = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><feed xmlns="http://www.w3.org/2005/Atom">""")
        tags.forEach { append("""<entry><link rel="alternate" type="text/html" href="https://github.com/$repo/releases/tag/$it"/></entry>""") }
        append("</feed>")
    }

    private fun mirror(version: String, withSha: Boolean = true) = JSONObject()
        .put("version", version).put("versionCode", 1)
        .put("apk", "apk/CommuteCapsule-$version.apk")
        .apply { if (withSha) put("sha256", sha) }
        .toString()

    /** 按地址返回预设响应；值为异常时抛出 */
    private fun http(routes: Map<String, Any>) = UpdateCheck.Http { url ->
        when (val v = routes.entries.firstOrNull { url.startsWith(it.key) }?.value) {
            is Response -> v
            is Exception -> throw v
            null -> throw UnknownHostException(url)
            else -> error("bad route")
        }
    }

    private val api = "https://api.github.com/"
    private val page = "https://github.com/"
    private val cdn = "https://cdn.jsdelivr.net/"

    private fun run(routes: Map<String, Any>, current: String, pre: Boolean = false, sources: List<Source> = all) =
        UpdateCheck.run(http(routes), repo, sources, pre, current)

    // ---- 失败分支：不得判为已是最新版 ----

    @Test fun htmlPageWith200IsFailureNotUpToDate() {
        val html = Response(200, "<!DOCTYPE html><html><body>Portal login</body></html>")
        val r = run(mapOf(api to html, page to html, cdn to html), "0.5.0-beta.2")
        assertTrue(r is Result.Failed)
        assertEquals(listOf("内容无法解析", "内容无法解析", "内容无法解析"), r.attempts.map { it.detail })
    }

    @Test fun httpErrorsAreReportedPerSource() {
        val r = run(mapOf(
            api to Response(403, """{"message":"API rate limit exceeded"}"""),
            page to Response(404, "Not Found"),
            cdn to SocketTimeoutException("timeout"),
        ), "0.5.0")
        assertTrue(r is Result.Failed)
        assertEquals(listOf("请求过于频繁（403）", "返回 404", "连接超时"), r.attempts.map { it.detail })
        assertEquals(listOf(403, 404, null), r.attempts.map { it.httpCode })
    }

    @Test fun emptyBodyAndUnknownHostAreFailures() {
        val r = run(mapOf(api to Response(200, ""), page to UnknownHostException("github.com"), cdn to Response(429, "")), "0.5.0")
        assertTrue(r is Result.Failed)
        assertEquals(listOf("内容为空", "无法解析域名", "请求过于频繁（429）"), r.attempts.map { it.detail })
    }

    @Test fun redirectIsNotFollowedSilently() {
        val r = run(mapOf(api to Response(302, "", "https://login.example/"), page to Response(301, ""), cdn to Response(307, "")), "0.5.0")
        assertTrue(r is Result.Failed)
        assertEquals("被重定向（302）", r.attempts[0].detail)
    }

    @Test fun releaseWithoutApkIsFailure() {
        val r = run(mapOf(api to Response(200, release("v0.5.1", apk = false).toString())), "0.5.0", sources = listOf(Source.GITHUB_API))
        assertTrue(r is Result.Failed)
        assertEquals("没有安装包", r.attempts.single().detail)
    }

    @Test fun mirrorWithoutChecksumIsRejected() {
        val r = run(mapOf(cdn to Response(200, mirror("0.5.1", withSha = false))), "0.5.0", sources = listOf(Source.JSDELIVR))
        assertTrue(r is Result.Failed)
        assertEquals("缺少校验值", r.attempts.single().detail)
    }

    @Test fun malformedJsonIsFailure() {
        val r = run(mapOf(api to Response(200, """{"tag_name": "v0.5.1", "assets": [""")), "0.5.0", sources = listOf(Source.GITHUB_API))
        assertTrue(r is Result.Failed)
        assertEquals("内容无法解析", r.attempts.single().detail)
    }

    // ---- 正常分支与回退 ----

    @Test fun upToDateOnlyAfterSuccessfulParse() {
        val r = run(mapOf(api to Response(200, release("v0.5.0").toString())), "0.5.0")
        assertTrue(r is Result.UpToDate)
        r as Result.UpToDate
        assertEquals("0.5.0", r.latest)
        assertEquals(Source.GITHUB_API, r.source)
    }

    @Test fun fallsBackToReleasePageWhenApiFails() {
        val r = run(mapOf(api to Response(404, "{}"), page to Response(200, atom("v0.5.1-beta.1", "v0.5.0", "v0.4.0"))), "0.4.0")
        assertTrue(r is Result.Available)
        r as Result.Available
        assertEquals("0.5.0", r.release.name)
        assertEquals("https://github.com/$repo/releases/download/v0.5.0/CommuteCapsule-0.5.0.apk", r.release.apkUrl)
        assertNull(r.release.sha256)
        assertEquals(listOf(false, true), r.attempts.map { it.ok })
    }

    @Test fun fallsBackToMirrorWhenGithubUnreachable() {
        val r = run(mapOf(
            api to SocketTimeoutException(), page to SocketTimeoutException(),
            cdn to Response(200, mirror("0.5.1-beta.2")),
        ), "0.5.1-beta.1", pre = true)
        assertTrue(r is Result.Available)
        r as Result.Available
        assertEquals(Source.JSDELIVR, r.release.source)
        assertEquals("https://cdn.jsdelivr.net/gh/$repo@dist/apk/CommuteCapsule-0.5.1-beta.2.apk", r.release.apkUrl)
        assertEquals(sha, r.release.sha256)
    }

    @Test fun mirrorChannelFileFollowsSetting() {
        assertTrue(UpdateCheck.mirrorJsonUrl(repo, false).endsWith("@dist/stable.json"))
        assertTrue(UpdateCheck.mirrorJsonUrl(repo, true).endsWith("@dist/beta.json"))
        assertTrue(UpdateCheck.apiUrl(repo, false).endsWith("/releases/latest"))
        assertTrue(UpdateCheck.apiUrl(repo, true).endsWith("/releases?per_page=10"))
    }

    @Test fun apiAssetDigestIsRead() {
        val r = UpdateCheck.parseApiRelease(release("v0.5.0"))!!
        assertEquals(sha, r.sha256)
        assertNull(UpdateCheck.parseApiRelease(release("v0.5.0", draft = true)))
        assertNull(UpdateCheck.parseApiRelease(release("nightly")))
    }

    @Test fun stableChannelIgnoresPrereleaseOnAtomAndApi() {
        val r = run(mapOf(page to Response(200, atom("v0.6.0-beta.1", "v0.5.0"))), "0.5.0", sources = listOf(Source.GITHUB_PAGE))
        assertTrue(r is Result.UpToDate)
        val list = JSONArray().put(release("v0.6.0-alpha.1", draft = true)).put(release("v0.5.1-beta.1")).put(release("v0.5.0"))
        val b = run(mapOf(api to Response(200, list.toString())), "0.5.0", pre = true, sources = listOf(Source.GITHUB_API))
        assertEquals("0.5.1-beta.1", (b as Result.Available).release.name)
    }

    @Test fun skippedVersionIsUpToDateUnlessForced() {
        val routes = mapOf(api to Response(200, release("v0.5.1").toString()))
        val auto = UpdateCheck.run(http(routes), repo, all, false, "0.5.0", skipName = "0.5.1", force = false)
        assertTrue(auto is Result.UpToDate)
        val forced = UpdateCheck.run(http(routes), repo, all, false, "0.5.0", skipName = "0.5.1", force = true)
        assertTrue(forced is Result.Available)
    }

    /**
     * 发版关卡：以实际发布过的版本序列为准，每个已发布版本都必须能检测到之后发布的最高版本，
     * 测试版渠道与正式版渠道分别检查。新增版本时在列表末尾追加。
     */
    @Test fun everyPublishedVersionSeesTheNewestRelease() {
        val published = listOf("0.4.0", "0.5.0-beta.2", "0.5.0", "0.5.1-beta.1", "0.5.1-beta.2", "0.5.1")
        for (n in 1 until published.size) {
            val released = published.take(n + 1)
            val list = JSONArray().apply { released.reversed().forEach { put(release("v$it")) } }
            val stableNewest = released.last { !it.contains('-') }
            val betaNewest = released.maxBy { SemVer.parse(it)!! }
            for (installed in released.dropLast(1)) {
                val b = run(mapOf(api to Response(200, list.toString())), installed, pre = true, sources = listOf(Source.GITHUB_API))
                assertTrue("测试版渠道 $installed 应检测到 $betaNewest", b is Result.Available && b.release.name == betaNewest)
                val feed = Response(200, atom(*released.reversed().map { "v$it" }.toTypedArray()))
                val p = run(mapOf(page to feed), installed, pre = true, sources = listOf(Source.GITHUB_PAGE))
                assertTrue("发布页 $installed 应检测到 $betaNewest", p is Result.Available && p.release.name == betaNewest)
                val s = run(mapOf(api to Response(200, release("v$stableNewest").toString())), installed, sources = listOf(Source.GITHUB_API))
                val expectNewer = SemVer.parse(stableNewest)!! > SemVer.parse(installed)!!
                assertTrue("正式版渠道 $installed 对 $stableNewest", if (expectNewer) s is Result.Available else s is Result.UpToDate)
            }
        }
    }

    @Test
    fun releaseNotesAreGroupedBySection() {
        val body = "\n### 稳定性\n- 修复 **应用无响应**\n- 写入 `bus_budget` 记录\n\n### 关于页\n* 新增[关于](https://example.com)页\n说明行\n### 空板块\n"
        val s = UpdateCheck.parseNotes(body)
        assertEquals(2, s.size)
        assertEquals("稳定性", s[0].title)
        assertEquals(listOf("修复 应用无响应", "写入 bus_budget 记录"), s[0].items)
        assertEquals(listOf("新增关于页", "说明行"), s[1].items)
        assertTrue(UpdateCheck.parseNotes("").isEmpty())
    }
}
