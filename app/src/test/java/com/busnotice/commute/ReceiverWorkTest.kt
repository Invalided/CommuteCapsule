package com.busnotice.commute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReceiverWorkTest {

    @Test
    fun finishOnceRunsActionExactlyOnce() {
        val n = AtomicInteger()
        val f = ReceiverWork.FinishOnce { n.incrementAndGet() }
        assertTrue(f.finish())
        assertFalse(f.finish())
        assertEquals(1, n.get())
        assertTrue(f.isDone)
    }

    @Test
    fun blockedWorkIsFinishedByDeadline() {
        val worker = Executors.newCachedThreadPool()
        val timer = Executors.newSingleThreadScheduledExecutor()
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val calls = AtomicInteger()
        val t0 = System.nanoTime()
        ReceiverWork.dispatch(worker, timer, 200L, { calls.incrementAndGet(); finished.countDown() }) {
            // 模拟不响应取消的阻塞调用（网络请求、锁等待）
            release.await(10, TimeUnit.SECONDS)
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("应在时限附近结束，实际 $ms 毫秒", ms in 150..1500)
        release.countDown()
        Thread.sleep(100)
        assertEquals("工作随后完成时不得再次结束广播", 1, calls.get())
        worker.shutdownNow(); timer.shutdownNow()
    }

    @Test
    fun fastWorkFinishesBeforeDeadline() {
        val worker = Executors.newCachedThreadPool()
        val timer = Executors.newSingleThreadScheduledExecutor()
        val finished = CountDownLatch(1)
        val calls = AtomicInteger()
        val t0 = System.nanoTime()
        ReceiverWork.dispatch(worker, timer, 5_000L, { calls.incrementAndGet(); finished.countDown() }) { }
        assertTrue(finished.await(1, TimeUnit.SECONDS))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000)
        Thread.sleep(50)
        assertEquals(1, calls.get())
        worker.shutdownNow(); timer.shutdownNow()
    }

    @Test
    fun workExceptionStillFinishes() {
        val worker = Executors.newCachedThreadPool()
        val timer = Executors.newSingleThreadScheduledExecutor()
        val finished = CountDownLatch(1)
        ReceiverWork.dispatch(worker, timer, 5_000L, { finished.countDown() }) { error("模拟异常") }
        assertTrue(finished.await(1, TimeUnit.SECONDS))
        worker.shutdownNow(); timer.shutdownNow()
    }

    @Test
    fun rejectedExecutionFinishesImmediately() {
        val timer = Executors.newSingleThreadScheduledExecutor()
        val reject = Executor { throw RejectedExecutionException() }
        val calls = AtomicInteger()
        val once = ReceiverWork.dispatch(reject, timer, 5_000L, { calls.incrementAndGet() }) { }
        assertTrue(once.isDone)
        assertEquals(1, calls.get())
        timer.shutdownNow()
    }

    @Test
    fun singleFlightSkipsWhileBusy() {
        val sf = ReceiverWork.SingleFlight()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val t = Thread { sf.tryRun { inside.countDown(); release.await(5, TimeUnit.SECONDS) } }
        t.start()
        assertTrue(inside.await(1, TimeUnit.SECONDS))
        assertTrue(sf.isBusy)
        var ran = false
        assertFalse(sf.tryRun { ran = true })
        assertFalse(ran)
        release.countDown(); t.join(2_000)
        assertFalse(sf.isBusy)
        assertTrue(sf.tryRun { ran = true })
        assertTrue(ran)
    }

    @Test
    fun singleFlightReleasesAfterException() {
        val sf = ReceiverWork.SingleFlight()
        runCatching { sf.tryRun { error("模拟异常") } }
        assertFalse(sf.isBusy)
    }

    @Test
    fun expiredHonoursZeroAsUnlimited() {
        assertFalse(ReceiverWork.expired(0L, Long.MAX_VALUE))
        assertFalse(ReceiverWork.expired(1_000L, 999L))
        assertTrue(ReceiverWork.expired(1_000L, 1_000L))
    }
}
