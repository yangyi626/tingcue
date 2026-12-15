// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class QuotePickupTest {
    private val source = Source("doc", "访谈", "访谈安排在周一。", 1, 0, "蓝鹭", 3)
    private val cache = PreparedVoice()
    private val quotes = PreparedVoice.quotes(source, "zh")
    private val line = quotes.first().line
    private val audio = ByteArray(9600) { 16 }
    private val now
        get() = SystemClock.elapsedRealtime()

    private val metrics = TurnMetrics(now)

    private fun times() = metrics.appendTo(obj("timings" to obj())).getJSONObject("timings")

    private val release = CountDownLatch(1)
    private val calls = AtomicInteger()
    private val speech =
        DeepSeekSpeech(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()) {
            _,
            _ ->
            calls.incrementAndGet()
            throw java.io.IOException("simulated failure")
        }

    private fun rendering(receiving: Boolean = true, check: (List<PreparedVoice.Line>) -> Unit) {
        val started = CountDownLatch(1)
        val task = FutureTask {
            cache.warmQuotes(cache.clear(), listOf(quotes.first().ticket), quotes) { _, token ->
                token.receivingAudio = receiving
                started.countDown()
                require(release.await(5, TimeUnit.SECONDS))
                audio
            }
        }
        Thread(task).start()
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val offered = cache.candidates(obj("question" to "访谈安排在哪天？"), listOf(source), metrics)
            assertEquals(listOf(line), offered)
            check(offered)
        } finally {
            release.countDown()
            task.get(2, TimeUnit.SECONDS)
            speech.stop()
        }
    }

    private fun waitForPickup() {
        val timeout = now + 1000
        while (!times().has("quoteWaitMs") && now < timeout) Thread.sleep(1)
        assertTrue(times().has("quoteWaitMs"))
    }

    @Test
    fun finishedWhileQueuedUsesOneCompleteClipWithoutAnotherRequest() = rendering { offered ->
        val done = CountDownLatch(1)
        var error: String? = "pending"
        var elapsed = -1L
        val start = now
        speech.speak(
            line.answer,
            { elapsed = now - start },
            metrics = metrics,
            pickup = { request, until ->
                cache.pickup(line.answer, offered, request, until, metrics)
            },
        ) {
            error = it
            done.countDown()
        }
        waitForPickup()
        Thread.sleep(15)
        release.countDown()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertNull(error)
        assertEquals(0, calls.get())
        val t = times()
        assertTrue(t.has("preparedVoiceMs"))
        assertFalse(t.has("ttsRequestMs"))
        assertTrue(elapsed >= 0)
        val wait = t.getLong("quoteResumeMs") - t.getLong("quoteWaitMs")
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(
                2,
                Bundle().apply {
                    putString("stream", " quotePickupMs=$wait submitToPlayerMs=$elapsed ")
                },
            )
    }

    @Test
    fun noPayloadOrDifferentOfferDoesNotWait() =
        rendering(false) { offered ->
            assertNull(cache.pickup(line.answer, offered, Generation(), now + 1000, metrics))
            assertFalse(times().has("quoteWaitMs"))
        }

    @Test
    fun exactRevisionAndDeadlineRequired() = rendering { offered ->
        val other = listOf(line.copy(source = source.copy(updated = 4)))
        assertNull(cache.pickup(line.answer, other, Generation(), now + 1000, metrics))
        assertNull(cache.pickup("取消" + line.answer, offered, Generation(), now + 1000, metrics))
        assertNull(cache.pickup(line.answer, offered, Generation(), now - 1, metrics))
        assertFalse(times().has("quoteWaitMs"))
    }

    @Test
    fun stalledBodyFallsBackOnceWithoutPlayingPartialAudio() = rendering { offered ->
        val done = CountDownLatch(1)
        var problem: String? = null
        speech.speak(
            line.answer,
            { fail() },
            metrics = metrics,
            pickup = { request, until ->
                cache.pickup(line.answer, offered, request, until, metrics)
            },
        ) {
            problem = it
            done.countDown()
        }
        assertTrue(done.await(1, TimeUnit.SECONDS))
        assertEquals(1, calls.get())
        assertEquals("voiceFailed", problem)
        assertTrue(times().has("quoteResumeMs"))
        assertTrue(times().has("ttsRequestMs"))
        assertFalse(times().has("preparedVoiceMs"))
    }

    @Test
    fun clearingSourceDuringWaitSuppressesFallbackAndLateAudio() = rendering { offered ->
        val done = CountDownLatch(1)
        var problem: String? = null
        speech.speak(
            line.answer,
            { fail() },
            metrics = metrics,
            pickup = { request, until ->
                cache.pickup(line.answer, offered, request, until, metrics)
            },
        ) {
            problem = it
            done.countDown()
        }
        waitForPickup()
        cache.clear()
        assertTrue(done.await(1, TimeUnit.SECONDS))
        assertEquals("expired", problem)
        assertEquals(0, calls.get())
    }

    @Test
    fun replacementCancelsPickupWithoutDispatchingAnOldRequest() = rendering { offered ->
        val late = AtomicInteger()
        val resumed = CountDownLatch(1)
        speech.speak(
            line.answer,
            { late.incrementAndGet() },
            metrics = metrics,
            pickup = { request, until ->
                cache.pickup(line.answer, offered, request, until, metrics).also {
                    resumed.countDown()
                }
            },
        ) {
            late.incrementAndGet()
        }
        waitForPickup()
        speech.stop()
        assertTrue(resumed.await(1, TimeUnit.SECONDS))
        assertEquals(0, calls.get())
        assertEquals(0, late.get())
    }
}
