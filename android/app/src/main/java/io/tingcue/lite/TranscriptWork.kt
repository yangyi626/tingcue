// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// Only admission and deadlines run here. Never run ASR, screening or database work on this thread.
private val transcriptClock =
    ScheduledThreadPoolExecutor(1) { task -> Thread(task, "TingCue-transcript-clock") }
        .apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(30, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }

// The transport normally times out first (6 s for ASR). Screening can include isolation,
// a joint decision, a separate relevance check and a review. Budget them independently.
internal data class TranscriptLimits(
    val uploadMs: Long = 8000,
    val screenMs: Long = 16000,
    val stalledPoolMs: Long = 20000,
)

/** One finalization owner per turn, including when an early upload was already in flight. */
internal class TranscriptWork(
    private val limits: TranscriptLimits,
    private val failed: (TurnStage, Exception) -> Unit,
) {
    @Volatile
    var finished = false
        private set

    private var revision = 0L
    private var timeout: ScheduledFuture<*>? = null
    private var owner: Thread? = null
    private var verification: Generation? = null

    // A transport timeout alone may not release a thread blocked outside the HTTP client.
    // Interrupt only a dedicated worker still executing this turn, never a recycled thread.
    fun runOnWorker(action: Runnable) {
        val current = Thread.currentThread()
        synchronized(this) {
            if (finished) return
            owner = current
        }
        try {
            action.run()
        } finally {
            synchronized(this) { if (owner === current) owner = null }
        }
    }

    @Synchronized
    fun verified(token: Generation): Boolean {
        if (finished || verification !== token) return false
        verification = null
        revision++
        timeout?.cancel(false)
        return true
    }

    @Synchronized
    fun finish(): Boolean {
        if (finished) return false
        finished = true
        timeout?.cancel(false)
        timeout = null
        owner = null
        return true
    }

    fun fail(stage: TurnStage, cause: Exception) {
        if (finish()) failed(stage, cause)
    }

    // Queue residence isn't request time. As long as a saturated worker pool is advancing,
    // keep waiting for the original work. Only a pool making NO progress can time out here.
    @Synchronized
    fun queued(pool: ThreadPoolExecutor, stalled: () -> Unit): Boolean {
        if (finished) return false
        timeout?.cancel(false)
        val expected = ++revision
        val completed = pool.completedTaskCount
        timeout =
            transcriptClock.schedule(
                {
                    synchronized(this) {
                        if (finished || revision != expected) return@schedule
                        if (pool.completedTaskCount != completed) {
                            queued(pool, stalled)
                            return@schedule
                        }
                    }
                    // Removal from the queue, not elapsed time, proves the work never started.
                    stalled()
                },
                limits.stalledPoolMs,
                TimeUnit.MILLISECONDS,
            )
        return true
    }

    @Synchronized
    fun watch(
        stage: TurnStage,
        token: Generation? = null,
        verificationTimeout: (() -> Unit)? = null,
    ): Boolean {
        if (finished) return false
        timeout?.cancel(false)
        verification = if (verificationTimeout != null) token else null
        val expected = ++revision
        val delay = if (stage == TurnStage.SCREEN) limits.screenMs else limits.uploadMs
        timeout =
            transcriptClock.schedule(
                {
                    synchronized(this) {
                        if (finished || revision != expected) return@schedule
                        val active = owner
                        if (verificationTimeout == null) finish()
                        else {
                            verification = null
                            owner = null
                            timeout = null
                        }
                        // A completed worker cannot leave its finally block and take the
                        // next task until this monitor is released.
                        active?.interrupt()
                    }
                    // Claim the result before cancelling. A late response cannot publish.
                    try {
                        token?.cancel()
                    } finally {
                        if (verificationTimeout != null) verificationTimeout()
                        else failed(stage, SocketTimeoutException())
                    }
                },
                delay,
                TimeUnit.MILLISECONDS,
            )
        return true
    }
}

/**
 * Keep the original bounded worker pools. Only defer tasks which execute() has not admitted. A busy
 * pool is not an ASR failure. Do not resubmit a worker, block the caller, or run a paid request in
 * the caller on rejection. Arbitrary executors have no capacity contract.
 */
internal class TranscriptQueue(
    private val executor: Executor,
    private val stage: TurnStage,
    private val route: TranscriptRoute? = null,
    private val backup: Boolean = false,
) {
    // At most one replacement per stage in the entire process, including if a
    // platform resolver ignores both cancellation and interruption across sessions.
    private companion object {
        fun worker() =
            ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(1)).apply {
                allowCoreThreadTimeOut(true)
            }

        val uploadWorker by lazy { worker() }
        val screenWorker by lazy { worker() }
    }

    private val spare: TranscriptQueue by lazy {
        TranscriptQueue(
            if (stage == TurnStage.SCREEN) screenWorker else uploadWorker,
            stage,
            route,
            true,
        )
    }
    @Volatile private var stalledAt = -1L

    private class Entry(val work: TranscriptWork, val action: Runnable) : Runnable {
        override fun run() {
            work.runOnWorker(action)
        }
    }

    private val waiting = ArrayDeque<Entry>()

    fun execute(work: TranscriptWork, action: Runnable) {
        val pool = executor as? ThreadPoolExecutor
        if (pool == null) {
            if (!work.watch(stage)) return
            try {
                executor.execute { if (!work.finished) action.run() }
            } catch (e: RejectedExecutionException) {
                work.fail(stage, e)
            }
            return
        }
        if (stalledAt >= 0 && !pool.isShutdown && stalledAt == pool.completedTaskCount)
            return spare.execute(work, action)
        val entry = Entry(work, action)
        if (!watchQueue(pool, work, entry, action)) return
        synchronized(waiting) {
            if (waiting.isEmpty() && submit(pool, entry)) return
            waiting.addLast(entry)
            if (waiting.size == 1) resume(pool)
        }
    }

    // A full set of slow ASR reads can outlast the entire reply window. Borrow
    // the existing recovery worker for one unsent turn, without declaring the
    // pool dead, moving work to a busy spare or shortening archive deadlines.
    fun watchQueue(
        pool: ThreadPoolExecutor,
        work: TranscriptWork,
        task: Runnable,
        action: Runnable = task,
    ): Boolean {
        if (!work.queued(pool) { transfer(pool, work, task, action) }) return false
        if (
            backup ||
                stage != TurnStage.ASR ||
                pool.maximumPoolSize < 2 ||
                pool.activeCount < pool.maximumPoolSize ||
                route?.holding() == true
        )
            return true
        val completed = pool.completedTaskCount
        transcriptClock.schedule(
            {
                if (
                    work.finished ||
                        pool.isShutdown ||
                        route?.holding() == true ||
                        pool.completedTaskCount != completed ||
                        pool.activeCount < pool.maximumPoolSize ||
                        uploadWorker.activeCount != 0 ||
                        uploadWorker.queue.isNotEmpty()
                )
                    return@schedule
                // Both the short probe and the stall watchdog run on transcriptClock.
                // Only successful removal transfers ownership, including early tickets.
                transfer(pool, work, task, action, stalled = false)
            },
            240L,
            TimeUnit.MILLISECONDS,
        )
        return true
    }

    private fun transfer(
        pool: ThreadPoolExecutor,
        work: TranscriptWork,
        task: Runnable,
        action: Runnable,
        stalled: Boolean = true,
    ) {
        val removed =
            synchronized(waiting) { (task is Entry && waiting.remove(task)) || pool.remove(task) }
        if (!removed) return // The original worker won. Never race it with a second request.
        if (backup || pool.isShutdown) return work.fail(stage, SocketTimeoutException())
        if (stalled && pool === executor) stalledAt = pool.completedTaskCount
        spare.execute(work, action)
    }

    private fun submit(pool: ThreadPoolExecutor, entry: Entry): Boolean {
        if (entry.work.finished) return true
        if (!pool.isShutdown && route?.holding() == true) return false
        try {
            pool.execute(entry)
        } catch (e: RejectedExecutionException) {
            if (!pool.isShutdown) return false
            entry.work.fail(stage, e)
        }
        return true
    }

    private fun resume(pool: ThreadPoolExecutor) {
        // A tentative upload can occupy the last worker, so never depend on a final
        // upload's callback to restart admission. One wake-up per congested pool.
        transcriptClock.schedule(
            {
                synchronized(waiting) {
                    while (waiting.isNotEmpty()) {
                        if (
                            !pool.isShutdown &&
                                pool.queue.remainingCapacity() == 0 &&
                                pool.activeCount >= pool.maximumPoolSize &&
                                !waiting.first().work.finished
                        )
                            break
                        if (!submit(pool, waiting.first())) break
                        waiting.removeFirst()
                    }
                    if (waiting.isNotEmpty()) resume(pool)
                }
            },
            if (route?.holding() == true) 160L else 40L,
            TimeUnit.MILLISECONDS,
        )
    }
}
