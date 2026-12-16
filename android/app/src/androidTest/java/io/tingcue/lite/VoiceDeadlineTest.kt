// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class VoiceDeadlineTest {
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()

    private fun audio(): Response {
        // 1 s audible PCM, local only. The URL is metadata for a synthetic response.
        val bytes = ByteArray(48000) { if (it % 2 == 0) 0 else if ((it / 48) % 2 == 0) 8 else -8 }
        return Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("ok")
            .body(bytes.toResponseBody("audio/pcm".toMediaType()))
            .build()
    }

    @Test
    fun expiredBeforeDispatchDoesNotRequestSpeech() {
        val attempts = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                attempts.incrementAndGet()
                audio()
            }
        val done = CountDownLatch(1)
        var reason: String? = null
        voice.speak("stale", { fail() }, expiresAt = SystemClock.elapsedRealtime() - 1) {
            reason = it
            done.countDown()
        }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals("expired", reason)
        assertEquals(0, attempts.get())
    }

    @Test
    fun waitingForVoiceIsCancelledAtDeadlineAndPlaybackCanOutliveIt() {
        val count = AtomicInteger()
        val starts = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, request ->
                if (count.incrementAndGet() == 1) {
                    val until = SystemClock.elapsedRealtime() + 2500
                    while (!request.cancelled && SystemClock.elapsedRealtime() < until) Thread
                        .sleep(10)
                    throw java.io.IOException("stalled")
                }
                audio()
            }
        val session = SessionVoice()
        val elapsed = SystemClock.elapsedRealtime()
        val trace = TurnDiagnostics(true, false).capture(1, 16000L, 0, false, 400)
        trace.show(org.json.JSONObject())
        val expired = CountDownLatch(1)
        voice.speak(
            "stalled",
            { starts.incrementAndGet() },
            metrics = trace.metrics,
            expiresAt = elapsed + 250,
            session = session,
        ) {
            trace.finished(it)
            expired.countDown()
        }
        assertTrue("request still running", expired.await(1500, TimeUnit.MILLISECONDS))
        assertEquals("EXPIRED", trace.result())
        assertEquals(0, starts.get())
        assertNull(session.find("stalled"))
        val completed = CountDownLatch(1)
        var error: String? = null
        voice.speak(
            "new",
            { starts.incrementAndGet() },
            expiresAt = SystemClock.elapsedRealtime() + 700,
            session = session,
        ) {
            error = it
            completed.countDown()
        }
        assertTrue(completed.await(4, TimeUnit.SECONDS))
        assertNull(error)
        assertEquals(2, count.get())
        assertEquals(1, starts.get())
        assertNotNull(session.find("new"))
        session.close()
    }

    // Hold the second network read. No speaker or real provider required.
    private fun stalledAfter(bytes: Int, wait: () -> Unit): Response {
        val first = Buffer().write(ByteArray(bytes) { if (it % 2 == 0) 0 else 8 })
        val source =
            object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!first.exhausted()) return first.read(sink, byteCount)
                    wait()
                    return -1
                }

                override fun timeout() = Timeout.NONE

                override fun close() {}
            }
        return audio().newBuilder().body(source.buffer().asResponseBody()).build()
    }

    @Test
    fun oneSampleCannotDisableTheStartupDeadline() {
        val reads = CountDownLatch(1)
        val starts = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, request ->
                stalledAfter(2) {
                    reads.countDown()
                    val until = SystemClock.elapsedRealtime() + 2200
                    while (!request.cancelled && SystemClock.elapsedRealtime() < until) Thread
                        .sleep(10)
                    throw java.io.IOException("stalled")
                }
            }
        val done = CountDownLatch(1)
        val session = SessionVoice()
        val trace = TurnDiagnostics(true, false).capture(1, 16000L, 0, false, 400)
        trace.show(org.json.JSONObject())
        var error: String? = null
        voice.speak(
            "partial",
            { starts.incrementAndGet() },
            metrics = trace.metrics,
            expiresAt = SystemClock.elapsedRealtime() + 550,
            session = session,
        ) {
            error = it
            done.countDown()
        }
        assertTrue(reads.await(1, TimeUnit.SECONDS))
        assertTrue(
            "stream stayed open after a single sample",
            done.await(1200, TimeUnit.MILLISECONDS),
        )
        assertEquals("expired", error)
        assertEquals(0, starts.get())
        assertNull(session.find("partial"))
        val times = trace.json().getJSONObject("timings")
        assertTrue(times.getLong("ttsStartExpiredMs") >= times.getLong("ttsFirstWriteMs"))
        assertFalse(times.has("ttsStartMs"))
    }

    @Test
    fun playbackIsReportedEvenWhileTheNextPacketIsBlocked() {
        val started = CountDownLatch(1)
        val count = AtomicInteger()
        val beforeEnd = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                val frames =
                    android.media.AudioTrack.getMinBufferSize(
                        24000,
                        android.media.AudioFormat.CHANNEL_OUT_MONO,
                        android.media.AudioFormat.ENCODING_PCM_FLOAT,
                    ) / 4
                stalledAfter(frames * 2) {
                    if (started.await(850, TimeUnit.MILLISECONDS)) beforeEnd.incrementAndGet()
                }
            }
        val done = CountDownLatch(1)
        var error: String? = null
        voice.speak(
            "progress",
            {
                count.incrementAndGet()
                started.countDown()
            },
            expiresAt = SystemClock.elapsedRealtime() + 1500,
        ) {
            error = it
            done.countDown()
        }
        assertTrue(done.await(4, TimeUnit.SECONDS))
        assertNull(error)
        assertEquals("missed startup during network read", 1, beforeEnd.get())
        assertEquals(1, count.get())
    }

    @Test
    fun sustainedSpeechRevokesBlockedVoiceAndOnlyTheNextCueStarts() {
        val pending = CountDownLatch(1)
        val starts = mutableListOf<String>()
        val finishes = mutableListOf<String>()
        val requests = AtomicInteger()
        val stopped = AtomicInteger()
        val session = SessionVoice()
        val voice =
            DeepSeekSpeech(attrs) { _, request ->
                if (requests.incrementAndGet() == 1) {
                    pending.countDown()
                    val until = SystemClock.elapsedRealtime() + 2500
                    while (!request.cancelled && SystemClock.elapsedRealtime() < until) Thread
                        .sleep(8)
                }
                audio()
            }
        val log = TurnDiagnostics(true, false)
        val retired = mutableListOf<Int>()
        val floor =
            LiveFloor(
                log,
                { retired.add(it) },
                {
                    stopped.incrementAndGet()
                    voice.stop()
                },
            )
        val old = log.capture(1, 16000, 0, false, 400)
        old.screened(TurnAction.REPLY, 8, true, false, 510)
        floor.screened(1, TurnAction.REPLY)
        log.show(1, obj())
        val done = CountDownLatch(1)
        try {
            voice.speak("old", { starts.add("old") }, session = session) { finishes.add("old") }
            assertTrue(pending.await(1, TimeUnit.SECONDS))
            floor.screened(2, TurnAction.DROP)
            floor.screened(3, TurnAction.BACKGROUND)
            assertEquals(0, stopped.get())
            assertTrue(floor.permits(1))
            floor.speaking(4)
            assertFalse(floor.permits(1))
            assertEquals("YIELDED", old.result())
            val fresh = log.capture(4, 16000, 0, false, 400)
            fresh.screened(TurnAction.REPLY, 9, true, false, 500)
            floor.screened(4, TurnAction.REPLY)
            assertTrue(floor.permits(4))
            log.show(4, obj())
            voice.speak("new", { starts.add("new") }, session = session) {
                finishes.add(it ?: "ok")
                done.countDown()
            }
            floor.screened(1, TurnAction.REPLY)
            floor.speaking(4)
            assertTrue(done.await(4, TimeUnit.SECONDS))
            assertEquals(listOf(1, 4), retired)
            assertEquals(1, stopped.get())
            assertEquals(2, requests.get())
            assertEquals(listOf("new"), starts)
            assertEquals(listOf("ok"), finishes)
            assertNull(session.find("old"))
            assertNotNull(session.find("new"))
        } finally {
            voice.stop()
            session.close()
        }
    }

    @Test
    fun interruptedStreamNeverBecomesACompleteReplayAndNextCueCanPlay() {
        val log = TurnDiagnostics(true, false)
        val cache = SessionVoice()
        val requests = AtomicInteger()
        val started = CountDownLatch(1)
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                if (requests.incrementAndGet() == 1) {
                    stalledAfter(24000) {
                        started.await(1, TimeUnit.SECONDS)
                        throw java.net.SocketException("private endpoint")
                    }
                } else audio()
            }
        try {
            fun play(n: Int, text: String): TurnDiagnostics.Trace {
                val trace = log.capture(n, 16000, 0, false, 400)
                trace.screened(TurnAction.REPLY, 10, true, false, 450)
                log.show(n, obj())
                val done = CountDownLatch(1)
                voice.speak(
                    text,
                    {
                        trace.started(it)
                        started.countDown()
                    },
                    metrics = trace.metrics,
                    expiresAt = SystemClock.elapsedRealtime() + 2000,
                    session = cache,
                ) {
                    trace.finished(it)
                    done.countDown()
                }
                assertTrue(done.await(4, TimeUnit.SECONDS))
                return trace
            }
            val interrupted = play(1, "first")
            assertEquals(0L, started.count)
            assertEquals("SYNTHESIS_FAILED", interrupted.result())
            assertEquals("voiceNetwork", interrupted.voiceIssue)
            assertNull(cache.find("first"))
            assertEquals(1, requests.get())
            assertEquals("PLAYED", play(2, "next").result())
            assertNotNull(cache.find("next"))
            assertNull(cache.find("first"))
            assertEquals(2, requests.get())
            assertFalse(log.report().toString().contains("private"))
        } finally {
            voice.stop()
            cache.close()
        }
    }

    @Test
    fun failedSynthesisDoesNotReportADeviceErrorOrExposeProviderDetails() {
        val failures =
            listOf(
                IllegalStateException("noKey") to "noKey",
                java.io.IOException("keyDenied") to "keyDenied",
                java.io.IOException("balance") to "balance",
                java.io.IOException("busy") to "busy",
                java.net.UnknownHostException("private endpoint") to "voiceNetwork",
                java.net.SocketTimeoutException("private timeout") to "voiceNetwork",
                java.io.IOException("private request") to "voiceFailed",
                IllegalStateException("audioFailed") to "audioFailed",
            )
        val calls = AtomicInteger()
        val starts = AtomicInteger()
        val voice = DeepSeekSpeech(attrs) { _, _ -> throw failures[calls.getAndIncrement()].first }
        val log = TurnDiagnostics(true, false)
        for ((index, pair) in failures.withIndex()) {
            val number = index + 1
            val trace = log.capture(number, 16000, 0, false, 400)
            trace.screened(TurnAction.REPLY, 8, true, false, 500)
            log.show(number, obj())
            val done = CountDownLatch(1)
            var reason: String? = null
            voice.speak("private reply", { starts.incrementAndGet() }, metrics = trace.metrics) {
                reason = it
                done.countDown()
            }
            assertTrue(done.await(1, TimeUnit.SECONDS))
            assertEquals(pair.second, reason)
            trace.finished(reason)
            assertEquals(
                if (reason == "audioFailed") "PLAYBACK_FAILED" else "SYNTHESIS_FAILED",
                trace.result(),
            )
            assertEquals(
                reason?.takeUnless { it == "voiceFailed" || it == "audioFailed" },
                trace.voiceIssue,
            )
            assertFalse(trace.json().toString().contains("private"))
            assertEquals(number, calls.get())
            assertEquals(0, starts.get())
        }
    }
}
