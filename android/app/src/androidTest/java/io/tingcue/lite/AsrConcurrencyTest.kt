// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class AsrConcurrencyTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val pcm = ByteArray(96000) { 1 }

    private fun pool() = ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS, ArrayBlockingQueue(2))

    @Test
    fun nextTurnCanFinishBeforePreviousEarlyUploadAndBothArchiveInOrder() {
        val name = "qa-early-concurrent-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val workers = pool()
        val main = LinkedBlockingQueue<Runnable>()
        val pending = CountDownLatch(1)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val visible = mutableListOf<String>()
        var archives = 0
        val first = "本周先做验票。"
        val next = "下一步怎么测试？"
        try {
            val early =
                EarlyTranscript(workers) { _, _ ->
                    count.incrementAndGet()
                    pending.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    first
                }
            early.frame(3200, 48000, true) { pcm }
            assertTrue(pending.await(2, TimeUnit.SECONDS))
            val ticket = checkNotNull(early.take(false))
            val transcript =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    Executor { it.run() },
                    workers,
                    Executor { main.add(it) },
                    { _, _ ->
                        count.incrementAndGet()
                        next
                    },
                    { archives++ },
                )
            fun submit(n: Int, t: EarlyTranscript.Ticket?) {
                transcript.appendRoom(
                    "",
                    pcm,
                    null,
                    { if (it == next) TurnAction.REPLY else TurnAction.NOTE },
                    { fail("unexpected failure") },
                    early = t,
                    liveTurn = n,
                ) { value, cloud, action ->
                    assertTrue(cloud)
                    assertEquals(if (n == 1) TurnAction.NOTE else TurnAction.REPLY, action)
                    visible.add(value)
                }
            }
            submit(1, ticket)
            submit(2, null)
            transcript.close()
            val callback = main.poll(1200, TimeUnit.MILLISECONDS)
            assertNotNull("a waiter for the first upload occupied the next turn's worker", callback)
            callback!!.run()
            assertEquals(listOf(next), visible)
            assertEquals(0, archives)
            assertTrue(db.pending().isEmpty())
            release.countDown()
            checkNotNull(main.poll(2, TimeUnit.SECONDS)).run()
            assertEquals(listOf(next, first), visible)
            assertEquals(2, count.get())
            assertEquals(1, archives)
            assertEquals(first + "\n" + next, db.pending().single().text)
            assertTrue(main.isEmpty())
        } finally {
            release.countDown()
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun fullQueueStillAcceptsTheResultOfAnAdmittedEarlyTurn() {
        val name = "qa-early-full-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val queue = ArrayBlockingQueue<Runnable>(1)
        val network = Executor { if (!queue.offer(it)) throw RejectedExecutionException() }
        val inline = Executor { it.run() }
        val issues = mutableListOf<String?>()
        var calls = 0
        var closed = 0
        try {
            val early =
                EarlyTranscript(network) { _, _ ->
                    calls++
                    "本周交付。"
                }
            early.frame(3200, 48000, true) { pcm }
            val ticket = checkNotNull(early.take(false))
            val transcript =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    network,
                    inline,
                    { _, _ -> error("duplicate") },
                    { closed++ },
                )
            transcript.appendRoom(
                "",
                pcm,
                null,
                { TurnAction.NOTE },
                { issues.add(it) },
                early = ticket,
                liveTurn = 1,
            ) { _, _, _ ->
            }
            transcript.close()
            assertTrue("early upload was discarded by its own queued job", issues.isEmpty())
            assertEquals(0, closed)
            queue.remove().run()
            assertEquals(1, calls)
            assertEquals(1, closed)
            assertEquals("本周交付。", db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun withdrawnSpeculationFreesCapacityForFinalAudio() {
        val workers = pool()
        val release = CountDownLatch(1)
        try {
            repeat(2) { workers.execute { release.await(3, TimeUnit.SECONDS) } }
            val early = EarlyTranscript(workers) { _, _ -> error("cancelled prefix") }
            early.frame(3200, 48000, true) { pcm }
            assertEquals(1, workers.queue.size)
            val ticket = checkNotNull(early.take(true))
            assertTrue(ticket.token.cancelled)
            assertEquals(0, workers.queue.size)
        } finally {
            release.countDown()
            workers.shutdown()
            workers.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun completedEarlyTurnGoesStraightToScreeningEvenIfAsrIsFull() {
        val name = "qa-early-ready-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val pending = mutableListOf<Runnable>()
            val screens = mutableListOf<Runnable>()
            val errors = mutableListOf<String?>()
            val results = mutableListOf<String>()
            val workers = Executor { pending.add(it) }
            val early = EarlyTranscript(workers) { _, _ -> "先保留验票。" }
            early.frame(3200, 48000, true) { pcm }
            pending.removeAt(0).run()
            val ticket = checkNotNull(early.take(false))
            val transcript =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    Executor { throw RejectedExecutionException() },
                    inline,
                    { _, _ -> error("second upload") },
                    {},
                    Executor { screens.add(it) },
                )
            val metrics = TurnMetrics(0)
            transcript.appendRoom(
                "",
                pcm,
                null,
                { TurnAction.NOTE },
                { errors.add(it) },
                early = ticket,
                metrics = metrics,
                liveTurn = 1,
            ) { value, _, _ ->
                results.add(value)
            }
            transcript.close()
            assertTrue(errors.isEmpty())
            assertTrue(results.isEmpty())
            screens.removeAt(0).run()
            assertTrue(screens.isEmpty())
            assertEquals(listOf("先保留验票。"), results)
            assertEquals(results.single(), db.pending().single().text)
            val row = metrics.appendTo(obj("timings" to obj()))
            assertEquals(1, row.getJSONObject("requests").getInt("asr"))
            assertEquals(0, row.getJSONObject("failures").length())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun completedTurnWithAnAmountStillNeedsVerificationBeforeScreening() {
        val name = "qa-early-money-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val pending = mutableListOf<Runnable>()
            val screens = mutableListOf<Runnable>()
            val workers = Executor { pending.add(it) }
            val early = EarlyTranscript(workers) { _, _ -> "预算只有五万。" }
            early.frame(3200, 48000, true) { pcm }
            pending.removeAt(0).run()
            val transcript =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    workers,
                    inline,
                    { _, _ -> "预算只有三万。" },
                    {},
                    Executor { screens.add(it) },
                )
            transcript.appendRoom(
                "",
                pcm,
                null,
                { TurnAction.NOTE },
                { fail() },
                early = checkNotNull(early.take(false)),
                liveTurn = 1,
            ) { _, _, _ ->
            }
            transcript.close()
            assertTrue(screens.isEmpty())
            pending.removeAt(0).run()
            screens.removeAt(0).run()
            assertTrue(db.pending().single().text.contains(BudgetCheck.unknown))
            assertTrue(pending.isEmpty())
            assertTrue(screens.isEmpty())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun completionRacingWithConfirmationRunsExactlyOnceOffCallerThread() {
        val workers = pool()
        try {
            repeat(120) { i ->
                val barrier = CyclicBarrier(2)
                val early =
                    EarlyTranscript(workers) { _, _ ->
                        barrier.await(2, TimeUnit.SECONDS)
                        if (i % 2 == 0) Thread.yield()
                        "交付清单。"
                    }
                early.frame(3200, 48000, true) { pcm }
                val ticket = checkNotNull(early.take(false))
                val caller = Thread.currentThread()
                val calls = AtomicInteger()
                val finished = CountDownLatch(1)
                val continuation = Runnable {
                    check(Thread.currentThread() !== caller)
                    check(ticket.result() == "交付清单。")
                    calls.incrementAndGet()
                    finished.countDown()
                }
                barrier.await(2, TimeUnit.SECONDS)
                if (i % 2 == 1) Thread.yield()
                when (ticket.dispatch(continuation)) {
                    EarlyTranscript.Ticket.Dispatch.SCREEN -> workers.execute(continuation)
                    EarlyTranscript.Ticket.Dispatch.ATTACHED -> Unit
                    EarlyTranscript.Ticket.Dispatch.UPLOAD ->
                        fail("successful turn marked for upload")
                }
                assertTrue(finished.await(2, TimeUnit.SECONDS))
                assertEquals(1, calls.get())
            }
        } finally {
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun completedTurnRejectedByScreeningIsNotPublishedOrRetried() {
        val name = "qa-early-rejected-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val issues = mutableListOf<String?>()
            val metrics = TurnMetrics(0)
            var closed = 0
            val early = EarlyTranscript(inline) { _, _ -> "先保留验票。" }
            early.frame(3200, 48000, true) { pcm }
            val ticket = checkNotNull(early.take(false))
            val transcript =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    Executor { error("unexpected upload") },
                    inline,
                    { _, _ -> error("duplicate") },
                    { closed++ },
                    Executor { throw RejectedExecutionException() },
                )
            transcript.appendRoom(
                "",
                pcm,
                null,
                { error("unexpected decision") },
                { issues.add(it) },
                early = ticket,
                metrics = metrics,
                liveTurn = 1,
            ) { text, _, action ->
                assertTrue(text.isEmpty())
                assertEquals(TurnAction.DROP, action)
            }
            transcript.close()
            assertEquals(1, closed)
            assertEquals(listOf<String?>(null), issues)
            val row = metrics.appendTo(obj("timings" to obj()))
            assertTrue(row.getJSONObject("failures").has("screen"))
            assertFalse(row.getJSONObject("failures").has("asr"))
            assertEquals(1, row.getJSONObject("requests").getInt("asr"))
            assertFalse(ticket.token.cancelled)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
