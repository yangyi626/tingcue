// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.EOFException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in. Android SQLite and AudioTrack, deterministic ASR, proposed reply and PCM. */
internal class RecallTimingTest : LiveSkillsFixture() {
    private fun runBatch(label: String, rows: List<JSONArray>, faults: List<String> = emptyList()) {
        val failures = mutableListOf<String>()
        withAnswerStream(emptyList()) { agent ->
            RecallRoom(agent).use { room ->
                rows.forEachIndexed { i, row ->
                    val fault = faults.getOrNull(i).orEmpty()
                    val result = room.play(row, fault)
                    val expected = row.getString(3) == "REPLY"
                    val reason = RecallTiming.firstProblem(result, expected)
                    send("RECALL_$label", result.put("firstProblem", reason).toString())
                    val target = when (fault) {
                        "slow" -> "ASR_LATE"
                        "route" -> "ROUTE"
                        else -> "NONE"
                    }
                    if (reason != target || result.getInt("starts") !=
                        (if (expected && target == "NONE") 1 else 0)) failures.add(row.getString(0))
                    if (fault == "reconnect") assertEquals(2, result.getJSONObject("requests").getInt("asr"))
                }
            }
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun diagnostic() {
        val cases = recallCases()
        runBatch("DIAG", cases.takeLast(6) + cases.take(4))
    }

    @Test fun thirty() = runBatch("LOCAL", recallCases().takeLast(30))

    @Test fun faults() = runBatch("FAULT", recallCases().takeLast(3), listOf("slow", "reconnect", "route"))

    @Test fun routeLostInFlight() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("recallAudio") == "1")
        val rendering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val starts = AtomicInteger()
        val route = java.util.concurrent.atomic.AtomicBoolean(true)
        val player = DeepSeekSpeech(testSkillOutput) { text, _ ->
            if (text == "first") {
                rendering.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
            testSkillAudio()
        }
        try {
            player.speak("first", { starts.incrementAndGet() }, authorized = route::get) {}
            assertTrue(rendering.await(3, TimeUnit.SECONDS))
            route.set(false)
            player.stop()
            release.countDown()
            val complete = CountDownLatch(1)
            val next = AtomicInteger()
            player.speak("next", { next.incrementAndGet() }) { complete.countDown() }
            assertTrue(complete.await(4, TimeUnit.SECONDS))
            assertEquals(0, starts.get())
            assertEquals(1, next.get())
        } finally {
            release.countDown()
            player.stop()
        }
    }

    @Test fun distinguishMissingStagesAndExternalOnset() {
        val timings = obj()
        val row = obj("timings" to timings, "starts" to 0)
        for ((stage, reason) in listOf(
            "inputMs" to "INPUT", "asrDoneMs" to "ASR", "decisionReadyMs" to "SCREEN",
            "retrievedMs" to "RECALL", "sentenceReadyMs" to "GENERATION",
            "ttsSubmitMs" to "SUBMIT", "audioReadyMs" to "SYNTHESIS", "ttsStartMs" to "PLAYBACK",
        )) {
            assertEquals(reason, RecallTiming.firstProblem(row, true))
            timings.put(stage, 100)
            if (stage == "decisionReadyMs") row.put("decision", "REPLY")
        }
        row.put("starts", 1).put("recorded", true)
        for ((key, stage) in listOf("segmentMs" to "SEGMENT", "encodedMs" to "ENCODE",
            "savedMs" to "SAVE", "decodedMs" to "DECODE")) {
            assertEquals(stage, RecallTiming.firstProblem(row, true))
            timings.put(key, 5)
        }
        assertEquals("NONE", RecallTiming.firstProblem(row, true))
        assertNull(RecallTiming.audibleOnTime(null))
        assertEquals(true, RecallTiming.audibleOnTime(2000))
        assertEquals(false, RecallTiming.audibleOnTime(-1))
        assertEquals(false, RecallTiming.audibleOnTime(2001))
        assertEquals("FALSE_START", RecallTiming.firstProblem(row, false))
        assertEquals("DUPLICATE", RecallTiming.firstProblem(row.put("starts", 2), true))
    }
}

internal fun recallCases(): List<JSONArray> {
    assumeTrue(InstrumentationRegistry.getArguments().getString("recallAudio") == "1")
    val input = InstrumentationRegistry.getInstrumentation().context.assets
    val rows = JSONArray(input.open("interference-cases.json").bufferedReader().use { it.readText() })
    check(rows.length() == 70)
    return List(rows.length(), rows::getJSONArray)
}

internal class RecallRoom(private val agent: Agent) : LiveSkillsFixture(), AutoCloseable {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "recall-${UUID.randomUUID()}.db"
    val db = Library(ctx, name)
    val id = db.start("", "zh")
    private val speech = DeepSeekSpeech(testSkillOutput) { _, _ -> testSkillAudio() }
    private var asr = ""
    private var inject = ""
    private var n = 0
    val pipe = CloudTranscript(db, id, inline, inline, inline, { _, token ->
        when (inject) {
            "slow" -> SystemClock.sleep(2050)
            "reconnect" -> {
                inject = ""
                val call = OkHttpClient().newCall(Request.Builder().url("https://example.invalid").build())
                token.timing.callStart(call) // No execute. Exercise CloudTranscript's pre-upload retry.
                throw EOFException()
            }
        }
        asr
    }, {})

    override fun close() {
        speech.stop()
        pipe.close()
        db.close()
        ctx.deleteDatabase(name)
    }

    fun play(row: JSONArray, fault: String = "", window: RecallWindow? = null): JSONObject {
        n++
        val previous = row.getString(1)
        asr = row.getString(2)
        inject = fault
        val reference = row.optString(4)
        val topic = row.optString(5)
        val pcm = ByteArray(32000) { if (it % 2 == 0) 0 else 6 }
        val end = SystemClock.elapsedRealtime()
        fun elapsed() = SystemClock.elapsedRealtime() - end
        val times = obj("inputMs" to elapsed())
        val metric = TurnMetrics(end)
        val turn = window?.begin(end, System.currentTimeMillis())
        var hits = 0
        var lookupUs: Long? = null
        var actual: TurnAction? = null
        var accepted = ""
        pipe.appendRoom("", pcm, null, { words ->
            if (PlaybackWindow.isEcho(words, reference)) TurnAction.DROP
            else {
                val input = obj("utterance" to words, "topic" to topic, "previous" to previous)
                TurnRouting.attach(input, previous)
                TurnRouting.decide(agent, input, "zh", metric, LiveDecision(TurnAction.REPLY, "offline"),
                    true, false) { error("unexpected review") }
            }
        }, {}, metrics = metric, liveTurn = n, isolate = { text ->
            MixedSpeech.withoutPlayback(text, reference) {
                MixedSpeech.select(it, topic, previous, false) { "WHOLE" }
            }
        }) { text, _, action ->
            accepted = text
            actual = action
        }
        val action = checkNotNull(actual)
        val starts = AtomicInteger()
        val answer = "cue-$n"
        var problem: String? = null
        if (action == TurnAction.REPLY && elapsed() <= 2000) {
            metric.mark(TurnStep.SEARCH_START)
            val start = System.nanoTime()
            if (turn != null && ChangedWeekday.current(accepted) == null) {
                val snapshot = turn.index.snapshot
                hits = turn.index.select(snapshot, accepted, snapshot.epoch, System.currentTimeMillis()).size
            }
            lookupUs = (System.nanoTime() - start) / 1000
            metric.mark(TurnStep.RETRIEVED)
            // No model or recording. Measure only the local parsing and delivery path.
            val parsed = checkNotNull(LiveDecision.parse("REPLY|先核实具体条件。", accepted))
            metric.mark(TurnStep.SENTENCE)
            if (fault == "route") times.put("routeLostMs", elapsed())
            val done = CountDownLatch(1)
            times.put("ttsSubmitMs", elapsed())
            repeat(2) { // Retry the same delivery to detect duplicate starts.
                speech.speak(parsed.sentence, {
                    starts.incrementAndGet()
                    times.put("ttsStartMs", elapsed())
                }, onAudioReady = { _, ready -> times.put("audioReadyMs", ready - end) },
                    metrics = metric, expiresAt = end + 2001, authorized = {
                        fault != "route" && (hits == 0 || turn?.current(System.currentTimeMillis()) == true)
                    }) {
                    problem = it
                    times.put("ttsFinishedMs", elapsed())
                    done.countDown()
                }
            }
            if (fault != "route" && !done.await(4, TimeUnit.SECONDS)) problem = "timeout"
        }
        // Exercise the actual persistence grant even after a rejected room decision.
        pipe.coach(n, answer)
        return metric.appendTo(obj("id" to row.getString(0), "decision" to action.name,
            "hits" to hits, "lookupUs" to lookupUs,
            "starts" to starts.get(), "timings" to times, "playError" to problem))
    }
}
