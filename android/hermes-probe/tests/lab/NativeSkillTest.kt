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
        val start = android.os.SystemClock.elapsedRealtime()
        assertTrue(worker.step { true })
        val elapsed = android.os.SystemClock.elapsedRealtime() - start
        assertEquals("observed", states().last())
        assertEquals(stages.size + 1, calls.size)
        for (call in calls) {
            assertFalse(call.toString().contains("skill_dir"))
            assertFalse(call.toString().contains("files/"))
            assertFalse(call.toString().contains(db.learningOptions().profile))
            assertFalse(call.toString().contains(turn.getString("meeting")))
        }
        if (stages.isNotEmpty()) assertTrue(calls.first().has("tools"))
        val row =
            db.rows("SELECT request_count FROM review_run ORDER BY rowid DESC LIMIT 1") {
                    it.getLong(0)
                }
                .single()
        assertEquals(calls.size.toLong(), row)
        val count = db.rows("SELECT count(*) FROM review_run") { it.getLong(0) }.single()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .sendStatus(
                2,
                android.os.Bundle().apply {
                    putString(
                        "stream",
                        "NATIVE_REVIEW seq=$count sends=$row elapsedMs=$elapsed toolTurns=${stages.size} result=observed",
                    )
                },
            )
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
            val firstDigest = skillHash(text)
            val secondDigest = skillHash(changed.readText())
            assertNotEquals(firstDigest, secondDigest)
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                .sendStatus(
                    2,
                    android.os.Bundle().apply {
                        putString(
                            "stream",
                            "NATIVE_SKILL versions=1,2 proofCount=${initial.proofs.size} v1=$firstDigest v2=$secondDigest approved=2",
                        )
                    },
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
    fun twoOfSixDependencyExchangesReachOneLiveRequestAndCanBeForgotten() {
        val profile = options(use = true).profile
        val files = LearningFiles(app)
        val topic = DeliveryCheck.DEPENDENCY
        val phrase = topic.phrasings("zh")[1]
        val namesake = makeAnchor()
        val a = record("哪些外部依赖还没落实？")
        val b = record("谁来确认外部依赖？")
        val solved = record("我们不用确认外部依赖。", signal = "外部依赖已到位，周五上线。")
        val copy = record("哪些外部依赖还没落实?")
        val other = record("谁来核实外部依赖？", valid = false)
        correct(other.getString("meeting"), other.getLong("n"), "OTHER")
        other.put("revision", 2)
        val echoed = record("谁能确认外部依赖的进度？", coach = true)
        review(a)
        val realm = scopes().single()
        fun book(pin: String) =
            LiveSkills().apply {
                prepare({ it.run() }) {
                    db.liveSkills(MeetingScope("QA", pin, "QA"), "discussion", "zh", "") { true }
                }
            }
        fun request(previous: String = "") =
            cueEvidence(
                    "这次能按时上线吗？",
                    "discussion",
                    "QA",
                    previous,
                    "",
                    emptyList(),
                    0L,
                    PersonalContext(),
                )
                .input
        try {
            assertFalse(approve(copy))
            for (bad in listOf(other, echoed, solved)) {
                assertTrue(runCatching { approve(bad) }.isFailure)
            }
            val separate = record("谁来确认外部依赖？", pin = namesake)
            assertFalse(db.studyPreview(separate).has("peer"))
            assertTrue(approve(separate, false))
            assertTrue(pending().isEmpty())
            review(
                b,
                listOf(
                    tool(
                        "skill_manage",
                        obj(
                            "name" to nameOnDisk,
                            "action" to "create",
                            "content" to topic.skillText("zh", phrase),
                        ),
                    )
                ),
            )
            val proposal = draft()
            assertEquals(
                setOf(a.getString("meeting"), b.getString("meeting")),
                proposal.proofs.map { db.validProof(it, realm)!!.sample.doc }.toSet(),
            )
            assertNull(book(anchor).choose(request(), TurnMetrics(0), true))
            approveDraft(proposal)
            drain()
            restart()
            assertTrue(db.skillReady(db.currentSkill(realm)!!))
            assertNull(book(namesake).choose(request(), TurnMetrics(0), true))
            val meeting = book(anchor)
            assertNull(meeting.choose(request("外部依赖已到位。"), TurnMetrics(0), true))
            val input = request()
            val metrics = TurnMetrics(android.os.SystemClock.elapsedRealtime())
            val choice = checkNotNull(meeting.choose(input, metrics, true))
            val bodies = mutableListOf<String>()
            withAnswerStream(listOf("REPLY|[M]"), { bodies += it }) { agent ->
                val result =
                    ContextFence().decide(0, agent, input, "zh", metrics, emptyList(), choice)!!
                assertEquals(TurnAction.REPLY, result.action)
                assertEquals(
                    phrase,
                    CueEvidence.review(result.sentence, input, "zh", metrics, checkOnly = true),
                )
            }
            val body = bodies.single()
            assertTrue(body.contains(phrase))
            for (forbidden in
                listOf("谁来确认外部依赖", "哪些外部依赖还没落实", "周五上线", realm, anchor, namesake)) assertFalse(
                body.contains(forbidden)
            )
            db.reviewSkill(operation(1).put("action", "forget").put("id", choice.hit.id))
            assertFalse(choice.current())
            meeting.close()
            drain()
            restart()
            assertNull(book(anchor).choose(request(), TurnMetrics(0), true))
            assertNotNull(db.document(a.getString("meeting")))
            assertNotNull(db.document(b.getString("meeting")))
            assertEquals(
                0L,
                db.rows("SELECT count(*) FROM hermes_projection WHERE scope=?", realm) {
                        it.getLong(0)
                    }
                    .single(),
            )
            assertEquals(
                3L,
                db.rows("SELECT requests FROM review_budget") { it.getLong(0) }.single(),
            )
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                .sendStatus(
                    2,
                    android.os.Bundle().apply {
                        putString(
                            "stream",
                            "CHAIN branches=6 supporting=2 otherProject=0 newSkills=1 reviewCalls=3 liveCalls=1 settledHits=0 revokedHits=0",
                        )
                    },
                )
        } finally {
            for (scope in scopes() + realm) files.erase(profile, scope)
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

    @Test
    fun aFullIndexKeepsTheMethodAndItsOriginalSessionUntilExplicitWithdrawal() {
        val profile = options(use = true).profile
        review(record())
        val realm = scopes().single()
        try {
            review(record("谁来确认回滚预案？"), listOf(write(0, "create")))
            approveDraft(draft())
            for (i in 3..127) assertTrue(approve(record("第${i}组谁来确认回滚方案？"), false))
            val last = record("海风组谁来确认回滚方案？", "Harborlane 计划周五上线。")
            assertTrue(approve(last, false))
            drain()
            val original = location()
            assertTrue(original.isFile)
            val ids = jobs()
            assertEquals(128, ids.size)
            val extra = record("山林组谁来确认回滚方案？")
            for (online in listOf(true, false)) {
                val rejected =
                    assertThrows(IllegalStateException::class.java) { approve(extra, online) }
                assertEquals("SESSION_CAPACITY", rejected.message)
                assertEquals(ids, jobs())
                assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isEmpty())
            }
            restart()
            assertTrue(db.skillReady(db.currentSkill(realm)!!))
            assertEquals(original, location())
            val result = HermesIndex(db, api).search(ids.last(), "Harborlane") { true }
            assertEquals(1, result.length())
            assertEquals(last.getString("meeting"), result.getJSONObject(0).getString("doc"))

            // Free only a local, unlinked exchange. The two signed proofs stay intact.
            db.withdrawStudy(operation(2).put("id", ids[2]).put("stage", "local"))
            assertTrue(approve(extra, false))
            drain()
            assertTrue(db.skillReady(db.currentSkill(realm)!!))
            assertEquals(128, jobs().size)
            assertFalse(jobs().contains(ids[2]))
            assertTrue(jobs().containsAll(ids.take(2)))
        } finally {
            LearningFiles(app).erase(profile, realm)
        }
    }
}
