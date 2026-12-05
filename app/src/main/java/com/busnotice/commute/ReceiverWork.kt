package com.busnotice.commute

import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 广播接收器后台工作的约束（纯逻辑，不依赖 Android，可在 JVM 单元测试中验证）。
 *
 * 背景：BroadcastReceiver 调用 goAsync() 后，系统按广播超时（前台 10 秒、后台 60 秒）等待 PendingResult.finish()；
 * 超时即判定 ANR。阻塞式网络请求与锁等待不响应协程取消，withTimeoutOrNull 无法限制其耗时，
 * 因此结束广播不能依赖工作本身返回。
 *
 * 约定：
 *  - [finish] 在工作完成或到达时限时调用，且只调用一次（[FinishOnce]）；
 *  - 工作在后台线程执行，主线程只负责派发；
 *  - 同一类工作同时至多一份（[SingleFlight]），上一份仍未结束时本次跳过，避免线程与锁等待堆积。
 */
object ReceiverWork {

    /** 只执行一次的结束动作；返回本次调用是否实际执行 */
    class FinishOnce(private val action: () -> Unit) {
        private val done = AtomicBoolean(false)
        val isDone: Boolean get() = done.get()
        fun finish(): Boolean {
            if (!done.compareAndSet(false, true)) return false
            runCatching(action)
            return true
        }
    }

    /** 同一时刻至多一份在执行 */
    class SingleFlight {
        private val busy = AtomicBoolean(false)
        val isBusy: Boolean get() = busy.get()

        /** 空闲时执行 [block] 并返回 true；已有一份在执行时不执行并返回 false */
        fun tryRun(block: () -> Unit): Boolean {
            if (!busy.compareAndSet(false, true)) return false
            try { block() } finally { busy.set(false) }
            return true
        }
    }

    /**
     * 在 [worker] 上执行 [work]，并在 [finishAfterMs] 后由 [timer] 强制调用 [finish]（工作先完成时提前调用）。
     * 时限到达后工作不会被中断，只是不再占用广播；工作的结果只写入本机记录，不依赖广播是否仍在进行。
     * 返回用于测试与诊断的 [FinishOnce]。
     */
    fun dispatch(
        worker: Executor,
        timer: ScheduledExecutorService,
        finishAfterMs: Long,
        finish: () -> Unit,
        work: () -> Unit,
    ): FinishOnce {
        val once = FinishOnce(finish)
        runCatching { timer.schedule({ once.finish() }, finishAfterMs, TimeUnit.MILLISECONDS) }
            .onFailure { once.finish() }
        try {
            worker.execute {
                try { runCatching(work) } finally { once.finish() }
            }
        } catch (e: Exception) {
            // 线程池拒绝执行：立即结束广播，不留下未完成的 PendingResult
            once.finish()
        }
        return once
    }

    /** 截止时刻判断：[deadline] 为 0 表示不限时 */
    fun expired(deadline: Long, now: Long): Boolean = deadline > 0L && now >= deadline
}
