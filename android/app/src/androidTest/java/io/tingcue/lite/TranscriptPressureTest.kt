// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import org.junit.Assert.*
import org.junit.Test

class TranscriptPressureTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val inline = Executor { it.run() }

    @Test fun twoSlowUploadsDoNotDelayTheLastLiveResultOrReorderTheArchive() = burst(3)

    @Test fun saturatedAsrDrainsAllFinalSegmentsAfterStop() = burst(12)

    @Test fun saturatedScreeningNeverRepeatsAsrOrSkipsTheLastSegment() = burst(12, true)

    private fun burst(count: Int, holdScreen: Boolean = false) {
        val name = "pressure-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val id = db.start("", "zh")
        val pool = liveWorkers(if (holdScreen) 4 else 2)
        val release = CountDownLatch(1)
        val main = LinkedBlockingQueue<Runnable>()
        val sent = AtomicIntegerArray(count + 1)
        val resolved = mutableListOf<Int>()
        val errors = mutableListOf<Int>()
        val closed = mutableListOf<Boolean>()
        val text = (1..count).map { "会议标记第${it}段" }
        var archived = 0
        fun hold(n: Int) {
            if (n <= (if (count == 3) 2 else 3)) check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            val pipe =
                CloudTranscript(
                    db,
                    id,
                    inline,
                    if (holdScreen) inline else pool,
                    Executor { main.add(it) },
                    { bytes, _ ->
                        val n = bytes[0].toInt()
                        sent.incrementAndGet(n)
                        if (!holdScreen) hold(n)
                        text[n - 1]
                    },
                    { archived++ },
                    if (holdScreen) pool else inline,
                )
            for (n in 1..count) {
                val start = (n - 1) * 16000L
                pipe.appendRoom(
                    "",
                    byteArrayOf(n.toByte(), 0),
                    start until start + 1,
                    {
                        if (holdScreen) hold(n)
                        TurnAction.NOTE
                    },
                    { errors.add(n) },
                    liveTurn = n,
                ) { value, _, action ->
                    if (action == TurnAction.NOTE) {
                        assertEquals(text[n - 1], value)
                        resolved.add(n)
                    }
                }
            }
            pipe.close { closed.add(it) }
            pipe.close { fail("double close") }
            if (count == 3) {
                checkNotNull(main.poll(2, TimeUnit.SECONDS)).run()
                assertEquals(listOf(3), resolved)
            }
            assertEquals(0, archived)
            assertTrue(db.pending().isEmpty())
            release.countDown()
            while (closed.isEmpty()) checkNotNull(main.poll(3, TimeUnit.SECONDS)).run()
            assertTrue("Lost turns $errors while workers were busy", errors.isEmpty())
            assertEquals((1..count).toList(), resolved.sorted())
            assertEquals(1, archived)
            assertEquals(listOf(true), closed)
            assertTrue((1..count).all { sent[it] == 1 })
            assertEquals(text, db.pending().single().text.lines())
        } finally {
            release.countDown()
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test fun hungAsrCannotHoldTheLastTurnAndCannotPublishAfterClose() = hung("upload")

    @Test fun hungEarlyUploadDoesNotReplayTheFinalAudio() = hung("early")

    @Test fun hungDecisionCannotPublishOrGrantACoachWriteAfterClose() = hung("screen")

    private fun hung(where: String) {
        val name = "stuck-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val pool = liveWorkers(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val main = LinkedBlockingQueue<Runnable>()
        val errors = mutableListOf<String?>()
        val actions = mutableListOf<Pair<Int, TurnAction>>()
        val closed = mutableListOf<Boolean>()
        val requests = AtomicIntegerArray(3)
        var token: Generation? = null
        var archives = 0
        val metrics = TurnMetrics(0)
        fun pause() {
            entered.countDown()
            // Simulate a resolver ignoring the first interrupt until after local drain.
            try {
                check(release.await(10, TimeUnit.SECONDS))
            } catch (_: InterruptedException) {
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val recognize = { audio: ByteArray, active: Generation ->
            val n = audio.first().toInt()
            requests.incrementAndGet(n)
            if (n == 1) {
                token = active
                if (where != "screen") pause()
                "迟到的第一句"
            } else "结束前的第二句"
        }
        try {
            val id = db.start("", "zh")
            val pipe =
                CloudTranscript(
                    db,
                    id,
                    inline,
                    pool,
                    Executor { main.add(it) },
                    recognize,
                    { archives++ },
                    pool,
                    TranscriptLimits(uploadMs = 600, screenMs = 600, stalledPoolMs = 2500),
                )
            val early =
                if (where != "early") null
                else {
                    val front = EarlyTranscript(pool, recognize)
                    front.frame(3200, 48000, true) { byteArrayOf(1, 0) }
                    check(entered.await(3, TimeUnit.SECONDS))
                    requireNotNull(front.take(false))
                }
            for (n in 1..2) {
                pipe.appendRoom(
                    "",
                    byteArrayOf(n.toByte(), 0),
                    null,
                    {
                        if (n == 1 && where == "screen") pause()
                        if (n == 1) TurnAction.REPLY else TurnAction.NOTE
                    },
                    { errors.add(it) },
                    early = early.takeIf { n == 1 },
                    liveTurn = n,
                    metrics = metrics.takeIf { n == 1 },
                ) { _, _, action ->
                    actions.add(n to action)
                }
                if (n == 1) check(entered.await(3, TimeUnit.SECONDS))
            }
            pipe.close { closed.add(it) }
            pipe.close { fail("duplicate close") }
            while (closed.isEmpty()) checkNotNull(main.poll(3, TimeUnit.SECONDS)).run()
            assertEquals(listOf(true), closed)
            assertEquals(1, archives)
            assertEquals(
                listOf(if (where == "screen") "filterTimeout" else "cloudAsrFailed"),
                errors,
            )
            assertEquals(listOf(2 to TurnAction.NOTE, 1 to TurnAction.DROP), actions)
            assertEquals(
                "TIMEOUT",
                metrics.failure(if (where == "screen") TurnStage.SCREEN else TurnStage.ASR),
            )
            release.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS))
            if (where != "screen") assertTrue(requireNotNull(token).cancelled)
            assertTrue(main.isEmpty())
            assertEquals(1, requests[1])
            assertEquals(1, requests[2])
            assertEquals(
                1,
                metrics.appendTo(obj("timings" to obj())).getJSONObject("requests").getInt("asr"),
            )
            assertEquals("结束前的第二句", db.pending().single().text)
        } finally {
            release.countDown()
            pool.shutdownNow()
            pool.awaitTermination(3, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test fun stalledAsrWorkersYieldToWaitingSpeechWithoutReplayingIt() = allStalled(false)

    @Test fun stalledScreenWorkersYieldToWaitingSpeechWithoutReplayingIt() = allStalled(true)

    @Test fun unsentEarlyAndFinalUploadsSurviveAnUninterruptiblePool() = allStalled(false, true)

    @Test fun queuedDecisionsSurviveAnUninterruptiblePool() = allStalled(true, true)

    private fun allStalled(screen: Boolean, ignoreInterrupt: Boolean = false) {
        val name = "stall-all-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val pool = liveWorkers(2)
        val main = LinkedBlockingQueue<Runnable>()
        val waiting = CountDownLatch(3)
        val blocked = CountDownLatch(1)
        val calls = AtomicIntegerArray(11)
        val failed = mutableListOf<Int>()
        val closed = mutableListOf<Boolean>()
        fun hold(n: Int) {
            if (n <= 3) {
                waiting.countDown()
                try {
                    check(blocked.await(10, TimeUnit.SECONDS))
                } catch (e: InterruptedException) {
                    if (!ignoreInterrupt) throw e
                    check(blocked.await(10, TimeUnit.SECONDS))
                }
            }
        }
        val recognize = { pcm: ByteArray, _: Generation ->
            val n = pcm[0].toInt()
            calls.incrementAndGet(n)
            if (!screen) hold(n)
            "标记$n"
        }
        try {
            val pipe =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    if (screen) inline else pool,
                    Executor { main.add(it) },
                    recognize,
                    {},
                    if (screen) pool else inline,
                    TranscriptLimits(uploadMs = 600, screenMs = 600, stalledPoolMs = 1800),
                )
            for (n in 1..10) {
                val early =
                    if (!screen && ignoreInterrupt && n == 4) {
                        val front = EarlyTranscript(pool, recognize)
                        front.frame(3200, 48000, true) { byteArrayOf(4, 0) }
                        requireNotNull(front.take(false))
                    } else null
                pipe.appendRoom(
                    "",
                    byteArrayOf(n.toByte(), 0),
                    null,
                    {
                        if (screen) hold(n)
                        TurnAction.NOTE
                    },
                    { failed.add(n) },
                    early = early,
                    liveTurn = n,
                ) { _, _, _ ->
                }
                if (n == 3) check(waiting.await(2, TimeUnit.SECONDS))
            }
            pipe.close { closed.add(it) }
            while (closed.isEmpty()) checkNotNull(main.poll(3, TimeUnit.SECONDS)).run()
            assertEquals(listOf(true), closed)
            assertEquals(listOf(1, 2, 3), failed.sorted())
            assertEquals((4..10).map { "标记$it" }, db.pending().single().text.lines())
            assertTrue((1..10).all { calls[it] == 1 })
            assertTrue(pool.queue.isEmpty())
            blocked.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(main.isEmpty())
            assertTrue((1..10).all { calls[it] == 1 })
        } finally {
            blocked.countDown()
            pool.shutdownNow()
            pool.awaitTermination(3, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun aStuckOptionalAmountCheckKeepsTheOtherWordsAndNoUnconfirmedNumber() {
        val name = "stuck-verify-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val pool = liveWorkers(2)
        val main = LinkedBlockingQueue<Runnable>()
        val blocked = CountDownLatch(1)
        val calls = AtomicInteger()
        val result = mutableListOf<Boolean>()
        val metrics = TurnMetrics(0)
        try {
            val pipe =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    pool,
                    Executor { main.add(it) },
                    { _, _ ->
                        if (calls.incrementAndGet() == 1) "预算五万，先做验票。"
                        else {
                            blocked.await(5, TimeUnit.SECONDS)
                            "预算五万，先做验票。"
                        }
                    },
                    {},
                    pool,
                    TranscriptLimits(uploadMs = 500),
                )
            pipe.appendRoom(
                "",
                byteArrayOf(1, 0),
                null,
                { TurnAction.NOTE },
                { fail() },
                liveTurn = 1,
                metrics = metrics,
            ) { _, _, _ ->
            }
            pipe.close { result.add(it) }
            while (result.isEmpty()) checkNotNull(main.poll(3, TimeUnit.SECONDS)).run()
            assertEquals("预算${BudgetCheck.unknown}，先做验票。", db.pending().single().text)
            assertEquals("TIMEOUT", metrics.failure(TurnStage.VERIFY))
            assertNull(metrics.failure(TurnStage.ASR))
            assertEquals(2, calls.get())
        } finally {
            blocked.countDown()
            pool.shutdownNow()
            pool.awaitTermination(3, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun waitingForAnEarlyWorkerDoesNotExhaustTheUploadDeadline() {
        val name = "queued-early-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val pool = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, ArrayBlockingQueue(2))
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val main = LinkedBlockingQueue<Runnable>()
        val errors = mutableListOf<String?>()
        val closed = mutableListOf<Boolean>()
        val attempts = AtomicInteger()
        val recognize = { _: ByteArray, _: Generation ->
            attempts.incrementAndGet()
            "第一句等待后到达"
        }
        try {
            pool.submit {
                entered.countDown()
                gate.await(5, TimeUnit.SECONDS)
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val pipe =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    pool,
                    Executor { main.add(it) },
                    recognize,
                    {},
                    limits = TranscriptLimits(uploadMs = 250, stalledPoolMs = 3000),
                )
            val early = EarlyTranscript(pool, recognize)
            val pcm = byteArrayOf(1, 0)
            early.frame(3200, 48000, true) { pcm }
            val ticket = requireNotNull(early.take(false))
            repeat(2) {
                pipe.appendRoom(
                    "",
                    pcm,
                    null,
                    { TurnAction.NOTE },
                    { errors.add(it) },
                    early = ticket,
                    liveTurn = 1,
                ) { _, _, _ ->
                }
            }
            pipe.close { closed.add(it) }
            assertNull(
                "A queued ticket cannot time out as an upload",
                main.poll(600, TimeUnit.MILLISECONDS),
            )
            assertNull(ticket.started)
            gate.countDown()
            while (closed.isEmpty()) checkNotNull(main.poll(3, TimeUnit.SECONDS)).run()
            assertEquals(listOf(true), closed)
            assertTrue(errors.isEmpty())
            assertEquals(1, attempts.get())
            assertEquals("第一句等待后到达", db.pending().single().text)
        } finally {
            gate.countDown()
            pool.shutdownNow()
            pool.awaitTermination(3, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun routeRecoveryDrainsUnsentSpeechOnceWithoutReplayingAnUncertainUpload() {
        val name = "route-change-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val pool = liveWorkers(2)
        val main = LinkedBlockingQueue<Runnable>()
        val calls = AtomicIntegerArray(10)
        val errors = mutableListOf<Int>()
        val closed = mutableListOf<Boolean>()
        var archives = 0
        val call =
            okhttp3
                .OkHttpClient()
                .newCall(okhttp3.Request.Builder().url("https://example.invalid").build())
        val recognize = { audio: ByteArray, token: Generation ->
            val n = audio.first().toInt()
            calls.incrementAndGet(n)
            if (n == 1) {
                token.timing.callStart(call)
                token.timing.requestBodyStart(call)
                throw java.net.SocketException()
            }
            "会议段落$n"
        }
        try {
            val pipe =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    pool,
                    Executor { main.add(it) },
                    recognize,
                    { archives++ },
                )
            val early = EarlyTranscript(pool, recognize)
            val route = requireNotNull(early.load).route
            fun append(n: Int) {
                // Multiple frames can leave the final hardware snapshot with one UI turn number.
                pipe.appendRoom(
                    "",
                    byteArrayOf(n.toByte(), 0),
                    null,
                    { TurnAction.NOTE },
                    { errors.add(n) },
                    liveTurn = 0,
                ) { _, _, _ ->
                }
            }
            append(1)
            checkNotNull(main.poll(2, TimeUnit.SECONDS)).run()
            assertEquals(listOf(1), errors)
            route.lost()
            early.frame(3200, 48000, true) { byteArrayOf(2, 0) }
            assertNull("Do not speculate on a disconnected route", early.take(false))
            for (n in 2..9) append(n)
            pipe.close { closed.add(it) }
            assertNull(main.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(0, archives)
            assertTrue((2..9).all { calls[it] == 0 })
            route.available()
            while (closed.isEmpty()) checkNotNull(main.poll(4, TimeUnit.SECONDS)).run()
            assertEquals(listOf(true), closed)
            assertEquals(1, archives)
            assertTrue((1..9).all { calls[it] == 1 })
            assertEquals(listOf(1), errors)
            assertEquals((2..9).map { "会议段落$it" }, db.pending().single().text.lines())
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(3, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
