// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AttributionTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "attribution-" + UUID.randomUUID() + ".db"
    private var db = Library(ctx, name)
    private val style = "我习惯汇报时先讲结论，再说原因"
    private val rule = "先说结论，再解释原因"

    @After
    fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun archive(id: String) {
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "例会", "进展正常")
    }

    private fun correct(id: String, n: Long, revision: Int, identity: String) =
        obj(
            "meeting" to id,
            "n" to n,
            "expectedRevision" to revision,
            "opId" to UUID.randomUUID().toString(),
            "identity" to identity,
        )

    @Test
    fun unclearVoiceCannotBecomeLearningEvidenceAfterManualRelabel() {
        val id = db.start("QA", "zh")
        val inline = java.util.concurrent.Executor { it.run() }
        val tr = CloudTranscript(db, id, inline, inline, inline, { _, _ -> error("offline") }, {})
        for (clear in listOf(false, true)) {
            tr.appendRoom(
                if (clear) "这是清晰的单人发言" else "这是多人接力的发言",
                null, null, { TurnAction.NOTE }, { fail() },
                speaker = { Identity.SELF }, speakerClear = { clear },
            ) { _, _, _ -> }
        }
        tr.close()
        val rows = db.speakers(id)
        val uncertain = rows.getJSONObject(0)
        assertEquals("UNKNOWN", uncertain.getString("identity"))
        assertFalse(uncertain.getBoolean("clear"))
        assertEquals("SELF", rows.getJSONObject(1).getString("identity"))
        assertTrue(rows.getJSONObject(1).getBoolean("clear"))
        db.correctSpeaker(correct(id, uncertain.getLong("n"), 1, "SELF"))
        assertFalse(db.speakers(id).getJSONObject(0).getBoolean("clear"))
    }

    @Test
    fun editingRepeatedWordsRefreshesOnlyTheSavedRowOnTheListeningPage() {
        val meeting = db.start("QA", "zh")
        val inline = java.util.concurrent.Executor { it.run() }
        val transcript =
            CloudTranscript(db, meeting, inline, inline, inline, { _, _ -> error("offline") }, {})
        val visible = mutableListOf<org.json.JSONObject>()
        for (i in listOf(1, 3, 4, 6)) {
            transcript.appendRoom(
                "重复的话",
                null,
                null,
                { if (i == 3) TurnAction.PARTIAL else TurnAction.NOTE },
                { fail() },
                liveTurn = i,
            ) { text, _, _ ->
                visible.add(obj("role" to "room", "turn" to i, "text" to text))
            }
        }
        visible.add(0, obj("role" to "coach", "turn" to 4, "text" to "重复的话"))
        transcript.close()
        val n = db.speakers(meeting).getJSONObject(1).getLong("n")
        db.correctSpeaker(correct(meeting, n, 1, "OTHER").put("text", "修订内容"))
        transcript.refreshLine(visible, n, db.speakers(meeting).getJSONObject(1).getString("text"))
        transcript.refreshLine(visible, -1, "缺失")
        assertEquals(
            listOf("重复的话", "重复的话", "重复的话", "修订内容", "重复的话"),
            visible.map { it.getString("text") },
        )
    }

    @Test
    fun onlyConfirmedOwnerCanTeachAndCorrectionsInvalidateEvidence() {
        val id = db.start("QA", "zh", scene = "briefing", styleConsent = 1)
        db.line(id, "room", style)
        db.roomLine(id, style, identity = Identity.OTHER)
        val n = db.roomLine(id, style)
        archive(id)
        assertNull(db.nextStyle(1))
        assertEquals(3, db.speakers(id).length())
        val change = correct(id, n, 1, "SELF")
        repeat(2) { assertTrue(db.correctSpeaker(change)) }
        assertFalse(db.queueConfirmedTurn(id, n, 1L, 1))
        assertTrue(db.queueConfirmedTurn(id, n, 2L, 1))
        assertFalse(db.queueConfirmedTurn(id, n, 2L, 1))
        assertTrue(
            processStyle(db, 1, id, { true }, { true }) { text, _, authorize ->
                check(authorize())
                assertEquals(style, text)
                rule
            }
        )
        assertEquals(1, db.candidates(1).length())
        db.editPreference("", rule, id, "briefing", "zh", 1)
        assertEquals(listOf(rule), db.preferencesFor("briefing", "zh"))
        db.correctSpeaker(correct(id, n, 2, "OTHER"))
        db.close()
        db = Library(ctx, name)
        assertTrue(db.preferencesFor("briefing", "zh").isEmpty())
        assertFalse(db.preferenceDetails().getJSONObject(0).getBoolean("active"))
    }

    @Test
    fun repeatedOrUnclearInputDoesNotBecomeLearningMaterial() {
        val id = db.start("QA", "zh", scene = "discussion", styleConsent = 7)
        db.line(id, "coach", style)
        db.roomLine(id, style, identity = Identity.SELF)
        archive(id)
        assertNull(db.nextStyle(7))
        val unknown = db.start("QA", "zh", scene = "discussion", styleConsent = 7)
        db.roomLine(unknown, style, identity = Identity.SELF, clear = false)
        archive(unknown)
        assertNull(db.nextStyle(7))
    }

    @Test
    fun onlyOwnerGetsDraftAndCorrectionDoesNotDeleteAcceptedTasks() {
        val id = db.start("例会", "zh")
        for (label in Identity.entries) db.roomLine(id, "我周五补排期", identity = label)
        db.roomLine(id, "他说我周五补排期", identity = Identity.SELF)
        archive(id)
        assertEquals(1, db.tasks().length())
        val draft = db.tasks().getJSONObject(0)
        assertEquals("draft", draft.getString("status"))
        db.changeTask(draft.put("status", "open"))
        db.delete(id)
        assertEquals("open", db.tasks().getJSONObject(0).getString("status"))
        assertEquals("", db.tasks().getJSONObject(0).getString("meeting"))
    }

    @Test
    fun promiseLinksTheRightTurnAndSurvivesReorderingButNotReattribution() {
        val id = db.start("例会", "zh")
        val phrase = "我周五补排期"
        db.roomLine(id, phrase, identity = Identity.OTHER)
        val n = db.roomLine(id, phrase, identity = Identity.SELF)
        db.roomLine(id, phrase)
        db.roomLine(id, "他说我明天整理报告", identity = Identity.SELF)
        db.exec(
            "UPDATE meetings SET started=? WHERE id=?",
            java.time.Instant.parse("2026-12-13T16:30:00Z").toEpochMilli().toString(),
            id,
        )
        db.exec("UPDATE meeting_context SET zone='Asia/Shanghai' WHERE meeting=?", id)
        db.finish(id)
        db.saveArchive(db.pending().single(), "例会", "- [ ] 我周五补排期。\n- [ ] 提交资料")
        val rows = db.tasks()
        assertEquals(2, rows.length())
        val draft = (0..1).map(rows::getJSONObject).single { it.optLong("sourceTurn") == n }
        assertEquals("2026-12-18", draft.getString("due"))
        assertEquals("draft", draft.getString("status"))
        val other = (0..1).map(rows::getJSONObject).single { !it.has("sourceTurn") }
        db.changeTask(other.put("status", "open"))
        db.changeTask(draft.put("status", "open").put("title", "补一版排期"))
        val order = org.json.JSONArray().put(other.getString("id")).put(draft.getString("id"))
        db.orderTasks(order)
        db.close()
        db = Library(ctx, name)
        assertEquals(n, db.tasks().getJSONObject(1).getLong("sourceTurn"))
        assertEquals(1L, db.tasks().getJSONObject(1).getLong("sourceRevision"))
        db.correctSpeaker(correct(id, n, 1, "OTHER"))
        val kept = db.tasks().getJSONObject(1)
        assertFalse(kept.has("sourceTurn"))
        assertEquals("", kept.getString("meeting"))
        assertEquals("补一版排期", kept.getString("title"))
        assertEquals("open", kept.getString("status"))
        assertEquals(id, db.tasks().getJSONObject(0).getString("meeting"))
        assertTrue(runCatching { db.changeTask(draft.put("status", "done")) }.isFailure)
    }

    @Test
    fun noPersonalTasksForQuotedUncertainOrRepeatedSuggestions() {
        for (lines in
            listOf(
                listOf("小王说：", "嗯", "我周五补排期"),
                listOf("我转述他的原话", "我明天交报告"),
                listOf("我周五补排期", "刚才那句是转述"),
                listOf("我会游泳"),
                listOf("我周五收到发票"),
                listOf("我明天发现有问题"),
                listOf("我来得及吗"),
                listOf("我周五可能提交报告"),
                listOf("I'll send the report tomorrow.", "I was quoting Alex."),
                listOf("I will not send it"),
                listOf("我明天整理材料。"),
            )) {
            val id = db.start("例会", "zh")
            db.line(id, "coach", "我明天整理材料")
            for (line in lines) db.roomLine(id, line, identity = Identity.SELF)
            archive(id)
            assertEquals(lines.toString(), 0, db.tasks().length())
        }
        val id = db.start("例会", "zh")
        db.roomLine(id, "我明天发报告", identity = Identity.OTHER)
        db.roomLine(id, "我周五补排期")
        db.finish(id)
        db.saveArchive(db.pending().single(), "例会", "- [ ] 我明天发报告\n- [ ] 我周五补排期")
        assertEquals(0, db.tasks().length())
    }

    @Test
    fun mixedDatesStayBlankAndDismissedTasksDoNotReturnOnUnrelatedEdits() {
        val id = db.start("例会", "zh")
        db.roomLine(id, "我明天周五补排期", identity = Identity.SELF)
        db.roomLine(id, "I’ll send the report tomorrow.", identity = Identity.SELF)
        val unrelated = db.roomLine(id, "会议结束")
        db.exec(
            "UPDATE meetings SET started=? WHERE id=?",
            java.time.Instant.parse("2026-12-13T16:30:00Z").toEpochMilli().toString(),
            id,
        )
        db.exec("UPDATE meeting_context SET zone='Asia/Shanghai' WHERE meeting=?", id)
        archive(id)
        val rows = db.tasks()
        assertEquals(2, rows.length())
        val ambiguous =
            (0..1).map(rows::getJSONObject).single { it.getString("title").startsWith("我") }
        assertEquals("", ambiguous.getString("due"))
        db.changeTask(ambiguous.put("status", "delete"))
        db.correctSpeaker(correct(id, unrelated, 1, "OTHER"))
        assertEquals(1, db.tasks().length())
        assertEquals("2026-12-15", db.tasks().getJSONObject(0).getString("due"))
    }

    @Test
    fun manualConfirmationKeepsTheTaskButChangingTheSourceDetachesIt() {
        val id = db.start("例会", "zh")
        val n = db.roomLine(id, "我周五补一版排期", identity = Identity.SELF)
        archive(id)
        val task = db.tasks().getJSONObject(0)
        db.changeTask(task.put("status", "open"))
        db.correctSpeaker(correct(id, n, 1, "SELF"))
        assertEquals(1, db.tasks().length())
        assertEquals(2L, db.tasks().getJSONObject(0).getLong("sourceRevision"))
        db.correctSpeaker(correct(id, n, 2, "SELF").put("text", "我明天交报告"))
        val rows = db.tasks()
        assertEquals(2, rows.length())
        assertEquals("draft", rows.getJSONObject(0).getString("status"))
        assertEquals("open", rows.getJSONObject(1).getString("status"))
        assertEquals("", rows.getJSONObject(1).getString("meeting"))
        assertFalse(rows.getJSONObject(1).has("sourceTurn"))
        val moved = db.changeTask(rows.getJSONObject(0).put("status", "open").put("meeting", ""))
        assertFalse(moved.getJSONObject(0).has("sourceTurn"))
        db.correctSpeaker(correct(id, n, 3, "OTHER"))
        assertEquals(2, db.tasks().length())
    }

    @Test
    fun shadowDoesNotSuppressOrdinaryQuestions() {
        assertFalse(OwnerPolicy.live)
        for (action in TurnAction.entries) assertEquals(
            action,
            ownerDecision(action, Identity.UNKNOWN),
        )
        assertEquals(TurnAction.NOTE, ownerDecision(TurnAction.REPLY, Identity.SELF))
        assertEquals(TurnAction.DROP, ownerDecision(TurnAction.DROP, Identity.SELF))
    }

    @Test
    fun correctedWordsSuspendTheSummaryAndLateAsrCannotOverwriteThem() {
        val id = db.start("例会", "zh")
        val n = db.roomLine(id, "周四交付")
        archive(id)
        val revised = correct(id, n, 1, "SELF").put("text", "周五交付")
        db.correctSpeaker(revised)
        db.correct(id, n, "周四交付")
        assertEquals("周五交付", db.speakers(id).getJSONObject(0).getString("text"))
        assertEquals(
            0,
            db.rows("SELECT enabled FROM docs WHERE id=?", id) { it.getLong(0) }.single().toInt(),
        )
        assertFalse(db.search("进展正常", "", id).any { it.id == id })
    }

    @Test
    fun eraseLabelsKeepsManualPreferencesAndAcceptedTasks() {
        val id = db.start("例会", "zh", scene = "discussion", styleConsent = 1)
        db.roomLine(id, "我周五补排期", identity = Identity.SELF)
        db.roomLine(id, style, identity = Identity.SELF)
        archive(id)
        db.changeTask(db.tasks().getJSONObject(0).put("status", "open"))
        db.editPreference("", "先给结论")
        val row = db.preferenceDetails().getJSONObject(0)
        fun change(row: org.json.JSONObject, action: String) =
            row.put("action", action)
                .put("opId", UUID.randomUUID().toString())
                .put("expectedRevision", row.getLong("revision"))
        val paused = db.controlPreference(change(row, "pause")).getJSONObject(0)
        assertEquals(paused.toString(), db.controlPreference(row).getJSONObject(0).toString())
        change(row, "pause")
        assertTrue(db.preferencesFor("discussion", "zh").isEmpty())
        assertTrue(runCatching { db.controlPreference(row) }.isFailure)
        db.controlPreference(change(paused, "resume"))
        repeat(2) { db.eraseSpeakerHistory() }
        assertEquals("open", db.tasks().getJSONObject(0).getString("status"))
        assertEquals("UNKNOWN", db.speakers(id).getJSONObject(0).getString("identity"))
        assertNotNull(db.document(id))
        assertEquals(listOf("先给结论"), db.preferencesFor("discussion", "zh"))
        assertNull(db.nextStyle(1))
    }
}
