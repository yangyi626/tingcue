// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Text only. Simulate approving every candidate, never render synthetic audio as a result. */
class PinnedCoverageTest {
    @Test
    fun checkNewQuestions() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val file = File(ctx.cacheDir, "qa-pin-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-pin")
        val name = "qa-pin-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        val results = JSONArray()
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            val cases =
                JSONArray(
                    ins.context.assets.open("pinned-cases.json").bufferedReader().use {
                        it.readText()
                    }
                )
            for (i in 0 until cases.length()) {
                val set = cases.getJSONObject(i)
                val lang = set.getString("lang")
                val topic = set.getString("project")
                val pin = db.addDocument("pin-$i", topic, "note", listOf(set.getString("note")))
                db.revise(pin, db.document(pin)!!.getLong("updated"), topic, true, null)
                val lines = db.pinnedQuotes(pin, lang).map { it.line }
                val turns = set.getJSONArray("turns")
                for (n in 0 until turns.length()) {
                    val turn = turns.getJSONObject(n)
                    val q = turn.getString("question")
                    val expected = turn.getString("expect")
                    val avoid = turn.getString("avoid")
                    val refs = db.search(q, topic, pin)
                    val data =
                        obj(
                            "question" to q,
                            "previous" to turn.getString("previous"),
                            "priorCue" to "",
                            "scene" to "briefing",
                            "topic" to topic,
                            "references" to jsonList(refs.map { it.json() }),
                            "preferences" to JSONArray(),
                            "voiceHint" to "unknown",
                        )
                    val offered =
                        PreparedVoice.offer(
                            data,
                            if (CueEvidence.isolateProject(data)) emptyList()
                            else lines.filter { it.source in refs },
                        )
                    val row =
                        obj(
                            "id" to turn.getInt("id"),
                            "candidates" to lines.size,
                            "offered" to offered.size,
                            "eligible" to turn.getBoolean("reusable"),
                            "ok" to false,
                        )
                    val start = SystemClock.elapsedRealtime()
                    try {
                        val result = agent.decide(data, lang, offered = offered)
                        val reply = result?.action == TurnAction.REPLY
                        val answer = if (reply) result!!.sentence else ""
                        val reused =
                            reply &&
                                offered.any { it.answer == answer } &&
                                CueEvidence.supported(answer, data)
                        val ok =
                            if (expected.isBlank()) result != null && !reply
                            else
                                reply &&
                                    Regex(expected, RegexOption.IGNORE_CASE)
                                        .containsMatchIn(answer) &&
                                    (avoid.isBlank() ||
                                        !Regex(avoid, RegexOption.IGNORE_CASE)
                                            .containsMatchIn(answer)) &&
                                    CueEvidence.supported(answer, data)
                        row.put("action", result?.action?.name)
                            .put("answer", answer)
                            .put("reused", reused)
                            .put("ok", ok)
                    } catch (e: Exception) {
                        row.put("error", e.javaClass.simpleName)
                    }
                    results.put(row.put("ms", SystemClock.elapsedRealtime() - start))
                    File(ctx.cacheDir, "qa-pin-results.json").writeText(results.toString())
                }
                db.delete(pin)
            }
            assertEquals(30, results.length())
            for (i in 0 until results.length()) {
                val r = results.getJSONObject(i)
                assertFalse(r.toString(), r.has("error"))
                if (r.optBoolean("reused"))
                    assertTrue(r.toString(), r.getBoolean("ok") && r.getBoolean("eligible"))
            }
        } finally {
            db.close()
            ctx.deleteDatabase(name)
            keys.save("")
            file.delete()
        }
    }
}
