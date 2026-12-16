// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/**
 * Stress the local gates with an over-eager REPLY on every turn and WHOLE on every isolation
 * request. Labels are only consulted after the decision. This measures local vetoes and lost
 * opportunities, not provider quality, microphone performance or audible playback.
 */
class InterferenceReplayTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext

    private fun asset(path: String) =
        JSONArray(ins.context.assets.open(path).bufferedReader().use { it.readText() })

    @Test fun room() = replay(asset("room-cases.json"))

    @Test fun contrastingIntents() = replay(asset("turn-contrast.json"), parsed = true)

    @Test fun adjacent() = replay(asset("turn-pairs.json"), paired = true)

    @Test
    fun requests() {
        val cues = asset("cue-cases.json")
        val cases = JSONArray()
        repeat(cues.length()) {
            val row = cues.getJSONObject(it)
            val expected = if (row.getString("expected") == "[WAIT]") "NOTE" else "REPLY"
            cases.put(
                JSONArray()
                    .put("cue")
                    .put(row.optString("previous"))
                    .put(row.getString("question"))
                    .put(expected)
            )
        }
        replay(cases)
    }

    // Optional local batches use the same schema. Keep private scripts and rows out of the APK.
    @Test
    fun interference() {
        val local = InstrumentationRegistry.getArguments().getString("interference") == "local"
        val cases =
            if (local) JSONArray(File(ctx.cacheDir, "interference.json").readText())
            else asset("interference-cases.json")
        replay(
            cases,
            if (local) File(ctx.cacheDir, "interference-results.csv") else null,
            trimPlayback = !local,
        )
    }

    private fun replay(
        cases: JSONArray,
        report: File? = null,
        paired: Boolean = false,
        parsed: Boolean = false,
        trimPlayback: Boolean = false,
    ) {
        val name = "interference-" + UUID.randomUUID()
        val db = Library(ctx, "$name.db")
        val credentials = Credentials(ctx, name)
        var isolationCalls = 0
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    isolationCalls++
                    val event =
                        """{"choices":[{"delta":{"content":"WHOLE"},"finish_reason":"stop"}]}"""
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body("data: $event\n\ndata: [DONE]\n\n".toResponseBody())
                        .build()
                }
                .build()
        try {
            credentials.save("offline-placeholder")
            val agent = Agent(credentials, http)
            val id = db.start("", "zh")
            val inline = Executor { it.run() }
            val pipe =
                CloudTranscript(db, id, inline, inline, inline, { _, _ -> error("text") }, {})
            val expectedRows = mutableListOf<String>()
            val expectedRoom = mutableListOf<String>()
            val failures = mutableListOf<String>()
            val results = StringBuilder("id,decision,room,coach,isolate,workUs\n")
            repeat(cases.length()) { index ->
                val n = index + 1
                val row = cases.getJSONArray(index)
                val previous = row.getString(1)
                val text = row.getString(2)
                val topic = row.optString(5)
                val playback = PlaybackWindow()
                // turn-pairs.json uses column five for the previous turn’s verdict.
                val spoken = if (paired) "" else row.optString(4)
                if (spoken.isNotBlank()) playback.started(spoken, 900L)
                val reference = playback.overlapping(1000, 2400)
                val lead =
                    AdjacentSpeech(0L).apply {
                        resolve(
                            previous,
                            if (paired && row.optString(4) == "REPLY") TurnAction.REPLY
                            else TurnAction.NOTE,
                        )
                    }
                val metrics = TurnMetrics(SystemClock.elapsedRealtime())
                val calls = isolationCalls
                var action: TurnAction? = null
                val start = SystemClock.elapsedRealtimeNanos()
                var work = 0L
                pipe.appendRoom(
                    text,
                    null,
                    null,
                    { words ->
                        if (PlaybackWindow.isEcho(words, reference)) TurnAction.DROP
                        else {
                            val context =
                                obj("utterance" to words, "topic" to topic, "previous" to previous)
                            TurnRouting.attach(context, lead.before(1000))
                            TurnRouting.decide(
                                agent,
                                context,
                                "zh",
                                metrics,
                                if (parsed)
                                    checkNotNull(LiveDecision.parse("REPLY|先核实具体条件。", words))
                                else LiveDecision(TurnAction.REPLY, "offline"),
                                canPrompt = true,
                                clipped = false,
                            ) {
                                fail("unexpected review $n")
                            }
                        }
                    },
                    { fail("offline screen failed $n") },
                    liveTurn = n,
                    isolate = { input ->
                        fun screen(line: String) =
                            MixedSpeech.screen(
                                line,
                                topic,
                                previous,
                                "discussion",
                                "zh",
                                agent,
                                metrics,
                            )
                        // The optional device-text batch mirrors the unchanged shared controller.
                        if (trimPlayback) MixedSpeech.withoutPlayback(input, reference, ::screen)
                        else screen(input)
                    },
                ) { _, _, result ->
                    work = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                    action = result
                }
                // A late callback must not restore a rejected utterance or an unapproved cue.
                pipe.coach(n, "cue-$n")
                val actual = checkNotNull(action)
                val label = row.getString(3)
                val save = label == "REPLY" || label == "NOTE"
                val ok =
                    if (save) actual.name == label
                    else actual == TurnAction.BACKGROUND || actual == TurnAction.DROP
                if (!ok) failures.add("$n ${row.getString(0)} $label -> $actual")
                if (save) {
                    val accepted = row.optString(6, text)
                    expectedRows.add(accepted)
                    expectedRoom.add(accepted)
                }
                if (label == "REPLY") expectedRows.add("cue-$n")
                if (report != null) {
                    val room =
                        db.rows(
                                "SELECT 1 FROM turns WHERE meeting=? AND role='room' AND body=?",
                                id,
                                text,
                            ) {
                                1
                            }
                            .size
                    val coach =
                        db.rows(
                                "SELECT 1 FROM turns WHERE meeting=? AND role='coach' AND body=?",
                                id,
                                "cue-$n",
                            ) {
                                1
                            }
                            .size
                    results.append(
                        "${row.getString(0)},$actual,$room,$coach,${isolationCalls - calls},$work\n"
                    )
                }
            }
            pipe.close()
            report?.writeText(results.toString())
            assertTrue(failures.toString(), failures.isEmpty())
            assertEquals(
                expectedRows,
                db.rows("SELECT body FROM turns WHERE meeting=? ORDER BY n", id) { it.getText(0) },
            )
            val draft = db.pending().single()
            val kept = expectedRoom.joinToString("\n")
            assertEquals(kept, draft.text)
            // Use the approved room lines verbatim as the deterministic meeting note.
            assertNotNull(db.saveArchive(draft, "offline", draft.text))
            assertEquals(
                kept,
                db.rows("SELECT body FROM docs WHERE id=?", id) { it.getText(0) }.single(),
            )
            val chunks =
                db.rows("SELECT body FROM chunks WHERE doc=? ORDER BY n", id) { it.getText(0) }
            assertTrue(chunks.isNotEmpty())
            for (chunk in chunks) assertTrue(chunk in kept)
        } finally {
            db.close()
            ctx.deleteDatabase("$name.db")
            credentials.erase()
        }
    }
}
