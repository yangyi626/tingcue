// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class StyleReviewTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "review-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)
    private val statement = "我习惯汇报时先讲结论，再说原因"
    private val proposed = "先说结论，再解释原因"
    private val other = "先讲原因，再讲结论"

    @After
    fun cleanup() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun restart() {
        db.close()
        db = Library(ctx, name)
    }

    private fun source(scene: String = "briefing", sample: String = statement): String {
        val id = db.start("合成", "zh", scene = scene, styleConsent = 7)
        db.roomLine(id, sample, identity = Identity.SELF)
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "合成周会", "QA")
        assertTrue(
            processStyle(db, 7, id, { true }, { true }) { _, _, send ->
                check(send())
                proposed
            }
        )
        return id
    }

    private fun fresh() = UUID.randomUUID().toString()

    private fun save(text: String) =
        obj(
            "text" to text,
            "opId" to fresh(),
            "expectedRevision" to 0,
            "lang" to "zh",
            "scene" to "briefing",
        )

    private fun choose(): JSONObject {
        val group = db.reviewableStyles(7).getJSONObject(0)
        return save(group.getString("text"))
            .put("candidate", group.getString("id"))
            .put("reviewKey", group.getString("reviewKey"))
    }

    private fun mutate(item: JSONObject, action: String) =
        obj(
            "uid" to item.getString("uid"),
            "old" to item.getString("text"),
            "expectedRevision" to item.getLong("revision"),
            "opId" to fresh(),
            "action" to action,
            "scene" to item.getString("scene"),
            "lang" to item.getString("lang"),
        )

    private fun one(): JSONObject {
        val details = db.preferenceDetails()
        assertEquals(1, details.length())
        return details.getJSONObject(0)
    }

    private fun rejected(code: String, op: JSONObject) {
        assertEquals(code, runCatching { db.updatePreference(op, 7) }.exceptionOrNull()?.message)
    }

    private fun active() = db.personalContext("briefing", "zh").styles

    @Test
    fun proposalBindsEveryStatementAndConsentThenEditingKeepsProvenance() {
        val a = source()
        val stale = choose()
        val b = source(sample = "我喜欢汇报时先给结论，再给原因")
        assertEquals(1, db.learningSummary(7).getInt("style"))
        assertEquals(2, db.reviewableStyles(7).getJSONObject(0).getJSONArray("sources").length())
        rejected("STALE", stale)
        assertTrue(active().isEmpty())
        val op = choose().put("text", "先给结论")
        assertTrue(runCatching { db.updatePreference(op, 8) }.isFailure)
        repeat(2) { db.updatePreference(op, 7) }
        restart()
        assertEquals(0, db.learningSummary(7).getInt("style"))
        assertEquals(2, one().getJSONArray("sources").length())
        assertEquals(listOf("先给结论"), active())
        val edit = mutate(one(), "edit").put("text", "先讲结论")
        db.updatePreference(edit, 7)
        assertEquals(2, one().getJSONArray("sources").length())
        db.clearCandidates(8)
        val removal = SourceDeletion(db)
        val impact = removal.preview(a, "")
        assertEquals(0, impact.getInt("paused"))
        assertTrue(removal.remove(a, impact.getString("token"), ""))
        restart()
        assertEquals(1, one().getJSONArray("sources").length())
        assertEquals(listOf("先讲结论"), active())
        assertEquals(1, SourceDeletion(db).preview(b, "").getInt("paused"))
        db.delete(b)
        restart()
        assertTrue(active().isEmpty())
        assertTrue(one().getJSONArray("sources").length() == 0)
        assertTrue(runCatching { db.controlPreference(mutate(one(), "resume")) }.isFailure)
        db.controlPreference(mutate(one(), "detach").put("confirmed", true))
        assertFalse(one().getBoolean("derived"))
        assertEquals(listOf("先讲结论"), active())
    }

    @Test
    fun lateEvidenceNeverReactivatesAPausedRuleAndAnotherScopeStaysSeparate() {
        val id = source()
        db.updatePreference(choose(), 7)
        val pause = mutate(one(), "pause")
        repeat(2) { db.controlPreference(pause) }
        source(sample = "我喜欢汇报时先给结论，再给原因")
        source("discussion")
        assertEquals(2, one().getJSONArray("sources").length())
        assertTrue(active().isEmpty())
        db.delete(id)
        assertTrue(active().isEmpty())
        db.controlPreference(mutate(one(), "resume"))
        assertEquals(listOf(proposed), active())
        val forget = mutate(one(), "forget").put("text", "")
        repeat(2) { db.updatePreference(forget, 7) }
        restart()
        assertTrue(db.rows("SELECT * FROM pref_evidence") { true }.isEmpty())
        assertTrue(active().isEmpty())
        assertFalse(db.history(Long.MAX_VALUE, 7).toString().contains(proposed))
    }

    @Test
    fun staleGroupCannotDismissRevisedCandidateOrAffectAnotherScope() {
        source()
        val old = choose()
        source()
        assertTrue(runCatching { db.ignoreStyle(old, 7) }.isFailure)
        val current = choose()
        source("speech")
        assertEquals(2, db.learningSummary(7).getInt("style"))
        repeat(2) { db.ignoreStyle(current, 7) }
        restart()
        val remaining = db.reviewableStyles(7)
        assertEquals(1, remaining.length())
        assertEquals("speech", remaining.getJSONObject(0).getString("scene"))
        assertEquals(
            2,
            db.rows("SELECT 1 FROM learning_event WHERE action='ignored'") { true }.size,
        )
        assertNull(db.nextStyle(7))
    }

    @Test
    fun explicitConflictRequiresExactRevisionsAndDoesNotLoseExistingContentOnError() {
        assertTrue(StyleEvidence.conflicts("先讲结论", "先讲原因"))
        assertTrue(StyleEvidence.conflicts("Start with the conclusion", "Start with the reasons"))
        assertFalse(StyleEvidence.conflicts("语气直接", "先讲原因"))
        db.updatePreference(save(other), 7)
        source()
        val op = choose()
        assertTrue(db.styleConflicts(JSONObject(op.toString()).put("scene", "speech")).isEmpty())
        val first = db.styleConflicts(op).single()
        op.put("replace", jsonList(listOf(first.describe())))
        db.updatePreference(mutate(one(), "save").put("text", "先说原因，再说结论"), 7)
        rejected("STALE", op)
        rejected("CONFLICT", choose())
        val latest = db.styleConflicts(op).single()
        op.put("replace", jsonList(listOf(latest.describe())))
        val oversize =
            JSONObject(op.toString())
                .put("text", "x".repeat(1376))
                .put("replace", jsonList(emptyList()))
        rejected("styleLong", oversize)
        assertEquals(1, db.reviewableStyles(7).length())
        assertEquals(listOf("先说原因，再说结论"), active())
        repeat(2) { db.updatePreference(op, 7) }
        restart()
        assertEquals(2, db.preferenceDetails().length())
        assertEquals(listOf(proposed), active())
        assertEquals(1, db.rows("SELECT 1 FROM learning_event WHERE action='paused'") { true }.size)
        assertEquals(
            1,
            db.rows("SELECT 1 FROM learning_event WHERE action='accepted'") { true }.size,
        )
    }
}
