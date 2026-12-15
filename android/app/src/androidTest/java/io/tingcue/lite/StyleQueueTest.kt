// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class StyleQueueTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "qa-style-queue-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)
    private val statement = "我习惯汇报时先讲结论，再说原因"
    private val proposed = "先说结论，再解释原因"
    private var activeConsent: Long? = 7L
    private var idle = true
    private var calls = 0

    @After
    fun dispose() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun restart() {
        db.close()
        db = Library(ctx, name)
    }

    private fun receive(consent: Long? = activeConsent, text: String = statement): String {
        val id = db.start("周会", "zh", scene = "briefing", styleConsent = consent)
        db.line(id, "room", "验收定在周五。")
        db.line(id, "room", text + "。")
        db.line(id, "coach", "我喜欢先讲反例。")
        db.finish(id)
        return id
    }

    private fun archive(id: String): Long {
        val p = db.pending().single { it.id == id }
        return checkNotNull(db.saveArchive(p, "周会", "验收定在周五。"))
    }

    private fun runOne(id: String = "", beforeReturn: () -> Unit = {}): Boolean =
        processStyle(db, activeConsent ?: -1L, id, { it == activeConsent }, { idle }) { sample, lang
            ->
            calls++
            assertEquals(statement, sample)
            assertEquals("zh", lang)
            beforeReturn()
            proposed
        }

    @Test
    fun noRetroactiveOptInEvenIfArchiveWasOffline() {
        val legacy = receive(null)
        val revoked = receive(6L)
        val other = receive(7L, "我希望周五交付")
        restart()
        listOf(legacy, revoked, other).forEach { archive(it) }
        assertFalse(runOne())
        assertEquals(0, calls)
        assertEquals(0, db.candidates(7).length())
        assertEquals(3, db.search("验收", "", browse = true).map { it.id }.distinct().size)
    }

    @Test
    fun activeMeetingDefersWithExactSourceAndNoDuplicateAfterRestart() {
        val id = receive()
        archive(id)
        idle = false
        assertFalse(runOne())
        assertEquals(0, calls)
        restart()
        idle = true
        val job = requireNotNull(db.nextStyle(7))
        assertTrue(runOne())
        assertFalse(db.claimStyle(job))
        restart()
        assertFalse(runOne())
        assertEquals(1, calls)
        val c = db.candidates(7).getJSONObject(0)
        assertEquals(id, c.getString("id"))
        assertEquals(proposed, c.getString("text"))
        assertEquals(statement, c.getString("sample"))
        assertEquals("briefing", c.getString("scene"))
        assertEquals("zh", c.getString("lang"))
        assertTrue(db.preferencesFor("briefing", "zh").isEmpty())
        db.editPreference("", proposed, id, c.getString("scene"), c.getString("lang"), 7)
        restart()
        assertEquals(listOf(proposed), db.preferencesFor("briefing", "zh"))
        assertTrue(db.preferencesFor("discussion", "zh").isEmpty())
        assertTrue(db.preferencesFor("briefing", "en").isEmpty())
        db.editPreference(proposed, "")
        restart()
        assertTrue(db.preferences().isEmpty())
        assertFalse(runOne())
        assertEquals(0, db.candidates(7).length())
    }

    @Test
    fun disablingDuringExtractionCannotRestoreTheCandidateOnReenable() {
        val first = receive()
        val other = receive()
        archive(first)
        archive(other)
        assertTrue(
            runOne(first) {
                activeConsent = 8L
                db.clearCandidates(8)
            }
        )
        restart()
        assertFalse(runOne())
        assertNull(db.nextStyle(7))
        assertEquals(0, db.candidates(7).length())
        assertEquals(0, db.candidates(8).length())
        val fresh = receive()
        archive(fresh)
        db.clearCandidates(8)
        assertTrue(runOne())
        assertEquals(fresh, db.candidates(8).getJSONObject(0).getString("id"))
        assertEquals(2, calls)
    }

    @Test
    fun revisionDeletionAndDismissalCannotRequeueTheSameSource() {
        val id = receive()
        val version = archive(id)
        val job = requireNotNull(db.nextStyle(7))
        db.revise(id, version, "", true, "新的会议决定。")
        assertFalse(db.claimStyle(job))
        val deleted = receive()
        archive(deleted)
        db.delete(deleted)
        assertFalse(runOne())
        val editing = receive()
        val rev = archive(editing)
        assertTrue(runOne(editing) { db.revise(editing, rev, "", false, null) })
        assertEquals(0, db.candidates(7).length())
        val dismiss = receive()
        archive(dismiss)
        assertTrue(runOne())
        db.dismissCandidate(dismiss)
        restart()
        assertFalse(runOne())
        assertEquals(2, calls)
        assertEquals(0, db.candidates(7).length())
    }

    @Test
    fun failedExtractionIsNotRetriedAsAPaidRequestAfterRestart() {
        val id = receive()
        archive(id)
        assertTrue(runCatching { runOne(id) { error("test failure") } }.isFailure)
        restart()
        assertFalse(runOne())
        assertEquals(1, calls)
        assertEquals(0, db.candidates(7).length())
        assertTrue(db.readMeeting(id)!!.getString("text").contains("周五"))
    }

    @Test
    fun explicitStatementsOnlyAndNoAdjacentProjectFacts() {
        assertEquals(
            "I prefer a concise answer",
            styleExample("Budget approved. I prefer a concise answer. Launch Friday."),
        )
        assertNull(styleExample("他举例说，我习惯先讲结论。"))
        assertNull(styleExample("“我希望先说结论”是示例。"))
        assertNull(styleExample("I prefer a brief answer?"))
        assertNull(styleExample("我喜欢先说结论吗？"))
        val id = db.start("项目", "zh", scene = "speech", styleConsent = 7)
        db.line(id, "room", statement + "。")
        db.line(id, "room", "举例说，" + statement + "。")
        db.line(id, "coach", "我喜欢发言时先讲故事。")
        db.finish(id)
        archive(id)
        assertTrue(runOne())
        val c = db.candidates(7).getJSONObject(0)
        assertEquals("speech", c.getString("scene"))
        assertEquals(statement, c.getString("sample"))
    }

    @Test
    fun projectFilterPrecedesRankingAndDisabledSourcesStayOutOfLiveAnswers() {
        fun note(project: String, enabled: Boolean): String {
            val doc = db.addDocument(UUID.randomUUID().toString(), "会议", "note", listOf("周五验收。"))
            db.revise(doc, db.document(doc)!!.getLong("updated"), project, enabled, null)
            return doc
        }
        val a = note("东区", true)
        val b = note("东区", false)
        repeat(35) { note("西区", true) }
        assertEquals(setOf(a, b), db.search("验收", "东区", browse = true).map { it.id }.toSet())
        assertTrue(db.search("验收", "不存在", browse = true).isEmpty())
        assertEquals(listOf(a), db.search("验收", "东区").map { it.id })
        assertEquals(1, db.search("验收", "西区").size)
        db.delete(a)
        assertTrue(db.search("验收", "东区").isEmpty())
        assertEquals(b, db.search("验收", "东区", browse = true).single().id)
    }
}
