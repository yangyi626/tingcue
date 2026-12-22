// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

/** Native projection, real SQLite and app request path. Network responses stay inside OkHttp. */
internal class NativeLiveSkillTest : ApprovalFixture() {
    private val api
        get() = (app.applicationContext as HermesApplication).learningPort

    private val scope
        get() = MeetingScope("QA", anchor, "QA")

    private val inline = Executor { it.run() }
    private val files = LearningFiles(app)

    private fun projected(): MethodCard {
        options(use = true)
        val method = confirm(proposal())
        val worker = HermesIndex(db, api)
        var count = 0
        while (worker.step { true }) check(++count < 8)
        assertTrue(db.skillReady(method))
        restart()
        return method
    }

    private fun input() =
        cueEvidence("这周能上线吗？", "discussion", "QA", "", "", emptyList(), 0L, PersonalContext()).input

    private fun prepared(
        scope: MeetingScope = this.scope,
        role: String = "",
        lang: String = "zh",
        scene: String = "discussion",
    ) = LiveSkills().apply { prepare(inline) { db.liveSkills(scope, scene, lang, role) { true } } }

    private fun decision(
        session: LiveSkills,
        expected: MethodCard?,
        inspect: (String) -> Unit,
    ): SkillChoice? {
        val fence = ContextFence()
        val metrics = TurnMetrics(SystemClock.elapsedRealtime())
        val input = input()
        val choice = session.choose(input, metrics, true)
        if (expected != null) {
            assertNotNull(metrics.appendTo(obj("timings" to obj())).toString(), choice)
            assertEquals(expected.id, choice!!.hit.id)
            assertEquals(expected.revision, choice.hit.revision)
            assertTrue(choice.hit.source.turn > 0)
        } else assertNull(choice)
        withAnswerStream(
            listOf(if (expected == null) "REPLY|先核实上线条件。" else "REPLY|[M]"),
            inspect,
        ) { agent ->
            val result = fence.decide(0, agent, input, "zh", metrics, emptyList(), choice)!!
            assertEquals(TurnAction.REPLY, result.action)
            assertEquals(expected?.action ?: "先核实上线条件。", result.sentence)
            if (choice != null) {
                val answer =
                    CueEvidence.review(result.sentence, input, "zh", metrics, checkOnly = true)
                assertEquals(expected!!.action, answer)
                choice.checked(answer!!)
            }
        }
        return choice
    }

    @Test
    fun selectedProjectAndPinMustRemainAuthorizedUntilPlayback() {
        db.memory.command("memory.enable", obj("enabled" to true))
        db.memory.command("memory.create", obj("name" to "QA"))
        val project = db.live.frame.scope!!.projectId
        val version = db.rows("SELECT updated FROM docs WHERE id=?", anchor) { it.getLong(0) }.single()
        val pin = obj("projectId" to project, "docId" to anchor, "version" to version)
        db.memory.command("memory.extract", pin)
        val method = projected()
        try {
            val active = prepared()
            val first = decision(active, method) {}!!
            db.memory.command("memory.create", obj("name" to "QA"))
            assertFalse(first.current())
            decision(prepared(), null) {}
            db.memory.command("memory.select", obj("projectId" to project))
            val next = decision(prepared(), method) {}!!
            assertFalse(first.current())
            db.memory.command("memory.revoke", pin)
            assertFalse(next.current())
            decision(prepared(), null) {}
            restart()
            decision(prepared(), null) {}
            assertTrue(db.rows("SELECT 1 FROM hermes_projection") { true }.isEmpty())
            assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isNotEmpty())
        } finally {
            files.erase(db.learningOptions().profile, method.realm)
        }
    }

    @Test
    fun onlyApprovedCurrentOptionChangesTheLiveBody() {
        val card = projected()
        try {
            val requests = mutableListOf<String>()
            decision(LiveSkills().apply { prepare(inline) { null } }, null) { requests += it }
            options(use = false)
            val observing = prepared()
            decision(observing, null) { requests += it }
            val metrics = TurnMetrics(0)
            assertNull(observing.choose(input(), metrics, true))
            assertTrue(metrics.appendTo(obj("timings" to obj())).toString().contains("MATCH"))
            assertEquals(requests[0], requests[1])
            options(use = true)
            val session = prepared()
            val choice = decision(session, card) { requests += it }!!
            assertEquals(3, requests.size)
            assertTrue(requests.last().contains(card.action))
            assertTrue(requests.last().contains(card.boundary))
            for (term in
                listOf(
                    anchor,
                    card.id,
                    card.realm,
                    choice.hit.source.doc,
                    "SKILL.md",
                    "Provenance",
                    "周五上线",
                    "谁负责回滚",
                )) assertFalse(requests.last().contains(term))
            val doc = db.start("Review", "zh", pinned = anchor, scene = "discussion")
            val q = db.roomLine(doc, "这周能上线吗？")
            db.recordInputs(doc, 1, emptyList(), card.action, method = choice, question = q)
            val n =
                db.rows("SELECT n FROM turns WHERE role='coach' AND meeting=?", doc) {
                        it.getLong(0)
                    }
                    .single()
            assertFalse(db.cueSkill(n)!!.getBoolean("played"))
            choice.started { db.markSkillPlayed(it) }
            assertTrue(db.cueSkill(n)!!.getBoolean("played"))
            session.close()
            assertFalse(choice.current())
            restart()
            assertEquals(card.id, db.cueSkill(n)!!.getString("id"))
        } finally {
            files.erase(db.learningOptions().profile, card.realm)
        }
    }

    @Test
    fun revokeBeforeCoachCommitLeavesRoomAndNoMethodTrace() {
        val card = projected()
        try {
            val session = prepared()
            val choice = decision(session, card) {}
            val doc = db.start("Review", "zh", pinned = anchor, scene = "discussion")
            val tasks = java.util.ArrayDeque<Runnable>()
            val pipe =
                CloudTranscript(
                    db,
                    doc,
                    Executor { tasks.addLast(it) },
                    inline,
                    inline,
                    { _, _ -> error("unused") },
                    {},
                )
            pipe.appendRoom(
                "这周能上线吗？",
                null,
                null,
                { TurnAction.REPLY },
                { fail("screen") },
                liveTurn = 1,
            ) { _, _, _ ->
            }
            pipe.coach(
                1,
                card.action,
                listOf(InputSource("style", "restricted", 1)),
                method = choice,
            )
            options(use = false)
            session.close()
            pipe.close()
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            restart()
            assertEquals(
                listOf("room"),
                db.rows("SELECT role FROM turns WHERE meeting=?", doc) { it.getText(0) },
            )
            assertTrue(db.rows("SELECT 1 FROM tip_source WHERE meeting=?", doc) { true }.isEmpty())
            assertTrue(db.rows("SELECT 1 FROM hermes_feedback") { true }.isEmpty())
            assertFalse(choice!!.mayArchive())
        } finally {
            files.erase(db.learningOptions().profile, card.realm)
        }
    }

    @Test
    fun rejectOtherRoleScopeCorruptedFileAndRevokedSource() {
        val card = projected()
        try {
            val other = makeAnchor()
            for (session in
                listOf(
                    prepared(role = "Chair"),
                    prepared(lang = "en"),
                    prepared(scene = "speech"),
                    prepared(scope.copy(pin = other)),
                    prepared(scope.copy(pin = "")),
                    prepared(scope.copy(project = "")),
                )) assertNull(session.choose(input(), TurnMetrics(0), true))
            val original = prepared()
            val choice = original.choose(input(), TurnMetrics(0), true)!!
            val entry =
                db.rows("SELECT locator FROM hermes_projection WHERE object_id=?", card.id) {
                        it.getText(0)
                    }
                    .single()
            val dir = files.locate(db.learningOptions().profile, card.realm, entry)
            val path = File(dir, "skills/tc-delivery-review/SKILL.md")
            assertTrue(path.isFile)
            path.appendText("untrusted")
            assertNull(prepared().choose(input(), TurnMetrics(0), true))
            path.writeText(card.skillText())
            val fresh = prepared()
            assertNotNull(fresh.choose(input(), TurnMetrics(0), true))
            val proof = choice.hit.source
            correct(proof.doc, proof.turn, "OTHER", proof.revision)
            assertFalse(choice.current())
            assertNull(fresh.choose(input(), TurnMetrics(0), true))
            assertNull(prepared().choose(input(), TurnMetrics(0), true))
        } finally {
            files.erase(db.learningOptions().profile, card.realm)
        }
    }

    @Test
    fun forgetErasesOnlyMethodAdviceAndKeepsTheInfluenceBoundary() {
        val card = projected()
        try {
            val session = prepared()
            val choice = decision(session, card) {}!!
            val doc = db.start("Review", "zh", pinned = anchor, scene = "discussion")
            val q = db.roomLine(doc, "这周能上线吗？")
            val sources = listOf(InputSource("style", "limited", 1))
            db.recordInputs(doc, 1, sources, card.action, method = choice, question = q)
            val cue =
                db.rows("SELECT n FROM turns WHERE meeting=? AND role='coach'", doc) {
                        it.getLong(0)
                    }
                    .single()
            assertNotNull(db.cueSkill(cue))
            val later = db.roomLine(doc, "接下来我来处理。")
            db.recordInputs(doc, 2, sources, "先查清验收条件。")
            db.finish(doc)
            db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
            session.close()
            db.reviewSkill(action(card.id, card.revision, "forget"))
            restart()
            assertNull(db.cueSkill(cue))
            assertEquals(
                listOf("这周能上线吗？", "接下来我来处理。"),
                db.rows("SELECT body FROM turns WHERE meeting=? AND role='room' ORDER BY n", doc) {
                    it.getText(0)
                },
            )
            assertEquals(
                listOf("", "先查清验收条件。"),
                db.rows("SELECT body FROM turns WHERE meeting=? AND role='coach' ORDER BY n", doc) {
                    it.getText(0)
                },
            )
            assertEquals(
                listOf(2L),
                db.rows("SELECT turn FROM tip_source WHERE meeting=?", doc) { it.getLong(0) },
            )
            assertTrue(
                db.rows(
                        "SELECT 1 FROM turns WHERE role='coach' AND meeting=? AND n<?",
                        doc,
                        later.toString(),
                    ) {
                        true
                    }
                    .isNotEmpty()
            )
            assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
        } finally {
            files.erase(db.learningOptions().profile, card.realm)
        }
    }

    @Test
    fun revokeDuringWriterTransactionRollsBackAdviceAndAttribution() {
        val card = projected()
        try {
            val session = prepared()
            val initial = decision(session, card) {}!!
            val doc = db.start("Review", "zh", pinned = anchor, scene = "discussion")
            val q = db.roomLine(doc, "这周能上线吗？")
            val choice =
                SkillChoice(
                    initial.hit,
                    initial.voice,
                    {
                        db.rows("SELECT 1 FROM turns WHERE meeting=? AND role='coach'", doc) {
                                true
                            }
                            .isEmpty()
                    },
                    { true },
                    TurnMetrics(0),
                )
            choice.checked(card.action)
            db.recordInputs(
                doc,
                1,
                listOf(InputSource("style", "limited", 1)),
                card.action,
                method = choice,
                question = q,
            )
            session.close()
            restart()
            assertEquals(
                listOf("room"),
                db.rows("SELECT role FROM turns WHERE meeting=?", doc) { it.getText(0) },
            )
            assertTrue(db.rows("SELECT 1 FROM tip_source WHERE meeting=?", doc) { true }.isEmpty())
            assertTrue(db.rows("SELECT 1 FROM hermes_feedback") { true }.isEmpty())
        } finally {
            files.erase(db.learningOptions().profile, card.realm)
        }
    }
}
