package com.busnotice.commute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnrTraceTest {

    private val sample = """
----- pid 1234 at 2026-01-01 08:00:00.000 -----
Cmd line: com.example.app

"Signal Catcher" daemon prio=10 tid=2 Runnable
  at java.lang.Object.wait(Native method)

"main" prio=5 tid=1 Blocked
  | group="main" sCount=1 ucsCount=0 flags=1 obj=0x0 self=0x0
  | state=S schedstat=( 0 0 0 ) utm=1 stm=0 core=0 HZ=100
  at com.example.Foo.bar(Foo.kt:10)
  - waiting to lock <0x01> (a com.example.Foo) held by thread 23
  at com.example.Receiver.onReceive(Receiver.kt:5)
  at android.app.ActivityThread.handleReceiver(ActivityThread.java:1)

"worker" prio=5 tid=23 Native
  at java.net.SocketInputStream.read(Native method)
""".trimIndent()

    @Test
    fun extractsOnlyMainThread() {
        val s = AnrTrace.mainStack(sample.lineSequence())
        assertTrue(s.first().startsWith("\"main\""))
        assertTrue(s.any { it.contains("Foo.bar") })
        assertTrue(s.any { it.startsWith("- waiting to lock") })
        assertTrue(s.none { it.contains("SocketInputStream") })
        assertTrue(s.none { it.contains("Object.wait") })
        assertEquals(6, s.size)
    }

    @Test
    fun noMainThreadGivesEmpty() {
        assertTrue(AnrTrace.mainStack(sequenceOf("\"worker\" prio=5", "  at a.b(c)")).isEmpty())
    }

    @Test
    fun capsLength() {
        val lines = sequenceOf("\"main\" prio=5 tid=1 Native") + generateSequence(0) { it + 1 }.take(500).map { "  at a.B.m$it(B.kt:1)" }
        assertEquals(AnrTrace.MAX_LINES, AnrTrace.mainStack(lines).size)
    }
}
