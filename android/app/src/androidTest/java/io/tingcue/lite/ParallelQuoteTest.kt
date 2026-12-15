// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ParallelQuoteTest {
    private val source = Source("example", "访谈", "访谈安排在周一。沈佳负责整理反馈。", 1, 0, "蓝鹭", 3)
    private val quotes = PreparedVoice.quotes(source, "zh")
    private val consent = quotes.map { it.ticket }
    private val question = "谁负责整理反馈？"
    private val refs = listOf(source)
    private val cache = PreparedVoice()
    private val audio = ByteArray(9600) { 16 }
    private val parallel = Executor { Thread(it).start() }

    @Test
    fun secondClipPlaysWhileFirstIsBlockedAndOrderStaysStable() {
        assertEquals(2, quotes.size)
        val first = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val calls = AtomicInteger()
        val task = FutureTask {
            cache.warmQuotes(
                cache.clear(),
                consent,
                quotes,
                parallel,
                progress = { _, n -> if (n == 1) ready.countDown() },
            ) { text, _ ->
                calls.incrementAndGet()
                if (text == quotes.first().line.answer) {
                    first.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                }
                audio
            }
        }
        Thread(task).start()
        try {
            assertTrue(first.await(4, TimeUnit.SECONDS))
            assertTrue(ready.await(4, TimeUnit.SECONDS))
            assertEquals(2, calls.get())
            assertEquals(listOf(quotes.last().line), cache.eligible(refs, question))
            assertNull(cache.reserveQuote())
            val offered = cache.candidates(obj("question" to question), refs)
            assertEquals(quotes.map { it.line }, offered)
            assertNull(cache.match(quotes.first().line.answer, offered))
            assertTrue(cache.candidates(obj("question" to "现在改为谁负责？"), refs).isEmpty())
            assertTrue(
                cache
                    .candidates(obj("question" to question), listOf(source.copy(updated = 4)))
                    .isEmpty()
            )
            val accepted = checkNotNull(LiveDecision.parse("REPLY|[P2]", question, offered))
            assertEquals(quotes.last().line.answer, accepted.sentence)
            val clip = checkNotNull(cache.match(accepted.sentence, offered))
            val speaker =
                DeepSeekSpeech(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
                ) { _, _ ->
                    calls.incrementAndGet()
                    throw java.io.IOException("unexpected request")
                }
            val start = SystemClock.elapsedRealtime()
            val metrics = TurnMetrics(start)
            val finished = CountDownLatch(1)
            var error: String? = "pending"
            var onset = -1L
            speaker.speak(
                accepted.sentence,
                { onset = SystemClock.elapsedRealtime() - start },
                prepared = clip,
                metrics = metrics,
                expiresAt = start + 2000,
            ) { problem ->
                error = problem
                finished.countDown()
            }
            assertTrue(finished.await(4, TimeUnit.SECONDS))
            assertNull(error)
            assertTrue(onset in 0..1999L)
            InstrumentationRegistry.getInstrumentation()
                .sendStatus(
                    2,
                    Bundle().apply { putString("stream", " secondClipSubmitToPlayerMs=$onset ") },
                )
            assertEquals(2, calls.get())
            assertFalse(task.isDone)
            assertTrue(
                metrics
                    .appendTo(obj("timings" to obj()))
                    .getJSONObject("timings")
                    .has("preparedVoiceMs")
            )
        } finally {
            release.countDown()
        }
        assertEquals(2, task.get(5, TimeUnit.SECONDS))
        assertEquals(quotes.map { it.line }, cache.eligible(refs, question))
    }

    @Test
    fun clearCancelsBothAndLateSuccessCannotReplaceANewSession() {
        val both = CountDownLatch(2)
        val release = CountDownLatch(1)
        val tokens = java.util.concurrent.ConcurrentLinkedQueue<Generation>()
        val task = FutureTask {
            cache.warmQuotes(cache.clear(), consent, quotes, parallel) { _, token ->
                tokens.add(token)
                both.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                audio
            }
        }
        Thread(task).start()
        try {
            assertTrue(both.await(4, TimeUnit.SECONDS))
            assertEquals(2, tokens.toSet().size)
            val next = cache.clear()
            assertTrue(tokens.all { it.cancelled })
            assertEquals(
                1,
                cache.warmQuotes(next, consent.take(1), quotes, parallel) { _, _ -> audio },
            )
        } finally {
            release.countDown()
        }
        assertEquals(0, task.get(4, TimeUnit.SECONDS))
        assertEquals(listOf(quotes.first().line), cache.eligible(refs, question))
        assertNull(cache.match(quotes.last().line.answer, quotes.map { it.line }))
    }

    @Test
    fun noDuplicateWorkOnInvalidConsentFailedSiblingOrRejectedHelper() {
        val count = AtomicInteger()
        for (tickets in listOf(consent.take(1) + "stale", consent.take(1) + consent.first())) {
            assertEquals(
                0,
                cache.warmQuotes(cache.clear(), tickets, quotes, parallel) { _, _ ->
                    count.incrementAndGet()
                    audio
                },
            )
        }
        assertEquals(0, count.get())
        val helpers = listOf(parallel, Executor { throw RejectedExecutionException() })
        for (helper in helpers) {
            count.set(0)
            val n =
                cache.warmQuotes(cache.clear(), consent, quotes, helper) { text, _ ->
                    count.incrementAndGet()
                    if (text == quotes.first().line.answer) throw java.io.IOException()
                    audio
                }
            assertEquals(1, n)
            assertEquals(2, count.get())
            assertEquals(
                listOf(quotes.last().line),
                cache.candidates(obj("question" to question), refs),
            )
        }
    }

    @Test
    fun reportContainsOnlyDurationsAndCountsAndIgnoresCancelledProgress() {
        val report = TurnDiagnostics(true, false)
        report.quoteStatus = ConnectionWarmup.IDLE
        report.quoteRequested = 2
        report.quoteProgress(1, 0, 10)
        assertNull(report.quoteFirstMs)
        report.quoteProgress(2, 1, 922)
        report.quoteProgress(2, 2, 1040)
        report.quoteStatus = ConnectionWarmup.CANCELLED
        report.quoteProgress(2, 0, 1500)
        val row = report.report()
        assertEquals(922, row.getInt("quoteFirstMs"))
        assertEquals(2, row.getInt("quoteStarted"))
        assertEquals(2, row.getInt("quoteReady"))
        assertFalse(row.toString().contains("沈佳"))
    }

    @Test
    fun compareQuoteSchedulesWithFixedSyntheticDelays() {
        // Simulate service delays only. Do not score this as provider or earbud latency.
        val summary = Bundle()
        for (mode in listOf("serial", "parallel")) {
            val start = SystemClock.elapsedRealtime()
            val log = TurnDiagnostics(true, false)
            log.quoteStatus = ConnectionWarmup.IDLE
            val count =
                cache.warmQuotes(
                    cache.clear(),
                    consent,
                    quotes,
                    parallel = if (mode == "serial") null else parallel,
                    progress = { started, ready ->
                        log.quoteProgress(started, ready, SystemClock.elapsedRealtime() - start)
                    },
                ) { text, _ ->
                    Thread.sleep(if (text == quotes.first().line.answer) 1181 else 935)
                    audio
                }
            assertEquals(2, count)
            assertEquals(2, log.quoteStarted)
            assertEquals(2, log.quoteReady)
            summary.putLong(mode + "FirstMs", checkNotNull(log.quoteFirstMs))
            summary.putLong(mode + "BothMs", SystemClock.elapsedRealtime() - start)
        }
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        summary.keySet().sorted().joinToString(" ") { "$it=" + summary.getLong(it) },
                    )
                },
            )
    }
}
