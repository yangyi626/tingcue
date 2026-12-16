// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LivePipelineTest {
    private val inline = Executor { it.run() }
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    // Use a clock in samples. Only the request can move, never the decision boundary.
    @Test
    fun shortTurnOverlapsTheLastSevenFramesWithoutTrimmingSpeech() {
        for (held in listOf(0, 2, 3, 4)) {
            val speech = ByteArray(19200 * 2) { 12 }
            val span = speech.size / 2 + held * 640
            var sent = -1
            var calls = 0
            val early =
                EarlyTranscript(inline) { bytes, _ ->
                    calls++
                    assertArrayEquals(asrInput(speech + ByteArray(12800)), bytes)
                    "哪天交付"
                }
            for (n in 1..10) {
                early.frame(
                    n * 640,
                    span + n * 640,
                    true,
                    true,
                    (held + n) * 640,
                    (held + n - 1) * 640,
                    ShortArray(640),
                ) {
                    sent = n * 40
                    speech + ByteArray(1280 * (n + held))
                }
            }
            val ticket = requireNotNull(early.take(false))
            assertEquals("哪天交付", ticket.result())
            assertEquals(1, calls)
            assertEquals((280 - held * 40).coerceIn(120, 200), sent)
        }
    }

    @Test
    fun resumedSoftSampleCancelsFasterUpload() {
        val early = EarlyTranscript(inline) { _, _ -> "明天" }
        early.frame(1920, 24000, true, true, 4480, 3840, ShortArray(640)) { ByteArray(40000) }
        early.frame(2560, 24640, true, true, 0, 4480, ShortArray(640).apply { this[300] = 1 }) {
            error("duplicate")
        }
        assertTrue(requireNotNull(early.take(false)).token.cancelled)
    }

    @Test
    fun reconnectOnlyBeforeAudioIsSentAndPublishExactlyOnce() {
        val client = okhttp3.OkHttpClient()
        val call = client.newCall(okhttp3.Request.Builder().url("https://example.invalid/").build())
        val name = "qa-reconnect-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            for (mode in listOf("retry", "sent", "noTiming", "twice", "auth", "cancelled")) {
                var attempts = 0
                val failures = mutableListOf<String?>()
                val results = mutableListOf<TurnAction>()
                val metrics = TurnMetrics(SystemClock.elapsedRealtime())
                val pipe =
                    CloudTranscript(
                        db,
                        db.start("", "zh"),
                        inline,
                        inline,
                        inline,
                        { bytes, token ->
                            attempts++
                            assertArrayEquals(byteArrayOf(1, 0), bytes)
                            if (mode != "noTiming") token.timing.callStart(call)
                            if (mode == "sent") token.timing.requestBodyStart(call)
                            if (mode == "auth") throw java.io.IOException("keyDenied")
                            if (mode == "cancelled") token.cancel()
                            if (attempts == 1 || mode == "twice")
                                throw java.net.SocketException("reset")
                            "周几交"
                        },
                        {},
                    )
                pipe.appendRoom(
                    "",
                    byteArrayOf(1, 0),
                    null,
                    { TurnAction.REPLY },
                    { failures.add(it) },
                    metrics = metrics,
                    liveTurn = 1,
                ) { _, _, action ->
                    results.add(action)
                }
                pipe.close()
                val retry = mode == "retry" || mode == "twice"
                assertEquals(mode, if (retry) 2 else 1, attempts)
                assertEquals(
                    listOf(if (mode == "retry") TurnAction.REPLY else TurnAction.DROP),
                    results,
                )
                assertEquals(if (mode == "retry") 0 else 1, failures.size)
                val report = metrics.appendTo(obj("timings" to obj()))
                assertEquals(attempts, report.getJSONObject("requests").getInt("asr"))
                assertEquals(retry, report.getJSONObject("timings").has("asrReconnectMs"))
                assertFalse(report.toString().contains("周几交"))
            }
            var now = 1L
            val timeout = TransportTiming { now }
            timeout.callStart(call)
            now += 1201L
            assertFalse(timeout.disconnectedBeforeUpload(java.net.SocketException()))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun unpunctuatedFollowupsGetOneReviewOnly() {
        for (question in
            listOf("试点报告周几交", "下次评审是哪天", "到底谁负责验收", "预算还剩几万", "会议几点开始", "应该由谁来对接", "这个问题怎么解决")) {
            var calls = 0
            val action =
                ReplyReview.decide(question, TurnAction.NOTE) {
                    calls++
                    TurnAction.REPLY
                }
            assertEquals(question, TurnAction.REPLY, action)
            assertEquals(1, calls)
            assertEquals(
                TurnAction.NOTE,
                ReplyReview.decide(question, TurnAction.NOTE) { TurnAction.NOTE },
            )
            assertEquals(
                TurnAction.DROP,
                ReplyReview.decide(question, TurnAction.DROP) { error("dropped") },
            )
        }
        assertEquals(
            TurnAction.NOTE,
            ReplyReview.decide("先做什么？我建议先确定谁负责验收。", TurnAction.REPLY) {
                throw AssertionError("self answer")
            },
        )
        for (text in
            listOf("我建议先确定谁负责验收。", "王经理，报告周几交", "周几交我觉得明天就行", "周几交，先别回答", "周五交报告", "下周开会", "收到")) {
            assertEquals(
                text,
                TurnAction.NOTE,
                ReplyReview.decide(text, TurnAction.NOTE) {
                    throw AssertionError("unexpected review")
                },
            )
        }
    }

    @Test
    fun quickDisconnectAllowsFreshDecisionOnlyWithinBudget() {
        val metrics = TurnMetrics(500) { 900 }
        assertNull(LiveDecision.attempt(metrics) { throw java.net.SocketException("reset") })
        assertEquals("NETWORK", metrics.failure(TurnStage.SCREEN))
        assertThrows(java.net.SocketException::class.java) {
            LiveDecision.attempt(TurnMetrics(500) { 3001 }) { throw java.net.SocketException() }
        }
        for (reason in listOf("busy", "keyDenied", "balance")) assertThrows(
            java.io.IOException::class.java
        ) {
            LiveDecision.attempt(metrics) { throw java.io.IOException(reason) }
        }
    }

    @Test fun twoSlowUploadsDoNotBlockShortFollowup() = stalledPair(false)

    @Test fun twoSlowDecisionsDoNotBlockShortFollowup() = stalledPair(true)

    private fun stalledPair(screening: Boolean) {
        val name = "qa-live-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        val pool = liveWorkers(if (screening) 4 else 2)
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val main = LinkedBlockingQueue<Runnable>()
        val visible = mutableListOf<String>()
        var archives = 0
        val texts = listOf("项目试点", "周三评审", "谁负责验收")
        fun hold() {
            entered.countDown()
            check(release.await(4, TimeUnit.SECONDS))
        }
        try {
            val pipe =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    if (screening) inline else pool,
                    Executor { main.add(it) },
                    { pcm, _ ->
                        val i = pcm[0].toInt() - 1
                        if (!screening && i < 2) hold()
                        texts[i]
                    },
                    { archives++ },
                    if (screening) pool else inline,
                )
            fun send(i: Int) {
                pipe.appendRoom(
                    "",
                    byteArrayOf(i.toByte(), 0),
                    null,
                    {
                        if (screening && it != texts.last()) hold()
                        if (it == texts.last()) TurnAction.REPLY else TurnAction.NOTE
                    },
                    { fail("unexpected loss") },
                    liveTurn = i,
                ) { text, _, _ ->
                    visible.add(text)
                }
            }
            send(1)
            send(2)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val start = SystemClock.elapsedRealtime()
            send(3)
            pipe.close()
            val answer = main.poll(700, TimeUnit.MILLISECONDS)
            android.util.Log.i(
                "TingCueBench",
                "screening=$screening waitMs=" +
                    (SystemClock.elapsedRealtime() - start) +
                    " ready=" +
                    (answer != null),
            )
            assertNotNull("third turn stalled", answer)
            answer!!.run()
            assertEquals(listOf(texts.last()), visible)
            assertEquals(0, archives)
            release.countDown()
            repeat(2) { requireNotNull(main.poll(2, TimeUnit.SECONDS)).run() }
            assertEquals(1, archives)
            assertEquals(texts.joinToString("\n"), db.pending().single().text)
            assertTrue(main.isEmpty())
        } finally {
            release.countDown()
            pool.shutdownNow()
            pool.awaitTermination(3, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
