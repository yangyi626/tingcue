// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Optional integration source set. Compile alongside A's verified memory/data sources. */
internal class NativeOriginTest : ReviewFixture() {
    private fun setupOrigins() {
        HermesOrigins.resolve = Library::resolveStudyOrigin
        db.transaction { db.migrateMemoryData() }
        options(use = true)
        val pin = anchor
        db.transaction { db.bindMemorySource(pin, db.newMemoryProject("QA"), listOf("QA")) }
    }

    private fun capture(answer: String, parent: String? = null, offset: Long = 0): JSONObject {
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, anchor, "discussion", null, "")
        db.transaction { db.beginStudyCapture(doc, anchor, parent) }
        val before = db.roomLine(doc, "周五上线。", offset..offset + 15999L)
        val turn =
            db.roomLine(doc, answer, offset + 16000L..offset + 31999L, identity = Identity.SELF)
        db.checkpoint(doc, offset + 32000L)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        db.transaction { db.bindStudyArchive(doc, listOf("QA")) }
        correct(doc, before, "OTHER")
        correct(doc, turn, "SELF")
        db.transaction {
            db.grantStudyTurn(doc, before, 2L, Identity.OTHER)
            db.grantStudyTurn(doc, turn, 2L, Identity.SELF)
        }
        return obj("meeting" to doc, "n" to turn, "revision" to 2)
    }

    private fun origin(t: JSONObject): String? {
        val s = db.deliverySample(t.getString("meeting"), t.getLong("n"), 2L)!!
        return db.resolveStudyOrigin(s, anchor, db.learningRole(""), db.learningOptions().epoch)
            ?.first
            ?.rootId
    }

    @Test
    fun reimportIsNotAnotherMeeting() {
        setupOrigins()
        val first = capture("谁负责回滚？")
        assertTrue(approve(first))
        val imported = capture("谁来确认回滚预案？", first.getString("meeting"), 320L)
        assertNotNull(origin(first))
        assertEquals(origin(first), origin(imported))
        restart()
        assertFalse(db.studyPreview(imported).has("peer"))
        assertFalse(approve(imported))
        assertEquals(1, jobs().size)
        assertFalse(approve(first))
        assertEquals(1, jobs().size)
        report("ORIGIN_REPLAY roots=1 jobs=1 additional=0")
    }

    private fun report(msg: String) =
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, android.os.Bundle().apply { putString("stream", msg) })

    private fun revoke(t: JSONObject) {
        db.transaction { db.revokeStudyTurn(t.getString("meeting"), t.getLong("n")) }
    }

    private fun review(t: JSONObject, create: Boolean = false) {
        val expected = contract(t)
        assertTrue(approve(t))
        var calls = 0
        val goal = DeliveryCheck.ROLLBACK
        val worker = experiment { body ->
            calls++
            if (create && calls == 1) {
                check(body.has("tools"))
                answer(
                    "",
                    obj(
                        "name" to "skill_manage",
                        "arguments" to
                            obj(
                                    "name" to "tc-delivery-review",
                                    "action" to "create",
                                    "content" to goal.skillText("zh", goal.phrasings("zh").first()),
                                )
                                .toString(),
                    ),
                )
            } else answer(expected)
        }
        assertTrue(worker.step { true })
        assertEquals("observed", states().last())
        assertEquals(if (create) 2 else 1, calls)
        report("ORIGIN_REVIEW root=${origin(t)} calls=$calls drafts=${drafts().size}")
    }

    private fun drafts() = db.rows("SELECT id FROM skill_draft") { it.getText(0) }

    private fun accept(id: String) =
        db.reviewSkill(operation(0).put("id", id).put("action", "approve"))

    @Test
    fun distinctDraftThenThirdAndRevocation() {
        setupOrigins()
        val first = capture("谁负责回滚？")
        review(first)
        assertTrue(drafts().isEmpty())
        val same = capture("谁来确认回滚预案？", first.getString("meeting"), 4000L)
        assertFalse(approve(same))
        assertTrue(drafts().isEmpty())
        val second = capture("谁来确认回滚预案？")
        assertNotEquals(origin(first), origin(second))
        review(second, true)
        val id = drafts().single()
        assertNotNull(db.skillDraft(id))
        val third = capture("回滚计划准备好了吗？")
        review(third)
        assertEquals(listOf(id), drafts())
        restart()
        assertNotNull(db.skillDraft(id))
        revoke(first)
        assertNull(db.skillDraft(id))
        assertTrue(runCatching { accept(id) }.isFailure)
        assertTrue(db.cards("realm<>''").isEmpty())
        report("ORIGIN_MATRIX single=0 same=0 independent=1 third=1 afterRevoke=0")
    }

    @Test
    fun skipInvalidOrSameFirstCandidateAndNeverReplaceSealedPeer() {
        setupOrigins()
        val earlier = capture("谁负责回滚？")
        val latest = capture("谁来确认回滚预案？")
        assertTrue(approve(earlier))
        assertTrue(approve(latest))
        val copy = capture("回滚计划准备好了吗？", latest.getString("meeting"))
        val independent = capture("回滚方案能确认吗？")
        fun peer(t: JSONObject) = db.studyPreview(t).getJSONObject("peer").getString("A")
        assertEquals("谁负责回滚？", peer(copy))
        assertEquals("谁来确认回滚预案？", peer(independent))
        val stale = db.studyPreview(independent).getString("ticket")
        revoke(latest)
        restart()
        assertEquals("谁负责回滚？", peer(independent))
        assertTrue(
            runCatching {
                    db.queueStudy(
                        independent.put("confirmed", true).put("reflect", true).put("ticket", stale)
                    )
                }
                .isFailure
        )
        assertTrue(approve(independent))
        val job = jobs().last()
        val p = db.studyPair(independent.getString("meeting"), independent.getLong("n"), 2L)!!
        revoke(earlier)
        restart()
        assertNull(db.boundPlan(job, p))
        var calls = 0
        repeat(4) {
            experiment {
                    calls++
                    answer("NONE")
                }
                .step { true }
        }
        assertEquals(0, calls)
        report(
            "ORIGIN_PEER skippedSame=1 skippedRevoked=1 staleTicket=denied stalePlan=denied sends=0"
        )
    }

    @Test
    fun revalidatePublishedProofAndRefuseMissingProvider() {
        setupOrigins()
        val first = capture("谁负责回滚？")
        val second = capture("谁来确认回滚预案？")
        review(first)
        review(second, true)
        accept(drafts().single())
        val card = db.cards("realm<>''").single()
        val index = HermesIndex(db, api)
        assertTrue(index.step { true })
        assertTrue(db.skillReady(card))
        val job = jobs().first()
        assertTrue(index.search(job, "回滚") { true }.length() > 0)
        HermesOrigins.resolve = null
        assertFalse(db.validSkill(card))
        assertTrue(runCatching { db.studyPreview(first) }.isFailure)
        HermesOrigins.resolve = Library::resolveStudyOrigin
        assertTrue(db.validSkill(card))
        revoke(second)
        restart()
        assertFalse(db.validSkill(card))
        assertTrue(runCatching { indexForCurrentDb(job) }.isFailure)
        assertTrue(
            db.projectedObjects(card.realm, db.learningOptions()).none { it.kind == "skill" }
        )
        report(
            "ORIGIN_PUBLISHED confirmed=1 missingProvider=denied revokedSearch=denied revokedMethod=denied"
        )
    }

    private fun indexForCurrentDb(job: String) = HermesIndex(db, api).search(job, "回滚") { true }
}
