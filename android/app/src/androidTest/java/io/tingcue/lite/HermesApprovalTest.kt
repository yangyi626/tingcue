// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Android transaction/validator tests. Synthetic tool results, never native-call evidence. */
internal open class ApprovalFixture : StudyFixture() {
    fun observe(
        turn: JSONObject,
        index: Int? = null,
        transform: (JSONObject) -> Unit = {},
    ): String {
        assertTrue(approve(turn))
        val job = jobs().last()
        val pair = db.studyPair(turn.getString("meeting"), turn.getLong("n"), 2)!!
        val plan = db.boundPlan(job, pair)!!
        val s = pair.sample
        val reply = obj()
        if (index != null) {
            val file = s.check.skillText(s.scope.lang, s.check.phrasings(s.scope.lang)[index])
            reply
                .put("owner", "agent")
                .put("digest", skillHash(file))
                .put("draft", file)
                .put("read", plan.base != null)
                .put("operation", if (plan.base != null) "edit" else "create")
        }
        transform(reply)
        db.transaction {
            db.finishObservation(
                NativeTask(job, pair, db.learningOptions(), plan.base?.revision ?: 0L, plan),
                reply,
                JSONObject(s.contract()).toString(),
            )
        }
        return job
    }

    fun draft() = db.skillDraft(db.rows("SELECT id FROM skill_draft") { it.getText(0) }.single())!!

    fun action(id: String, revision: Long, op: String) =
        operation(revision).put("action", op).put("id", id)

    fun proposal(): SkillDraft {
        observe(record())
        observe(record("谁来确认回滚条件？"), 0)
        return draft()
    }

    fun confirm(d: SkillDraft): MethodCard {
        db.reviewSkill(action(d.id, d.method.revision, "approve"))
        return db.currentSkill(d.method.realm)!!
    }
}

internal class HermesApprovalTest : ApprovalFixture() {
    @Test
    fun doubleApprovalOneRevisionAndManualOwnership() {
        options()
        val proposal = proposal()
        val executor = Executors.newFixedThreadPool(2)
        val gate = CountDownLatch(1)
        try {
            val results =
                (0..1).map {
                    executor.submit<Boolean> {
                        gate.await()
                        runCatching { confirm(proposal) }.isSuccess
                    }
                }
            gate.countDown()
            assertEquals(1, results.count { it.get(3, TimeUnit.SECONDS) })
        } finally {
            executor.shutdownNow()
        }
        val id = proposal.method.id
        assertEquals(1L, db.cards("id=?", id).single().revision)
        val next = record("回滚方案要怎么做？")
        val old = db.studyPreview(next)
        assertTrue(old.has("method"))
        val revise = action(id, 1, "edit").put("method", "回滚方案准备好了吗？")
        db.reviewSkill(revise)
        db.reviewSkill(revise)
        assertTrue(
            runCatching {
                    db.queueStudy(
                        next
                            .put("confirmed", true)
                            .put("reflect", true)
                            .put("ticket", old.getString("ticket"))
                    )
                }
                .isFailure
        )
        val current = db.currentSkill(proposal.method.realm)!!
        assertEquals(2L, current.revision)
        assertEquals("user", db.skillOwner(current))
        assertFalse(db.studyPreview(next).has("method"))
        assertFalse(db.studyPreview(next).has("peer"))
        assertTrue(runCatching { db.reviewSkill(action(id, 1, "pause")) }.isFailure)
        assertTrue(
            runCatching { db.reviewSkill(action(id, 2, "edit").put("method", "小王明天回滚。")) }.isFailure
        )
    }

    @Test
    fun unsafeFileAndStaleBaseAreNeverApproved() {
        options()
        val bad =
            listOf(
                "extra: x",
                "[support](../note)",
                "script.sh",
                "\u200b",
                "\u202e",
                "\u0000",
                "z".repeat(4100),
            )
        val phrases =
            listOf("怎么回滚？", "回滚怎么办？", "回滚条件是什么？", "谁做回滚？", "谁来核对回滚？", "回滚计划有哪些？", "哪个回滚方案？")
        observe(record())
        for ((idx, tail) in bad.withIndex()) {
            val job =
                observe(record(phrases[idx]), 0) { data ->
                    val tampered = data.getString("draft") + tail
                    data.put("draft", tampered).put("digest", skillHash(tampered))
                }
            assertEquals(
                "rejected",
                db.rows("SELECT stage FROM review_run WHERE job=?", job) { it.getText(0) }.single(),
            )
        }
        assertTrue(db.rows("SELECT 1 FROM skill_draft") { true }.isEmpty())
        observe(record("谁准备回滚方案？"), 0)
        val c = confirm(draft())
        observe(record("回滚是否已经安排？"), 1) { it.put("read", false) }
        assertTrue(db.rows("SELECT 1 FROM skill_draft") { true }.isEmpty())
        observe(record("谁可以安排回滚？"), 1)
        val d = draft()
        db.reviewSkill(action(c.id, c.revision, "pause"))
        assertTrue(runCatching { confirm(d) }.isFailure)
        assertEquals("paused", db.currentSkill(c.realm)?.status)
    }

    @Test
    fun missingProjectionRollbackAndHistoryRecheck() {
        options()
        val d = proposal()
        db.exec(
            "CREATE TRIGGER interrupt BEFORE INSERT ON skill_revision BEGIN SELECT RAISE(ABORT,'no space'); END"
        )
        assertTrue(runCatching { confirm(d) }.isFailure)
        assertTrue(db.cards("current=1").isEmpty())
        assertEquals(d, draft())
        db.exec("DROP TRIGGER interrupt")
        val first = confirm(d)
        assertFalse(db.skillReady(first))
        val broken =
            object : LearningPort {
                override fun execute(
                    profile: String,
                    scope: String,
                    operation: String,
                    payload: JSONObject,
                    current: () -> Boolean,
                    exchange: (String) -> String,
                ) = obj("memory" to "0".repeat(64), "skill" to "invalid")
            }
        val index = HermesIndex(db, broken)
        repeat(2) { assertTrue(index.step { true }) }
        assertFalse(index.step { true })
        restart()
        assertFalse(db.skillReady(first))
        assertTrue(db.rows("SELECT 1 FROM hermes_projection") { true }.isEmpty())
        val id = first.id
        db.reviewSkill(action(id, 1, "edit").put("method", "什么情况下需要回滚？"))
        assertTrue(
            runCatching {
                    db.reviewSkill(action(id, 2, "restore").put("from", 1).put("confirmed", false))
                }
                .isFailure
        )
        db.reviewSkill(action(id, 2, "restore").put("from", 1))
        val restored = db.currentSkill(first.realm)!!
        assertEquals(3L, restored.revision)
        assertEquals(first.action, restored.action)
        val source = db.validProof(d.proofs.first(), first.realm)!!.sample
        correct(source.doc, source.turn, "OTHER", 2)
        restart()
        assertNull(db.currentSkill(first.realm))
        assertTrue(
            runCatching { db.reviewSkill(action(id, 3, "restore").put("from", 1)) }.isFailure
        )
        assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
    }

    @Test
    fun counterImmediatelyDisablesOnlyItsOwnScope() {
        options()
        val prior = confirm(proposal())
        assertTrue(approve(record("我们不用确认回滚方案。", pin = makeAnchor()), false))
        assertEquals("active", db.currentSkill(prior.realm)!!.status)
        assertTrue(approve(record("我们不用确认回滚预案。"), false))
        val conflict = db.currentSkill(prior.realm)!!
        assertEquals("conflict", conflict.status)
        assertFalse(db.validSkill(conflict))
        assertTrue(
            runCatching { db.reviewSkill(action(prior.id, 2, "restore").put("from", 1)) }.isFailure
        )
        assertTrue(
            db.projectedObjects(prior.realm, db.learningOptions()).none { it.kind == "skill" }
        )
        assertFalse(db.studyPreview(record("哪些回滚方式？")).has("peer"))
    }

    @Test
    fun sourceChangeBlocksStaleApprovalAndThirdDoesNotDuplicate() {
        options()
        val d = proposal()
        val third = record("谁来准备回滚预案？")
        assertFalse(db.studyPreview(third).has("peer"))
        observe(third)
        assertEquals(d, draft())
        val source = db.validProof(d.proofs.first(), d.method.realm)!!.sample
        correct(source.doc, source.turn, "OTHER", 2)
        restart()
        assertTrue(runCatching { confirm(d) }.isFailure)
        assertTrue(db.rows("SELECT 1 FROM skill_draft") { true }.isEmpty())
        assertTrue(db.cards("current=1").isEmpty())
    }
}
