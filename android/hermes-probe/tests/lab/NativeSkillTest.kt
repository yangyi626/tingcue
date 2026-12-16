// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** No fake skill writes or reads. The broker supplies only the model's chat choices. */
internal class NativeSkillTest : ReviewFixture() {
    private val goal = DeliveryCheck.ROLLBACK
    private val methods = goal.phrasings("zh")
    private val nameOnDisk = "tc-delivery-review"

    private fun tool(name: String, args: JSONObject) =
        answer("", obj("name" to name, "arguments" to args.toString()))

    private fun read() = tool("skill_view", obj("name" to nameOnDisk))

    private fun write(index: Int, action: String) =
        tool(
            "skill_manage",
            obj(
                "name" to nameOnDisk,
                "action" to action,
                "content" to goal.skillText("zh", methods[index]),
            ),
        )

    private fun review(turn: JSONObject, stages: List<JSONObject> = emptyList()) {
        assertTrue(approve(turn))
        val reply = contract(turn)
        val calls = mutableListOf<JSONObject>()
        val worker = experiment { body ->
            val index = calls.size
            calls += body
            stages.getOrElse(index) { answer(reply) }
        }
        assertTrue(worker.step { true })
        assertEquals("observed", states().last())
        assertEquals(stages.size + 1, calls.size)
        for (call in calls) {
            assertFalse(call.toString().contains("skill_dir"))
            assertFalse(call.toString().contains("files/"))
            assertFalse(call.toString().contains(db.learningOptions().profile))
            assertFalse(call.toString().contains(turn.getString("meeting")))
        }
        if (stages.isNotEmpty()) assertTrue(calls.first().has("tools"))
    }

    private fun pending() = db.rows("SELECT id FROM skill_draft") { it.getText(0) }

    private fun draft() = db.skillDraft(pending().single())!!

    private fun approveDraft(d: SkillDraft) =
        db.reviewSkill(operation(d.method.revision).put("action", "approve").put("id", d.id))

    private fun drain() {
        val index = HermesIndex(db, api)
        var n = 0
        while (index.step { true }) check(n++ < 5)
        assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isEmpty())
    }

    private fun location(): File {
        val token =
            db.rows("SELECT locator FROM hermes_projection WHERE kind='skill'") { it.getText(0) }
                .single()
        return File(
            LearningFiles(app).locate(db.learningOptions().profile, scopes().single(), token),
            "skills/$nameOnDisk/SKILL.md",
        )
    }

    @Test
    fun twoIndependentExchangesThenReadAndEditOneNativeSkill() {
        options()
        val first = record()
        review(first)
        assertTrue(pending().isEmpty())
        assertFalse(approve(record()))
        assertTrue(pending().isEmpty())
        val second = record("谁来确认回滚预案？")
        val preview = db.studyPreview(second)
        assertEquals("谁负责回滚？", preview.getJSONObject("peer").getString("A"))
        review(second, listOf(write(0, "create")))
        assertTrue(db.cards("current=1").isEmpty())
        val initial = draft()
        assertEquals(2, initial.proofs.distinct().size)
        assertEquals(methods[0], initial.method.action)
        restart()
        val profile = db.learningOptions().profile
        val scope = scopes().single()
        try {
            assertEquals(initial, draft())
            approveDraft(initial)
            assertFalse(db.skillReady(db.currentSkill(scope)!!))
            drain()
            val path = location()
            val text = path.readText()
            assertEquals(initial.method.skillText(), text)
            restart()
            assertTrue(db.skillReady(db.currentSkill(scope)!!))
            val third = record("回滚计划准备好了吗？")
            assertEquals(methods[0], db.studyPreview(third).getString("method"))
            review(third, listOf(read(), write(1, "edit")))
            val edit = draft()
            assertEquals(initial.method.id, edit.method.id)
            assertEquals(methods[0], edit.previous?.action)
            assertEquals(methods[1], edit.method.action)
            assertEquals(text, path.readText())
            assertEquals(methods[0], db.currentSkill(scope)?.action)
            approveDraft(edit)
            restart()
            drain()
            assertFalse(path.exists())
            val changed = location()
            assertEquals(edit.method.skillText(), changed.readText())
            assertEquals(2L, db.currentSkill(scope)!!.revision)
            assertEquals(listOf(1L, 2L), db.cards("realm=?", scope).map { it.revision }.sorted())
            assertTrue(pending().isEmpty())
            assertEquals(
                6L,
                db.rows("SELECT requests FROM review_budget") { it.getLong(0) }.single(),
            )
            val reject = record("谁负责确认回滚条件？")
            assertTrue(approve(reject))
            assertTrue(experiment { write(0, "edit") }.step { true })
            assertEquals("rejected", states().last())
            assertEquals(edit.method.skillText(), changed.readText())
            assertTrue(pending().isEmpty())
            correct(second.getString("meeting"), second.getLong("n"), "OTHER", 2)
            restart()
            drain()
            assertTrue(db.cards("realm=?", scope).isEmpty())
            assertFalse(changed.exists())
            assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
        } finally {
            LearningFiles(app).erase(profile, scope)
        }
    }

    @Test
    fun unauthorizedArgumentsNeverReachNativeExecution() {
        options()
        review(record())
        val examples =
            listOf(
                obj("action" to "write_file", "file_path" to "scripts/x.py"),
                obj(
                    "action" to "create",
                    "name" to "../escape",
                    "content" to goal.skillText("zh", methods[0]),
                ),
                obj("action" to "create", "content" to goal.skillText("zh", methods[0]) + "\u200b"),
                obj(
                    "action" to "create",
                    "content" to goal.skillText("zh", methods[0]),
                    "category" to "extra",
                ),
            )
        examples.forEachIndexed { idx, bad ->
            if (!bad.has("name")) bad.put("name", nameOnDisk)
            val turn = record(listOf("谁来回滚？", "如何回滚呢？", "回滚条件是什么？", "回滚有谁负责？")[idx])
            assertTrue(approve(turn))
            assertTrue(experiment { tool("skill_manage", bad) }.step { true })
            assertEquals("rejected", states().last())
            assertTrue(pending().isEmpty())
        }
        assertEquals(5L, db.rows("SELECT requests FROM review_budget") { it.getLong(0) }.single())
    }

    @Test
    fun queuedPairBindsExactlyThePreviousPreview() {
        options()
        val first = record()
        val next = record("谁核对回滚方案？")
        val a = contract(first)
        val b = contract(next)
        assertTrue(approve(first))
        assertTrue(db.studyPreview(next).has("peer"))
        assertTrue(approve(next))
        val answers = listOf(answer(a), write(1, "create"), answer(b))
        var sends = 0
        val reviewer = experiment { answers[sends++] }
        assertTrue(reviewer.step { true })
        assertEquals(listOf("observed", "queued"), states())
        restart()
        assertTrue(experiment { answers[sends++] }.step { true })
        assertEquals(3, sends)
        assertEquals(methods[1], draft().method.action)
        assertEquals(2, draft().proofs.size)
    }
}
