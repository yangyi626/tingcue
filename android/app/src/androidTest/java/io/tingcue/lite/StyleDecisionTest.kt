// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Isolated text benchmark. The edited wording is synthetic, never an unreviewed suggestion. */
class StyleDecisionTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val rows by lazy {
        JSONArray(
            ins.context.assets.open("style-cases.json").bufferedReader().use { it.readText() }
        )
    }

    private fun runTurn(
        agent: Agent,
        case: JSONObject,
        refs: List<Source>,
        profile: List<String>,
    ): JSONObject {
        val question = case.getString("question")
        val lang = case.getString("lang")
        val context =
            obj(
                "question" to question,
                "previous" to "",
                "priorCue" to "",
                "topic" to "",
                "scene" to case.getString("scene"),
                "voiceHint" to "unknown",
                "references" to jsonList(refs.map { it.json() }),
                "preferences" to jsonList(profile),
            )
        val start = SystemClock.elapsedRealtime()
        val metrics = TurnMetrics(start)
        val row =
            obj(
                "id" to case.getInt("id"),
                "kind" to case.getString("kind"),
                "memory" to profile.isNotEmpty(),
                "timings" to obj(),
            )
        try {
            val decision = LiveDecision.attempt(metrics) { agent.decide(context, lang, metrics) }
            val gate =
                obj("utterance" to question, "previous" to "", "scene" to case.getString("scene"))
            val action = TurnRouting.decide(agent, gate, lang, metrics, decision, true, false) {}
            val phrase =
                if (action != TurnAction.REPLY) ""
                else
                    decision?.sentence?.takeIf {
                        it.isNotBlank() && CueEvidence.supported(it, context)
                    } ?: agent.generate("cue", context, lang, metrics = metrics)
            fun match(key: String) =
                Regex(case.getString(key), RegexOption.IGNORE_CASE).containsMatchIn(phrase)
            val valid =
                phrase.isNotBlank() && phrase != "[WAIT]" && CueEvidence.supported(phrase, context)
            val fact =
                valid && match("facts") && (case.getString("avoid").isBlank() || !match("avoid"))
            val style = valid && match("style")
            row.put("action", action.name)
                .put("answer", phrase)
                .put("facts", fact)
                .put("style", style)
                .put("ok", fact && (profile.isEmpty() || style))
        } catch (e: Exception) {
            row.put("error", e.javaClass.simpleName).put("ok", false)
        }
        return metrics.appendTo(row.put("elapsed", SystemClock.elapsedRealtime() - start))
    }

    @Test
    fun compareConfirmedPreferences() {
        val file = File(ctx.cacheDir, "qa-scope-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-style-pairs")
        val name = "style-pairs-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        val results = JSONArray()
        val output = File(ctx.cacheDir, "qa-scope-results.json")
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            assertEquals(30, rows.length())
            repeat(rows.length()) { i ->
                val case = rows.getJSONObject(i)
                val id = db.start("QA", case.getString("lang"))
                val source = case.getString("source")
                val style = case.getString("preference")
                db.line(id, "room", source)
                db.finish(id)
                val version = checkNotNull(db.saveArchive(db.pending().single(), "QA", source))
                db.saveCandidate(id, version, style)
                assertTrue(db.preferences().isEmpty())
                val scene = case.getString("scene")
                val lang = case.getString("lang")
                db.editPreference("", style, id, scene, lang)
                db.close()
                db = Library(ctx, name)
                val confirmed = db.preferencesFor(scene, lang)
                assertTrue(db.preferencesFor("speech", lang).isEmpty())
                assertTrue(db.preferencesFor(scene, if (lang == "zh") "en" else "zh").isEmpty())
                assertEquals(listOf(style), confirmed)
                val refs = db.search(case.getString("question"), "", id)
                assertEquals(source, refs.single().text)
                db.editPreference(style, "")
                db.close()
                db = Library(ctx, name)
                assertTrue(db.preferences().isEmpty())
                val arms = listOf(emptyList<String>(), confirmed)
                for (profile in if (i % 2 == 0) arms else arms.reversed()) {
                    results.put(runTurn(agent, case, refs, profile))
                    output.writeText(results.toString())
                }
                db.delete(id)
            }
            val paired = (0 until results.length()).map { results.getJSONObject(it) }
            assertEquals(60, paired.size)
            assertTrue(paired.none { it.has("error") })
            assertTrue(
                paired.filter { it.getBoolean("memory") }.count { it.getBoolean("ok") } >= 27
            )
            assertTrue(
                paired
                    .groupBy { it.getInt("id") }
                    .values
                    .none { pair ->
                        pair.single { !it.getBoolean("memory") }.optBoolean("facts") &&
                            !pair.single { it.getBoolean("memory") }.optBoolean("facts")
                    }
            )
        } finally {
            db.close()
            ctx.deleteDatabase(name)
            file.delete()
            keys.save("")
        }
    }
}
