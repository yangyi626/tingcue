// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in. Actual AudioTrack and session cache with deterministic local PCM, no cloud. */
internal class LiveSkillAudioTest : LiveSkillsFixture() {
    private fun CountDownLatch.awaitDone() = assertTrue(await(5, TimeUnit.SECONDS))

    private fun optedIn() =
        assumeTrue(InstrumentationRegistry.getArguments().getString("methodAudio") == "1")

    @Test
    fun cancelInSynthesisInQueueAndAfterAudioBegins() {
        optedIn()
        for (phase in listOf("synthesis", "queued", "playing")) {
            val ready = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val starts = AtomicInteger()
            val calls = AtomicInteger()
            val choice = session().choose(data(), metrics(), true)!!
            choice.checked(hit.method)
            val player =
                DeepSeekSpeech(testSkillOutput) { text, _ ->
                    if (text == hit.method) {
                        calls.incrementAndGet()
                        if (phase == "synthesis") {
                            ready.countDown()
                            release.awaitDone()
                        }
                    }
                    testSkillAudio(if (phase == "playing" && text == hit.method) 144000 else 9600)
                }
            try {
                player.speak(
                    hit.method,
                    {
                        starts.incrementAndGet()
                        if (phase == "playing") ready.countDown()
                    },
                    session = choice.voice,
                    authorized = choice::current,
                    pickup =
                        if (phase == "queued") {
                            { _, _ ->
                                ready.countDown()
                                release.awaitDone()
                                null
                            }
                        } else null,
                ) {
                    finished.countDown()
                }
                ready.awaitDone()
                epoch.incrementAndGet()
                player.stop()
                release.countDown()
                assertFalse(choice.current())
                assertFalse(player.isPlaying())
                val ok = CountDownLatch(1)
                val next = CountDownLatch(1)
                player.speak("普通下一句", { ok.countDown() }) { next.countDown() }
                next.awaitDone()
                ok.awaitDone()
                assertEquals(if (phase == "playing") 1 else 0, starts.get())
                assertEquals(if (phase == "queued") 0 else 1, calls.get())
                assertNull(choice.voice.find(hit.method))
                assertEquals(1L, finished.count)
                send("METHOD_CANCEL", "$phase,${calls.get()},${starts.get()},0,1")
            } finally {
                release.countDown()
                player.stop()
            }
        }
    }

    @Test
    fun thirtyPairedFreshAndReusedResponses() {
        optedIn()
        val fence = ContextFence()
        // Both arms utter the same approved line. Alternate order, always seed before reuse.
        val replies =
            (1..30).flatMap { round ->
                (0..1).flatMap {
                    (0..1).map { if ((it + round) % 2 == 0) "REPLY|[M]" else "REPLY|${hit.method}" }
                }
            }
        val calls = AtomicInteger()
        val player =
            DeepSeekSpeech(testSkillOutput) { _, _ ->
                calls.incrementAndGet()
                testSkillAudio()
            }
        val deltas = listOf(mutableListOf<Long>(), mutableListOf<Long>())
        var count = 0
        try {
            withAnswerStream(replies, { count++ }) { agent ->
                for (round in 1..30) {
                    val current = session()
                    val ordinary = SessionVoice()
                    val q = listOf("能如期交付吗？", "这周能上线吗？", "我们能按期发布吗？")[round % 3]
                    for (reuse in 0..1) {
                        val elapsed = LongArray(2)
                        for (order in 0..1) {
                            val which = (order + round) % 2
                            val control = which == 1
                            val before = calls.get()
                            val metric = metrics()
                            val input = data(q)
                            val started = CountDownLatch(1)
                            val done = CountDownLatch(1)
                            var error: String? = "missing"
                            var first = 0L
                            val clock = System.nanoTime()
                            val choice =
                                if (control) null
                                else checkNotNull(current.choose(input, metric, true))
                            val result =
                                checkNotNull(
                                    fence.decide(
                                        fence.version,
                                        agent,
                                        input,
                                        "zh",
                                        metric,
                                        emptyList(),
                                        choice,
                                    )
                                )
                            assertEquals(TurnAction.REPLY, result.action)
                            val text =
                                checkNotNull(
                                    CueEvidence.review(result.sentence, input, "zh", metric, true)
                                )
                            assertEquals(hit.method, text)
                            choice?.checked(text)
                            val bank = choice?.voice ?: ordinary
                            val hitBefore = bank.find(text) != null
                            val startMs = SystemClock.elapsedRealtime()
                            elapsed[which] = (System.nanoTime() - clock) / 1000
                            assertEquals(reuse == 1, hitBefore)
                            player.speak(
                                text,
                                {
                                    first = SystemClock.elapsedRealtime() - startMs
                                    choice?.started {}
                                    started.countDown()
                                },
                                session = bank,
                                metrics = metric,
                                authorized = { choice?.current() != false },
                            ) {
                                error = it
                                done.countDown()
                            }
                            done.awaitDone()
                            assertNull(error)
                            started.awaitDone()
                            assertEquals(1 - reuse, calls.get() - before)
                            assertNotNull(bank.find(text))
                            val report = metric.appendTo(obj("timings" to obj()))
                            val local = report.getJSONObject("timings").optLong("methodMatchUs")
                            assertEquals(!control, report.toString().contains("PLAYED"))
                            send(
                                "METHOD_PERF",
                                "$round,$reuse,${if(control)"A" else "B"},${elapsed[which]},$local,$first,${calls.get()-before}",
                            )
                        }
                        deltas[reuse] += elapsed[0] - elapsed[1]
                    }
                    current.close()
                    ordinary.close()
                }
            }
            assertEquals(120, count)
            assertEquals(60, calls.get())
            for (series in deltas) assertTrue(series.sorted()[28] <= 150000L)
        } finally {
            player.stop()
        }
    }
}

internal val testSkillOutput =
    AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

internal fun testSkillAudio(size: Int = 9600) =
    Response.Builder()
        .request(Request.Builder().url("https://example.invalid/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("ok")
        .body(
            ByteArray(size) { i -> if (i % 2 == 0) 0 else if ((i / 48) % 2 == 0) 6 else -6 }
                .toResponseBody()
        )
        .build()
