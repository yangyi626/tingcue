// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt in with -e playbackRounds 30 on a dedicated emulator. Compare the same PCM through each
 * approved path, using elapsed time since speak(), not since speech end. No provider, microphone or
 * earbud. Keep failures in the output. Swap only the app APK for a paired control.
 */
class PlaybackLatencyTest {
    /** Opt in with -e assetLookups 30 on an APK containing the public voice pack. */
    @Test
    fun comparePublicAssetLookup() {
        val count = InstrumentationRegistry.getArguments().getString("assetLookups")?.toIntOrNull()
        assumeTrue(count != null)
        val runner = InstrumentationRegistry.getInstrumentation()
        val assets = runner.targetContext.assets
        val entries =
            JSONArray(assets.open("replies/manifest.json").bufferedReader().use { it.readText() })
        require(count == entries.length() && entries.length() > 0)
        var reads = 0
        val library = ReplyAudio { file ->
            if (file.endsWith(".pcm")) reads++
            assets.open("replies/$file").use { it.readBytes() }
        }
        for (i in 0 until entries.length()) {
            val text = entries.getJSONObject(i).getString("text")
            val before = reads
            val begin = SystemClock.elapsedRealtimeNanos()
            val first = checkNotNull(library.audio(text))
            val middle = SystemClock.elapsedRealtimeNanos()
            val again = checkNotNull(library.audio(text))
            val end = SystemClock.elapsedRealtimeNanos()
            check(first.contentEquals(again))
            check(library.audio(text + "!") == null)
            val result =
                obj(
                    "entry" to i + 1,
                    "bytes" to first.size,
                    "reads" to reads - before,
                    "firstUs" to (middle - begin) / 1000L,
                    "repeatUs" to (end - middle) / 1000L,
                )
            runner.sendStatus(2, Bundle().apply { putString("stream", "ASSET $result") })
        }
    }

    @Test
    fun compareApprovedPaths() {
        val rounds =
            InstrumentationRegistry.getArguments().getString("playbackRounds")?.toIntOrNull()
        assumeTrue(rounds != null)
        require(rounds!! in 1..100)
        // Optional fault injection. A cancelled request is slow to leave its blocking read.
        val staleMs =
            InstrumentationRegistry.getArguments().getString("staleReadMs")?.toLong() ?: 0L
        require(staleMs in 0L..1500L)
        val text = "访谈安排在周一。"
        val source = Source("doc", "访谈", text, 1, 0, "演练", 1)
        // 20 ms of leading silence and 180 ms of synthetic PCM at 24 kHz.
        val pcm =
            ByteArray(9600) { i ->
                if (i < 960 || i % 2 == 0) 0 else if ((i / 48) % 2 == 0) 8 else -8
            }
        val hash =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray() + byteArrayOf(0) + pcm)
                .joinToString("") { "%02x".format(it) }
        val index =
            JSONArray()
                .put(obj("text" to text, "id" to "fixture", "lang" to "zh", "key" to hash))
                .toString()
                .toByteArray()
        var reads = 0
        val library = ReplyAudio { name ->
            if (name == "manifest.json") index
            else {
                check(name == "$hash.pcm")
                reads++
                pcm.copyOf()
            }
        }
        val cache = PreparedVoice()
        val quotes = PreparedVoice.quotes(source, "zh")
        cache.warmQuotes(cache.clear(), listOf(quotes.single().ticket), quotes) { _, _ -> pcm }
        val offered = cache.candidates(obj("question" to "访谈哪天？"), listOf(source))
        val clip = checkNotNull(cache.match(text, offered))
        val attributes =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        var calls = 0
        val staleCallbacks = AtomicInteger()
        val released = CountDownLatch(if (staleMs > 0) rounds else 0)
        var blocked = CountDownLatch(1)
        val speaker =
            DeepSeekSpeech(attributes) { approved, request ->
                if (approved == "old") {
                    blocked.countDown()
                    val until = SystemClock.elapsedRealtime() + 3000
                    while (!request.cancelled && SystemClock.elapsedRealtime() < until) Thread
                        .sleep(1)
                    Thread.sleep(staleMs)
                    released.countDown()
                    throw java.io.IOException()
                }
                check(approved == text)
                calls++
                Thread.sleep(90)
                Response.Builder()
                    .request(Request.Builder().url("https://example.invalid").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(pcm.toResponseBody())
                    .build()
            }
        val session = SessionVoice()
        val trace = TurnDiagnostics(true, false)
        val paths = listOf("live", "session", "prepared", "bundled")
        var failures = 0
        var turn = 0
        try {
            repeat(rounds) { round ->
                // Start with a live render to seed the session, then rotate path order.
                for (i in paths.indices) {
                    val path = paths[(round + i) % paths.size]
                    if (staleMs > 0 && path == "live") {
                        blocked = CountDownLatch(1)
                        speaker.speak("old", { staleCallbacks.incrementAndGet() }) {
                            staleCallbacks.incrementAndGet()
                        }
                        check(blocked.await(2, TimeUnit.SECONDS))
                    }
                    val before = calls
                    val done = CountDownLatch(1)
                    var starts = 0
                    val start = SystemClock.elapsedRealtime()
                    val row = trace.capture(++turn, 0L, 0, false, 0, end = start)
                    val times = obj("ttsSubmitMs" to 0)
                    trace.show(turn, times)
                    speaker.speak(
                        text,
                        {
                            starts++
                            times.put("ttsStartMs", SystemClock.elapsedRealtime() - start)
                            row.started(it)
                        },
                        onAudioReady = { _, at -> times.put("audioReadyMs", at - start) },
                        metrics = row.metrics,
                        expiresAt = start + 3000,
                        prepared = if (path == "prepared") clip else null,
                        session = if (path == "session" || turn == 1) session else null,
                        replyAudio = if (path == "bundled") library else null,
                    ) { error ->
                        times.put("ttsFinishedMs", SystemClock.elapsedRealtime() - start)
                        row.finished(error)
                        done.countDown()
                    }
                    check(done.await(5, TimeUnit.SECONDS))
                    val report =
                        row.json()
                            .put("round", round + 1)
                            .put("expected", path)
                            .put("staleReadMs", if (path == "live") staleMs else 0)
                            .put("starts", starts)
                            .put("calls", calls - before)
                            .put("assetReads", reads)
                    InstrumentationRegistry.getInstrumentation()
                        .sendStatus(2, Bundle().apply { putString("stream", "PLAYBACK $report") })
                    if (
                        starts != 1 ||
                            row.result() != "PLAYED" ||
                            TurnLatency.source(report) != path ||
                            calls - before != (if (path == "live") 1 else 0)
                    )
                        failures++
                }
            }
            assertEquals(0, failures)
            assertTrue(released.await(3, TimeUnit.SECONDS))
            assertEquals(0, staleCallbacks.get())
            assertEquals(rounds, calls)
            assertArrayEquals(pcm, session.find(text))
        } finally {
            speaker.stop()
            cache.clear()
            session.close()
        }
    }
}
