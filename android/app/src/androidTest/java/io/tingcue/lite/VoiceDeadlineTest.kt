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
    fun clearingAMatchedQuoteBeforeAndDuringDispatchInvalidatesTheHandoff() {
        val bank = PreparedVoice()
        val source = Source("doc", "安排", "访谈安排在周一。", 1, 0, "蓝鹭", 1)
        val quotes = PreparedVoice.quotes(source, "zh")
        val calls = AtomicInteger()
        val starts = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                calls.incrementAndGet()
                audio()
            }
        for (before in listOf(true, false)) {
            bank.warmQuotes(bank.clear(), listOf(quotes.single().ticket), quotes) { _, _ ->
                ByteArray(9600) { 16 }
            }
            val options = bank.candidates(obj("question" to "访谈哪天？"), listOf(source))
            val clip = checkNotNull(bank.match(source.text, options))
            if (before) bank.clear()
            val done = CountDownLatch(1)
            var failure: String? = null
            voice.speak(
                source.text,
                { starts.incrementAndGet() },
                prepared = clip,
                onAudioReady = { _, _ -> bank.clear() },
            ) {
                failure = it
                done.countDown()
            }
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals("expired", failure)
            assertEquals(0, calls.get())
            assertEquals(0, starts.get())
        }
    }

    @Test
    fun aPartiallyReadSupersededCallCannotBlockTheNextCueOrPublishLateAudio() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val oldEvents = AtomicInteger()
        val newStarts = AtomicInteger()
        val bank = SessionVoice()
        val voice =
            DeepSeekSpeech(attrs) { text, _ ->
                if (text == "old")
                    stalledAfter(2) {
                        blocked.countDown()
                        // Simulate a transport slow to return from an already cancelled read.
                        try {
                            release.await(4, TimeUnit.SECONDS)
                        } finally {
                            closed.countDown()
                        }
                    }
                else audio()
            }
        try {
            voice.speak("old", { oldEvents.incrementAndGet() }, session = bank) {
                oldEvents.incrementAndGet()
            }
            assertTrue(blocked.await(2, TimeUnit.SECONDS))
            val started = CountDownLatch(1)
            val done = CountDownLatch(1)
            var failure: String? = "pending"
            voice.speak(
                "new",
                {
                    newStarts.incrementAndGet()
                    started.countDown()
                },
                session = bank,
                expiresAt = SystemClock.elapsedRealtime() + 1500,
            ) {
                failure = it
                done.countDown()
            }
            assertTrue("stale read held playback", started.await(1, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(closed.await(1, TimeUnit.SECONDS))
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertNull(failure)
            assertEquals(1, newStarts.get())
            assertEquals(0, oldEvents.get())
            assertNull(bank.find("old"))
            assertNotNull(bank.find("new"))
        } finally {
            release.countDown()
            voice.stop()
            bank.close()
        }
    }

    @Test
    fun aDeadlineDuringALongSilentStreamStopsReadingEvenIfTheSourceIgnoresCancellation() {
        val seen = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                val source =
                    object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (seen.incrementAndGet() > 50) return -1
                            Thread.sleep(20)
                            sink.writeShort(0)
                            return 2
                        }

                        override fun timeout() = Timeout.NONE

                        override fun close() {}
                    }
                audio().newBuilder().body(source.buffer().asResponseBody()).build()
            }
        val done = CountDownLatch(1)
        var failure: String? = null
        voice.speak("expired", { fail() }, expiresAt = SystemClock.elapsedRealtime() + 150) {
            failure = it
            done.countDown()
        }
        assertTrue(done.await(750, TimeUnit.MILLISECONDS))
        assertEquals("expired", failure)
        assertTrue(seen.get() < 50)
    }

    @Test
    fun duplicateSubmissionDoesNotRestartAnActiveTurnButAnExplicitNewTurnCanRepeat() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val starts = AtomicInteger()
        val finishes = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                if (calls.incrementAndGet() == 1) {
                    arrived.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                audio()
            }
        val first = TurnMetrics(SystemClock.elapsedRealtime())
        fun submit(turn: TurnMetrics, done: CountDownLatch) {
            voice.speak("周四交付。", { starts.incrementAndGet() }, metrics = turn) {
                if (it == null) finishes.incrementAndGet()
                done.countDown()
            }
        }
        val done = CountDownLatch(1)
        try {
            submit(first, done)
            assertTrue(arrived.await(1, TimeUnit.SECONDS))
            submit(first, done)
        } finally {
            release.countDown()
        }
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertEquals(1, calls.get())
        assertEquals(1, starts.get())
        assertEquals(1, finishes.get())
        // A retry of the completion event must not play a second copy, either.
        submit(first, CountDownLatch(1))
        Thread.sleep(100)
        assertEquals(1, calls.get())
        val repeat = CountDownLatch(1)
        submit(TurnMetrics(SystemClock.elapsedRealtime()), repeat)
        assertTrue(repeat.await(3, TimeUnit.SECONDS))
        assertEquals(2, calls.get())
        assertEquals(2, starts.get())
        assertEquals(2, finishes.get())
        voice.stop()
    }

    @Test
    fun staleSubmissionCannotCutOffAnApprovedAnswer() {
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val expired = CountDownLatch(1)
        val calls = AtomicInteger()
        val extraEvents = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                calls.incrementAndGet()
                audio()
            }
        val cache = SessionVoice()
        try {
            voice.speak("current", { started.countDown() }, session = cache) {
                if (it == null) done.countDown()
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            voice.speak(
                "late",
                { extraEvents.incrementAndGet() },
                expiresAt = SystemClock.elapsedRealtime() - 1,
            ) {
                if (it == "expired") expired.countDown()
            }
            assertTrue(expired.await(1, TimeUnit.SECONDS))
            voice.speak("withdrawn", { extraEvents.incrementAndGet() }, authorized = { false }) {
                extraEvents.incrementAndGet()
            }
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertNotNull(cache.find("current"))
            assertEquals(0, extraEvents.get())
            assertEquals(1, calls.get())
        } finally {
            voice.stop()
            cache.close()
        }
    }

    @Test
    fun shortEvenBodyWithDeclaredLengthIsNotACompleteReplay() {
        val finished = CountDownLatch(1)
        val cache = SessionVoice()
        val calls = AtomicInteger()
        val voice =
            DeepSeekSpeech(attrs) { _, _ ->
                calls.incrementAndGet()
                stalledAfter(9600, 48000L) {}
            }
        var reason: String? = null
        try {
            voice.speak("incomplete", {}, session = cache) {
                reason = it
                finished.countDown()
            }
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertNotNull(reason)
            assertTrue(cache.find("incomplete") == null)
            assertEquals(1, calls.get())
        } finally {
            voice.stop()
            cache.close()
        }
    }

    @Test
    fun deadlineReportsOnceEvenWhileTheCancelledStreamCannotReturn() {
        for (bytes in listOf(0, 2)) {
            val blocked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val left = CountDownLatch(1)
            val expired = CountDownLatch(1)
            val events = AtomicInteger()
            val voice =
                DeepSeekSpeech(attrs) { _, _ ->
                    stalledAfter(bytes) {
                        blocked.countDown()
                        release.await(4, TimeUnit.SECONDS)
                        left.countDown()
                    }
                }
            try {
                voice.speak(
                    "late",
                    { events.incrementAndGet() },
                    expiresAt = SystemClock.elapsedRealtime() + 450,
                ) {
                    events.incrementAndGet()
                    if (it == "expired") expired.countDown()
                }
                assertTrue(blocked.await(1, TimeUnit.SECONDS))
                assertTrue("blocked after $bytes bytes", expired.await(1, TimeUnit.SECONDS))
                assertFalse(voice.isPlaying())
                release.countDown()
                assertTrue(left.await(1, TimeUnit.SECONDS))
                assertEquals(1, events.get())
            } finally {
                release.countDown()
                voice.stop()
            }
        }
    }

    @Test
    fun twoCancelledReadsCannotSerializeTheNextApprovedCue() {
        val entered = List(2) { CountDownLatch(1) }
        val release = CountDownLatch(1)
        val stale = AtomicInteger()
        val starts = AtomicInteger()
        val done = CountDownLatch(1)
        val calls = AtomicInteger()
        val session = SessionVoice()
        val voice =
            DeepSeekSpeech(attrs) { text, _ ->
                calls.incrementAndGet()
                if (text == "fresh") audio()
                else
                    stalledAfter(2) {
                        entered[text.toInt()].countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
            }
        try {
            for (i in entered.indices) {
                voice.speak(i.toString(), { stale.incrementAndGet() }, session = session) {
                    stale.incrementAndGet()
                }
                assertTrue(entered[i].await(1, TimeUnit.SECONDS))
            }
            val started = CountDownLatch(1)
            voice.speak(
                "fresh",
                {
                    starts.incrementAndGet()
                    started.countDown()
                },
                session = session,
                expiresAt = SystemClock.elapsedRealtime() + 1500,
            ) {
                if (it == null) done.countDown()
            }
            assertTrue("two old reads held the approved cue", started.await(1, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(0, stale.get())
            assertEquals(1, starts.get())
            assertEquals(3, calls.get())
            assertNotNull(session.find("fresh"))
            assertTrue(entered.indices.all { session.find(it.toString()) == null })
        } finally {
            release.countDown()
            voice.stop()
            session.close()
        }
    }

    @Test
    fun supersededQueuedCuesNeverOpenTheirOwnStream() {
        val slots = List(3) { CountDownLatch(1) }
        val release = CountDownLatch(1)
        val stale = AtomicInteger()
        val done = CountDownLatch(1)
        val voice =
            DeepSeekSpeech(attrs) { text, _ ->
                val slot = text.toIntOrNull()
                if (slot != null) {
                    slots[slot].countDown()
                    release.await(4, TimeUnit.SECONDS)
                } else if (text != "winner") stale.incrementAndGet()
                audio()
            }
        try {
            fun obsolete(text: String) =
                voice.speak(text, { stale.incrementAndGet() }) { stale.incrementAndGet() }
            for (i in slots.indices) {
                obsolete(i.toString())
                assertTrue(slots[i].await(1, TimeUnit.SECONDS))
            }
            repeat(12) { obsolete("removed") }
            voice.speak("winner", {}) { if (it == null) done.countDown() }
            release.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(0, stale.get())
        } finally {
            release.countDown()
            voice.stop()
        }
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
    private fun stalledAfter(bytes: Int, declared: Long = -1, wait: () -> Unit): Response {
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
        return audio()
            .newBuilder()
            .body(source.buffer().asResponseBody(contentLength = declared))
            .build()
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
