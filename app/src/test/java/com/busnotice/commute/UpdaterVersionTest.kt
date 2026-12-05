package com.busnotice.commute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 检查更新：语义化版本解析与比较（来源解析与判定见 UpdateCheckTest） */
class UpdaterVersionTest {
    private fun v(s: String) = SemVer.parse(s)!!

    @Test fun parsesTagsAndVersionNames() {
        assertEquals(SemVer(1, 2, 3), v("v1.2.3"))
        assertEquals(SemVer(1, 2, 3), v("1.2.3"))
        assertEquals(SemVer(0, 5, 0, listOf("beta", "1")), v("v0.5.0-beta.1"))
        assertEquals(SemVer(0, 5, 0, listOf("rc", "2")), v("0.5.0-rc.2+build.7"))
        assertEquals("0.5.0-alpha.1", v("v0.5.0-alpha.1").toString())
        assertTrue(v("0.5.0-alpha.1").isPrerelease)
        assertFalse(v("0.5.0").isPrerelease)
    }

    @Test fun rejectsMalformedVersions() {
        for (s in listOf("", "1.2", "1.2.3.4", "v1.2.x", "01.2.3", "1.2.3-", "1.2.3-beta..1", "latest", "99999999999.0.0")) {
            assertNull(s, SemVer.parse(s))
        }
    }

    @Test fun prereleaseOrderFollowsSemVer() {
        val ordered = listOf(
            "0.4.9", "0.5.0-alpha", "0.5.0-alpha.1", "0.5.0-alpha.2", "0.5.0-alpha.10", "0.5.0-alpha.beta",
            "0.5.0-beta", "0.5.0-beta.2", "0.5.0-beta.11", "0.5.0-rc.1", "0.5.0", "0.5.1-alpha.1", "0.5.1", "0.10.0", "1.0.0",
        ).map(::v)
        for (i in ordered.indices) for (j in ordered.indices) {
            val expected = i.compareTo(j).coerceIn(-1, 1)
            assertEquals("${ordered[i]} vs ${ordered[j]}", expected, ordered[i].compareTo(ordered[j]).coerceIn(-1, 1))
        }
    }

    @Test fun buildMetadataIsIgnored() {
        assertEquals(0, v("1.0.0+a").compareTo(v("1.0.0+b")))
        assertEquals(0, v("1.0.0-rc.1+a").compareTo(v("1.0.0-rc.1")))
    }

    @Test fun versionCodeNeverDecreasesAlongSemVerOrder() {
        val ordered = listOf("0.4.1", "0.5.0-alpha.1", "0.5.0-beta.1", "0.5.0", "0.5.1-rc.1", "0.5.1", "1.0.0").map(::v)
        ordered.zipWithNext { a, b -> assertTrue("$a -> $b", b.code >= a.code) }
    }
}
