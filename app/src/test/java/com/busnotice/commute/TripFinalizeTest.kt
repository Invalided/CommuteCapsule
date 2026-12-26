package com.busnotice.commute

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 行程收尾补写（虚构数据） */
class TripFinalizeTest {
    /** 2030-01-02 00:00 UTC */
    private val day = 1_893_542_400_000L
    private fun at(h: Int, m: Int, s: Int = 0) = day + ((h * 60L + m) * 60 + s) * 1000

    private fun ev(t: Long, e: String, vararg kv: Pair<String, Any?>): String =
        JSONObject().put("e", e).apply { kv.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }.put("t", t).put("k", "ev").toString()

    private fun loc(t: Long) = JSONObject().put("lat", 10.0).put("lng", 20.0).put("acc", 15).put("p", "gps").put("t", t).put("k", "loc").toString()

    /** 中途被系统终止后自动重启，末段记录阶段再次被终止，此后没有任何记录 */
    private fun killedInTail(): List<String> = listOf(
        ev(at(7, 40), "start", "trip" to "示例"),
        ev(at(7, 50), "depart", "at" to at(7, 49), "by" to "walk"),
        ev(at(8, 0), "boarded", "leg" to 0, "manual" to false, "src" to "gps"),
        ev(at(8, 20), "start", "trip" to "示例"),
        ev(at(8, 22), "boarded", "leg" to 1, "manual" to false, "src" to null),
        ev(at(8, 45), "tail_start", "by" to "ride_loc"),
        loc(at(8, 50)),
        loc(at(8, 58, 30)),
    )

    @Test fun killedInTailIsFinalizedFromRecord() {
        val out = TripFinalize.backfill(killedInTail())
        assertEquals(listOf("trip_stats", "stop"), out.map { it.getString("e") })
        out.forEach {
            assertEquals(at(8, 58, 30), it.getLong("t"))
            assertEquals(TripFinalize.FINALIZED_BY_RECOVERY, it.getString("finalizedBy"))
        }
        assertEquals((at(8, 58, 30) - at(8, 20)) / 1000, out[0].getLong("durS"))
        assertEquals(2, out[0].getInt("locFix"))
    }

    @Test fun finishedOrAlreadyFinalizedRecordIsLeftUntouched() {
        val finished = killedInTail() + listOf(ev(at(9, 0), "finish", "leg" to 1), ev(at(9, 0), "stop"))
        assertTrue(TripFinalize.backfill(finished).isEmpty())
        val once = TripFinalize.backfill(killedInTail()).map { it.toString() }
        assertTrue(TripFinalize.backfill(killedInTail() + once).isEmpty())
        val withStats = killedInTail() + ev(at(9, 0), "trip_stats", "durS" to 1)
        assertEquals(listOf("stop"), TripFinalize.backfill(withStats).map { it.getString("e") })
    }
}
