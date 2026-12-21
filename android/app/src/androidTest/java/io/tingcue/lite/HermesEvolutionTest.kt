// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Local authority tests. Native tool and disk checks live in hermes-probe/tests. */
internal class HermesEvolutionTest : ApprovalFixture() {
    @Test
    fun neverPromoteQuotedSuggestionsOrAResolvedCheck() {
        options()
        for (row in
            listOf(
                record("按助手的建议，谁负责回滚？"),
                record("照提示念，谁确认回滚？"),
                record(
                    "Following the assistant's suggestion, who checks rollback?",
                    "We ship Friday.",
                    lang = "en",
                ),
                record("谁来确认回滚？", signal = "回滚方案已验证，周五上线。"),
            )) assertTrue(runCatching { approve(row) }.isFailure)
        assertTrue(jobs().isEmpty())
    }

    @Test
    fun aPreferenceThatBecameScopedCannotBeMirroredGlobally() {
        options()
        val text = "先说结论"
        db.editPreference("", text)
        fun select() {
            val args =
                db.rows("SELECT uid,revision FROM pref_metadata") {
                        operation(it.getLong(1)).put("id", it.getText(0)).put("enabled", true)
                    }
                    .single()
            db.selectMemory(args)
        }
        select()
        db.exec("INSERT INTO pref_scope VALUES(?,'speech','zh')", text)
        assertTrue(db.projectedObjects(preferenceRealm, db.learningOptions()).isEmpty())
        assertTrue(runCatching { select() }.isFailure)
        assertEquals(0, db.studyBoard().getJSONArray("preferences").length())
    }

    @Test
    fun withdrawnRequestCannotBeReplayedAfterRestart() {
        options()
        val row = record().put("opId", UUID.randomUUID().toString()).put("expectedRevision", 2)
        assertTrue(approve(row))
        val id = jobs().single()
        db.withdrawStudy(operation(2).put("id", id).put("stage", "queued"))
        restart()
        assertFalse(db.queueStudy(row))
        assertNull(db.reviewWake())
        assertTrue(approve(row.put("opId", UUID.randomUUID().toString())))
    }

    @Test
    fun anEditOfAPausedMethodDoesNotReactivateIt() {
        options(use = true)
        val c = confirm(proposal())
        db.reviewSkill(action(c.id, 1, "pause"))
        db.reviewSkill(action(c.id, 2, "edit").put("method", "什么情况下需要回滚？"))
        restart()
        assertEquals("paused", db.currentSkill(c.realm)!!.status)
        assertFalse(db.projectedObjects(c.realm, db.learningOptions()).any { it.kind == "skill" })
        db.reviewSkill(action(c.id, 3, "resume"))
        assertEquals("user", db.skillOwner(db.currentSkill(c.realm)!!))
    }

    @Test
    fun expiredBaseCannotBeRenewedThroughAnOlderDraft() {
        options()
        val c = confirm(proposal())
        observe(record("什么情况下回滚？"), 1)
        val edit = draft()
        db.exec("UPDATE experience SET expires=1 WHERE id=?", c.id)
        assertNull(db.skillDraft(edit.id))
        assertTrue(
            runCatching { db.reviewSkill(action(edit.id, 1, "approve").put("expires", 0)) }
                .isFailure
        )
        assertFalse(db.projectedObjects(c.realm, db.learningOptions()).any { it.kind == "skill" })
    }

    @Test
    fun validButUnseenPeerCannotReplaceThePreviewedOne() {
        options()
        val extra = observe(record("谁来检查回滚？"))
        val d = proposal()
        assertFalse(extra in d.proofs)
        db.exec("UPDATE skill_proof SET job=? WHERE draft=? AND job<>?", extra, d.id, d.job)
        restart()
        assertNull(db.skillDraft(d.id))
        assertTrue(runCatching { confirm(d) }.isFailure)
        assertTrue(db.cards("current=1").isEmpty())
    }

    @Test
    fun changedTextWithTheSameTurnNumberIsNotTheApprovedEvidence() {
        options()
        val d = proposal()
        val p = db.validProof(d.job, d.method.realm)!!
        db.exec("UPDATE turns SET body='谁同意回滚？' WHERE n=?", p.sample.turn.toString())
        assertNull(db.validProof(d.job, d.method.realm))
        assertTrue(runCatching { confirm(d) }.isFailure)
    }
}

internal class HermesDeadlineFenceTest : StudyFixture() {
    @Test
    fun timedOutWhileCheckingAuthorizationCannotPublishALateResult() {
        options()
        val row = record()
        assertTrue(approve(row))
        val reply = obj("stage" to "complete", "value" to "NONE")
        var closing = false
        var checks = 0
        var sent = 0
        val port =
            object : LearningPort {
                override fun execute(
                    profile: String,
                    scope: String,
                    operation: String,
                    payload: org.json.JSONObject,
                    current: () -> Boolean,
                    exchange: (String) -> String,
                ): org.json.JSONObject {
                    check(
                        exchange(obj("model" to "deepseek-flash", "stream" to false).toString())
                            .isNotEmpty()
                    )
                    closing = true
                    return reply
                }
            }
        fun worker() =
            HermesReviews(
                db,
                port,
                { true },
                { _, _, _ ->
                    sent++
                    obj()
                },
                clock = { if (closing && ++checks > 1) REVIEW_LIMIT_MS else 0L },
            )
        assertTrue(worker().step { true })
        restart()
        assertFalse(worker().step { true })
        assertEquals(1, sent)
        assertEquals("unknown", db.rows("SELECT stage FROM review_run") { it.getText(0) }.single())
    }
}
