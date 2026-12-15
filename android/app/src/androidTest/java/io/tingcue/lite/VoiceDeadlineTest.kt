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
}
