// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class RealtimeHandoffTest {
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()

    // Withhold EOF to exercise authorization independently of the network reader.
    private fun stream(end: () -> Unit = {}): Response {
        val pcm = Buffer().write(ByteArray(24000) { 8 })
        val source =
            object : okio.Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!pcm.exhausted()) return pcm.read(sink, byteCount)
                    end()
                    return -1
                }

                override fun close() {}

                override fun timeout() = Timeout.NONE
            }
        return Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("ok")
            .body(source.buffer().asResponseBody())
            .build()
    }

    @Test
    fun revokedDuringReadAfterStartStopsWithoutWaitingForEof() {
        val allowed = AtomicBoolean(true)
        val started = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val voice =
            DeepSeekSpeech(attrs) { _, request ->
                stream {
                    blocked.countDown()
                    while (!request.cancelled && !release.await(10, TimeUnit.MILLISECONDS)) Unit
                    if (request.cancelled) cancelled.countDown()
                }
            }
        try {
            voice.speak("已批准", { started.countDown() }, authorized = allowed::get) {}
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(blocked.await(2, TimeUnit.SECONDS))
            allowed.set(false)
            assertTrue(cancelled.await(500, TimeUnit.MILLISECONDS))
            assertFalse(voice.isPlaying())
        } finally {
            release.countDown()
            voice.stop()
        }
    }

    @Test
    fun oldCallbackAfterReplacementOrStopCannotTakeBackTheOutput() {
        val calls = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                calls.incrementAndGet()
                stream()
            }
        val old = TurnMetrics(0)
        val fresh = TurnMetrics(0)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val stale = AtomicInteger()
        fun replay() =
            voice.speak("原话", { stale.incrementAndGet() }, metrics = old) {
                stale.incrementAndGet()
            }
        try {
            voice.speak("原话", { started.countDown() }, metrics = old) {}
            assertTrue(started.await(2, TimeUnit.SECONDS))
            voice.speak("新回答", {}, metrics = fresh) { if (it == null) finished.countDown() }
            replay()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            voice.stop()
            replay()
            Thread.sleep(100)
            assertEquals(2, calls.get())
            assertEquals(0, stale.get())
        } finally {
            voice.stop()
        }
    }

    @Test
    fun stoppedOrDisconnectedBeforeFirstPacketDoesNotPlay() {
        for (stop in listOf(true, false)) {
            val gate = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val starts = AtomicInteger()
            val voice =
                DeepSeekSpeech(attrs) { _, _ ->
                    entered.countDown()
                    gate.await(2, TimeUnit.SECONDS)
                    returned.countDown()
                    if (!stop) throw java.net.SocketException()
                    stream()
                }
            try {
                voice.speak("旧回答", { starts.incrementAndGet() }) {}
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                if (stop) voice.stop()
                gate.countDown()
                assertTrue(returned.await(1, TimeUnit.SECONDS))
                Thread.sleep(100)
                assertFalse(voice.isPlaying())
                assertEquals(0, starts.get())
            } finally {
                gate.countDown()
                voice.stop()
            }
        }
    }

    @Test
    fun completedAmbiguousBudgetDoesNotQueueForAnUploadThatCannotRun() {
        val early = EarlyTranscript(Executor { it.run() }) { _, _ -> "预算只剩一万，怎么选？" }
        early.frame(3200, 48000, true) { ByteArray(96000) { 1 } }
        val ticket = requireNotNull(early.take(false))
        assertEquals(EarlyTranscript.Ticket.Dispatch.SCREEN, ticket.dispatch(Runnable { fail() }))
        assertTrue(BudgetCheck.unknown in BudgetCheck.reconcile(ticket.result(), null))
    }

    @Test
    fun unsentSpeechEscapesSaturatedWorkersOnce() {
        val pool = liveWorkers(2)
        val occupied = CountDownLatch(3)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val sent = AtomicInteger()
        val failures = AtomicInteger()
        try {
            repeat(3) {
                pool.execute {
                    occupied.countDown()
                    release.await(4, TimeUnit.SECONDS)
                }
            }
            assertTrue(occupied.await(1, TimeUnit.SECONDS))
            val work = TranscriptWork(TranscriptLimits()) { _, _ -> failures.incrementAndGet() }
            TranscriptQueue(pool, TurnStage.ASR).execute(work) {
                sent.incrementAndGet()
                work.finish()
                done.countDown()
            }
            assertTrue(done.await(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS))
        }
        assertEquals(1, sent.get())
        assertEquals(0, failures.get())
    }

    @Test
    fun changedLanguageAndWithdrawnLineCannotMatchAnOffer() {
        val bank = PreparedVoice()
        val source = Source("doc", "安排", "路演安排在周二。", 1, 0, updated = 1L)
        val quotes = PreparedVoice.quotes(source, "zh")
        bank.warmQuotes(bank.clear(), listOf(quotes.single().ticket), quotes) { _, _ ->
            ByteArray(9600) { 16 }
        }
        val input = obj("question" to "路演哪天？", "lang" to "zh")
        val lines = bank.candidates(input, listOf(source))
        assertNotNull(bank.match(source.text, lines))
        assertTrue(bank.candidates(input.put("lang", "en"), listOf(source)).isEmpty())
        lines.single().withdraw()
        assertNull(bank.match(source.text, lines))
    }

    @Test
    fun latencyRetainsFailedStagesAndUnknownConnections() {
        val t =
            obj(
                "confirmedMs" to 400,
                "asrDoneMs" to 610,
                "decisionReadyMs" to 830,
                "preparedOfferMs" to 620,
                "ttsRequestMs" to 860,
            )
        val row =
            obj(
                "timings" to t,
                "requests" to obj("tts" to 1),
                "result" to "EXPIRED",
                "transport" to
                    obj(
                        "asr" to obj("connectAttempted" to true, "firstTrackedCall" to true),
                        "tts" to obj("connectAttempted" to false),
                    ),
            )
        val detail = TurnLatency.describe(row)
        assertEquals(610, detail.getInt("inputReadyMs"))
        assertEquals(220, detail.getInt("inputToDecisionMs"))
        assertEquals("miss", detail.getString("preparedLookup"))
        assertEquals("connect", detail.getString("asrConnection"))
        assertTrue(detail.getBoolean("asrWasFirstTrackedCall"))
        assertEquals("pooled", detail.getString("ttsConnection"))
        assertFalse(detail.has("criticalPath"))
        t.put("asrDoneMs", -20)
        row.remove("transport")
        assertEquals(400, TurnLatency.describe(row).getInt("inputReadyMs"))
        assertEquals("unknown", TurnLatency.describe(row).getString("asrConnection"))
    }

    @Test
    fun withdrawingAnUnfinishedOfferStopsTheFallbackStream() {
        val line = PreparedVoice.Line("哪天？", "访谈周二。", "访谈周二。", Source("id", "安排", "访谈周二。", 1, 0))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val starts = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, request ->
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                if (request.cancelled) cancelled.countDown()
                stream()
            }
        try {
            voice.speak(line.answer, { starts.incrementAndGet() }, offer = line) {
                if (it == "expired") done.countDown()
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            line.withdraw()
            assertTrue(done.await(1, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(cancelled.await(1, TimeUnit.SECONDS))
            assertEquals(0, starts.get())
        } finally {
            release.countDown()
            voice.stop()
        }
    }

    @Test
    fun aRouteHoldMustNotTransferSpeechToTheRecoveryWorker() {
        val pool = liveWorkers(2)
        val route = TranscriptRoute()
        val release = CountDownLatch(1)
        val occupied = CountDownLatch(3)
        val done = CountDownLatch(1)
        try {
            repeat(3) {
                pool.execute {
                    occupied.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
            }
            assertTrue(occupied.await(1, TimeUnit.SECONDS))
            val work = TranscriptWork(TranscriptLimits()) { _, _ -> fail() }
            TranscriptQueue(pool, TurnStage.ASR, route).execute(work) {
                work.finish()
                done.countDown()
            }
            route.lost()
            assertFalse(done.await(450, TimeUnit.MILLISECONDS))
            route.available()
            release.countDown()
            assertTrue(done.await(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdown()
        }
    }

    @Test
    fun aPreviouslyMatchedClipCannotBePassedToAnotherTurn() {
        val source = Source("doc", "安排", "路演安排在周二。", 1, 0, updated = 1L)
        val bank = PreparedVoice()
        val quotes = PreparedVoice.quotes(source, "zh")
        bank.warmQuotes(bank.clear(), listOf(quotes.single().ticket), quotes) { _, _ ->
            ByteArray(9600) { 16 }
        }
        val first = TurnMetrics(0)
        val second = TurnMetrics(0)
        val input = obj("question" to "路演哪天？")
        val old = bank.candidates(input, listOf(source), first)
        val current = bank.candidates(input, listOf(source), second)
        val clip = checkNotNull(bank.match(source.text, old))
        val starts = AtomicInteger()
        val done = CountDownLatch(1)
        val voice = DeepSeekSpeech(attrs) { _, _ -> error("unexpected synthesis") }
        try {
            voice.speak(
                source.text,
                { starts.incrementAndGet() },
                metrics = second,
                prepared = clip,
            ) {
                if (it == "expired") done.countDown()
            }
            assertTrue(done.await(1, TimeUnit.SECONDS))
            assertEquals(0, starts.get())
            assertNotNull(bank.match(source.text, current))
            val token = Generation()
            assertNull(bank.pickup(source.text, old, token, Long.MAX_VALUE, second))
            assertTrue(token.cancelled)
            bank.clear()
            assertTrue(current.single().withdrawn)
            assertTrue(clip.line.withdrawn)
        } finally {
            voice.stop()
        }
    }

    @Test
    fun reviewedDraftCannotCrossScenesLanguagesOrSourceRevisions() {
        val cache = PreparedVoice()
        val lines = listOf("先核对退货数量。", "再核对退款金额。")
        val source = Source("doc", "核对", lines.joinToString(""), 1, 0, updated = 2)
        val draft =
            obj(
                "questions" to
                    jsonList(
                        lines.map {
                            obj("text" to "怎么核对？", "answer" to it, "quote" to it, "source" to 1)
                        }
                    )
            )
        val id =
            cache
                .register(cache.clear(), draft, listOf(source), language = "zh", scene = "briefing")
                .getString("draftId")
        cache.confirm(id) { _, _ -> ByteArray(9600) { 16 } }
        val data = obj("question" to "怎么核对？", "scene" to "briefing")
        fun offers(lang: String, doc: Source = source) =
            cache.candidates(data, listOf(doc), language = lang)
        assertEquals(2, offers("zh").size)
        assertTrue(offers("en").isEmpty())
        assertFalse(data.has("prepared"))
        assertTrue(offers("zh", source.copy(updated = 3)).isEmpty())
        data.put("scene", "speech")
        assertTrue(offers("zh").isEmpty())
    }
}
