package com.busnotice.commute

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 学习数据防护：无法解析时保留原数据、另存副本、阻止覆盖写入；存档整体替换写入、并发读写不交错 */
class DataGuardTest {
    /** 内存里的 SharedPreferences */
    private class FakePrefs : SharedPreferences {
        val map = java.util.concurrent.ConcurrentHashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String, defValue: String?) = map[key] as String? ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = defValue
        override fun getLong(key: String, defValue: Long) = defValue
        override fun getFloat(key: String, defValue: Float) = defValue
        override fun getBoolean(key: String, defValue: Boolean) = defValue
        override fun contains(key: String) = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val puts = mutableMapOf<String, Any?>(); val removes = mutableSetOf<String>()
            override fun putString(key: String, value: String?) = apply { puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { puts[key] = values }
            override fun putInt(key: String, value: Int) = apply { puts[key] = value }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
            override fun remove(key: String) = apply { removes += key }
            override fun clear() = apply { removes += map.keys }
            override fun commit(): Boolean {
                removes.forEach { map.remove(it) }
                puts.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private val dir: File = Files.createTempDirectory("dataguard").toFile()
    private val fp = File(dir, "metro_fp.json")

    @After fun cleanUp() {
        listOf(MetroCells.STORE_TAC, MetroCells.STORE_FP, "test/store").forEach { DataGuard.markReadable(it) }
        dir.deleteRecursively()
    }

    private fun ride(i: Int): JSONObject = JSONObject().put("start", i.toLong()).put("mt", true)
        .put("seq", JSONArray().put(JSONArray().put(1000L + i).put(i.toLong()).put(i.toLong())))

    private fun backups(f: File) = dir.listFiles { x -> x.name.startsWith(f.name + DataGuard.CORRUPT_SUFFIX) }.orEmpty().toList()

    // ---------------- 整体替换写入

    @Test fun atomicWriteReplacesWholeFileAndLeavesNoTemp() {
        fp.writeText("old")
        assertTrue(DataGuard.writeAtomic(fp, "new content".toByteArray()))
        assertEquals("new content", fp.readText())
        assertFalse(File(dir, fp.name + ".tmp").exists())
    }

    @Test fun failedAtomicWriteKeepsOriginal() {
        // 目标是非空目录：替换失败，原内容不变，临时文件删除
        val target = File(dir, "target").apply { mkdirs() }
        File(target, "keep").writeText("keep")
        assertFalse(DataGuard.writeAtomic(target, "x".toByteArray()))
        assertEquals("keep", File(target, "keep").readText())
        assertFalse(File(dir, "target.tmp").exists())
    }

    @Test fun staleTempFileFromInterruptedWriteIsHarmless() {
        MetroCells.appendRide(fp, "a:1", ride(1)).getOrThrow()
        File(dir, fp.name + ".tmp").writeText("{\"a:1\":[")   // 上次写入中断留下的半截临时文件
        MetroCells.appendRide(fp, "a:1", ride(2)).getOrThrow()
        assertEquals(2, JSONObject(fp.readText()).getJSONArray("a:1").length())
    }

    @Test fun appendKeepsLastRidesPerKey() {
        repeat(MetroCells.KEEP_RIDES + 5) { MetroCells.appendRide(fp, "a:1", ride(it)).getOrThrow() }
        val arr = JSONObject(fp.readText()).getJSONArray("a:1")
        assertEquals(MetroCells.KEEP_RIDES, arr.length())
        assertEquals(5L, arr.getJSONObject(0).getLong("start"))
    }

    // ---------------- 并发

    @Test fun concurrentAppendsAreSerializedAndReadersNeverSeePartialFile() {
        val keys = 8; val per = 20
        val pool = Executors.newFixedThreadPool(keys + 2)
        val start = CountDownLatch(1)
        val badReads = AtomicInteger()
        val done = AtomicInteger()
        repeat(keys) { k ->
            pool.execute {
                start.await()
                repeat(per) { i -> MetroCells.appendRide(fp, "t$k:1", ride(i)).getOrThrow() }
                done.incrementAndGet()
            }
        }
        repeat(2) {
            pool.execute {
                start.await()
                while (done.get() < keys) {
                    // 不加锁直接读文件：整体替换写入保证任何时刻读到的都是完整内容
                    if (fp.exists() && runCatching { JSONObject(fp.readText()) }.isFailure) badReads.incrementAndGet()
                }
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(0, badReads.get())
        val all = JSONObject(fp.readText())
        repeat(keys) { k -> assertEquals(per, all.getJSONArray("t$k:1").length()) }
    }

    // ---------------- 无法解析的存档

    @Test fun corruptStoreIsKeptBackedUpAndNotOverwritten() {
        val broken = "{\"a:1\":[{\"start\":1,\"mt\":true,\"seq\":[[1,1,1]]}"   // 截断的 JSON
        fp.writeText(broken)
        val r = MetroCells.appendRide(fp, "a:1", ride(2))
        assertTrue(r.isFailure)
        assertEquals(broken, fp.readText())                               // 原文件不变
        assertTrue(DataGuard.isBlocked(MetroCells.STORE_FP))
        val b = backups(fp)
        assertEquals(1, b.size)
        assertEquals(broken, b[0].readText())                             // 副本内容一致
        // 再次失败不重复另存，也不写入
        assertTrue(MetroCells.appendRide(fp, "a:1", ride(3)).isFailure)
        assertEquals(1, backups(fp).size)
        assertEquals(broken, fp.readText())
        // 读取侧按无历史处理（与此前一致）
        assertNull(MetroCells.readStore(fp))
    }

    @Test fun emptyFileIsTreatedAsUnreadableNotAsEmptyStore() {
        fp.writeText("")
        assertTrue(MetroCells.appendRide(fp, "a:1", ride(1)).isFailure)
        assertEquals(0L, fp.length())
        assertEquals(1, backups(fp).size)
    }

    @Test fun repairedStoreIsWritableAgain() {
        fp.writeText("not json")
        assertTrue(MetroCells.appendRide(fp, "a:1", ride(1)).isFailure)
        fp.writeText("{}")   // 内容恢复可读（例如从副本修复）
        assertTrue(MetroCells.appendRide(fp, "a:1", ride(2)).isSuccess)
        assertFalse(DataGuard.isBlocked(MetroCells.STORE_FP))
        assertEquals(1, JSONObject(fp.readText()).getJSONArray("a:1").length())
        assertEquals(1, backups(fp).size)                                // 副本保留
    }

    @Test fun backupFileNamesDoNotCollide() {
        fp.writeText("first")
        val a = DataGuard.backupFile(fp, 0L)!!
        fp.writeText("second")
        val b = DataGuard.backupFile(fp, 0L)!!                           // 同一时刻、内容不同
        assertTrue(a.name != b.name)
        assertEquals("first", a.readText()); assertEquals("second", b.readText())
        assertEquals(a, DataGuard.backupFile(File(dir, fp.name).apply { writeText("first") }, 0L))
    }

    // ---------------- 区号学习结果（偏好）

    @Test fun corruptLearnerIsKeptAndNeverSavedOver() {
        val prefs = FakePrefs(); val backup = FakePrefs()
        val broken = "{\"v\":2,\"ride\":{\"123\":5}"
        prefs.map["tac"] = broken
        val l = MetroCells.load({ prefs }, { backup })
        assertTrue(l.unreadableSource)
        assertFalse(l.hasLearned())
        assertTrue(DataGuard.isBlocked(MetroCells.STORE_TAC))
        assertEquals(listOf(broken), backup.map.values.toList())
        assertTrue(backup.map.keys.single().startsWith("tac" + DataGuard.CORRUPT_SUFFIX))
        // 学习器照常使用，但不写回
        repeat(10) { l.sampleRide(CellSnap(it * 20_000L, 9, null, null, null)) }
        assertNotNull(l.endRide())
        assertFalse(MetroCells.save(prefs, l))
        assertEquals(broken, prefs.map["tac"])
        // 再次读取失败不重复另存
        MetroCells.load({ prefs }, { backup })
        assertEquals(1, backup.map.size)
    }

    @Test fun readableLearnerRoundTripsAndLiftsBlock() {
        val prefs = FakePrefs(); val backup = FakePrefs()
        prefs.map["tac"] = "garbage"
        MetroCells.load({ prefs }, { backup })
        prefs.map["tac"] = "{\"v\":2,\"ride\":{\"123\":5},\"surface\":{\"7\":1}}"
        val l = MetroCells.load({ prefs }, { backup })
        assertFalse(l.unreadableSource)
        assertFalse(DataGuard.isBlocked(MetroCells.STORE_TAC))
        assertTrue(l.isMetroTac(123))
        assertTrue(MetroCells.save(prefs, l))
        assertEquals(5, JSONObject(prefs.map["tac"] as String).getJSONObject("ride").getInt("123"))
    }

    @Test fun missingLearnerIsEmptyAndWritable() {
        val prefs = FakePrefs(); val backup = FakePrefs()
        val l = MetroCells.load({ prefs }, { backup })
        assertFalse(l.unreadableSource)
        assertTrue(MetroCells.save(prefs, l))
        assertTrue(backup.map.isEmpty())
    }

    @Test fun parseLearnerMatchesPreviousSemantics() {
        assertTrue(MetroCells.parseLearner(null).isSuccess)
        assertTrue(MetroCells.parseLearner("{}").isSuccess)
        assertTrue(MetroCells.parseLearner("").isFailure)
        assertTrue(MetroCells.parseLearner("[1]").isFailure)
        assertTrue(MetroCells.parseLearner("{\"v\":1,\"ride\":{\"5\":3},\"surface\":{\"5\":9}}").getOrThrow().migrated)
    }

    // ---------------- 通用偏好项副本

    @Test fun prefBackupIsDeduplicatedAndUnique() {
        val b = FakePrefs()
        val k1 = DataGuard.backupPref(b, "k", "x", 0L)
        assertEquals(k1, DataGuard.backupPref(b, "k", "x", 0L))
        val k2 = DataGuard.backupPref(b, "k", "y", 0L)
        assertTrue(k1 != k2)
        assertEquals(2, b.map.size)
    }

    @Test fun prefUnreadableBlocksUntilReadable() {
        val b = FakePrefs()
        DataGuard.prefUnreadable("test/store", b, "k", "raw", IllegalStateException("x"))
        assertTrue(DataGuard.isBlocked("test/store"))
        DataGuard.markReadable("test/store")
        assertFalse(DataGuard.isBlocked("test/store"))
        assertEquals("raw", b.map.values.single())
    }

    @Test fun tokenListCheck() {
        assertTrue(DataGuard.allTokensParsed("", ',', 0))
        assertTrue(DataGuard.allTokensParsed(null, ',', 0))
        assertTrue(DataGuard.allTokensParsed("1,2,3", ',', 3))
        assertFalse(DataGuard.allTokensParsed("1,x,3", ',', 2))
    }

    @Test fun walkSamplesParseFailureIsReported() {
        assertTrue(WalkLearn.parseSamples(null).getOrThrow().isEmpty())
        assertTrue(WalkLearn.parseSamples("[]").getOrThrow().isEmpty())
        assertTrue(WalkLearn.parseSamples("[1]").isFailure)
        assertTrue(WalkLearn.parseSamples("[{\"day\":1").isFailure)
    }

    @Test fun placeSnapshotParseFailureIsReported() {
        assertTrue(Places.decodeSnapshotChecked(null).getOrThrow().isEmpty())
        assertTrue(Places.decodeSnapshotChecked("{\"HOME\":").isFailure)
        assertTrue(Places.decodeSnapshot("{\"HOME\":").isEmpty())          // 读取侧行为不变
    }

    @Test fun guardDeletesNothingButItsOwnTempFiles() {
        val main = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val guard = File(main, "com/busnotice/commute/DataGuard.kt").readText()
        assertArrayEquals(arrayOf("tmp.delete()", "tmp.delete()"),
            Regex("""\w+\.delete\(\)""").findAll(guard).map { it.value }.toList().toTypedArray())
        assertFalse(guard.contains("edit().remove(") || guard.contains(".clear()"))
    }
}
