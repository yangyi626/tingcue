// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class CalendarChangeTest {
    private val question = "合同复核现在定在哪天？"
    private val old = Source("original", "复核", "合同复核定在3月1日。", 1, 0, "蓝鹭", 4)
    private val changed = old.copy(id = "change", text = "合同复核已从3月1日改到4月1日。", updated = 5)

    private fun context(q: String = question, refs: List<Source> = listOf(old, changed)) =
        obj(
            "question" to q,
            "topic" to refs.first().project,
            "references" to jsonList(refs.map { it.json() }),
            "previous" to "",
            "scene" to "briefing",
        )

    @Test
    fun oldDateCannotPassBecauseBothDaysHaveTheSameNumber() {
        val input = context()
        assertFalse("obsolete date accepted", CueEvidence.supported("合同复核定在3月1日。", input))
        assertFalse("invented month accepted", CueEvidence.supported("合同复核定在5月1日。", input))
        assertTrue(CueEvidence.supported("合同复核定在4月1日。", input))
    }

    @Test
    fun onlyApprovedCurrentAmendmentMayRepairAnAnswer() {
        val input = context().put("priorCue", "3月1日。")
        val selected = CalendarChange.sources(input, listOf(old, changed))
        assertEquals(listOf(changed), selected)
        assertEquals("", input.getString("priorCue"))
        assertEquals(1, input.getJSONArray("references").length())
        val metrics = TurnMetrics(0)
        assertEquals("最新日期是4月1日。", CueEvidence.review("3月1日。", input, "zh", metrics))
        assertEquals("The new date is April 1.", CueEvidence.review("March 1.", input, "en", null))
        assertTrue(
            metrics
                .appendTo(obj("timings" to obj()))
                .getJSONObject("timings")
                .has("calendarRepairMs")
        )
        for (text in listOf("", "[WAIT]", "[P1]", "3月1日？")) assertNull(
            CueEvidence.review(text, input, "zh", null)
        )
        assertNull(CueEvidence.review("3月1日。", input, "zh", null, checkOnly = true))
        assertNull(
            CueEvidence.review(
                "3月1日。",
                input.put("voiceHint", "similar_to_recent_background_voice"),
                "zh",
                null,
            )
        )
    }

    @Test
    fun matchFullDatesInBothLanguagesWithoutLosingQuantities() {
        val rows =
            listOf(
                old.copy(text = "The contract review is on March 1."),
                changed.copy(text = "The contract review was moved from March 1 to April 1."),
            )
        val input = context("When is the contract review now?", rows)
        assertEquals(listOf(rows.last()), CalendarChange.sources(input, rows))
        assertTrue(CueEvidence.supported("April 1.", input))
        assertTrue(CueEvidence.supported("四月一号。", input))
        assertFalse(CueEvidence.supported("4月1日，安排五人。", input))
        assertFalse(CueEvidence.supported("March 1.", input))
        assertFalse(CueEvidence.supported("April 30.", input))
        assertEquals("最新日期是4月1日。", CueEvidence.review("March 1.", input, "zh", null))
        assertTrue(CalendarChange.datesSupported("November 23", "十一月二十三日"))
        assertFalse(CalendarChange.datesSupported("April 31", "4月31日"))
        assertFalse(CalendarChange.datesSupported("2月30号", "2月30号"))
    }

    @Test
    fun doNotGuessWhenNotesDisagreeOrTheSpeakerIsAskingAboutHistory() {
        for (refs in
            listOf(
                listOf(old, changed.copy(project = "白鹭")),
                listOf(old, changed.copy(updated = 3)),
                listOf(old, changed.copy(updated = 4)),
                listOf(old, changed.copy(text = "建议合同复核从3月1日改到4月1日。")),
                listOf(old, changed.copy(text = "合同复核已从3月1日改到4月1日吗？")),
                listOf(old, changed.copy(text = "合同复核已从3月1日改到4月31日。")),
                listOf(old, changed.copy(text = "草案：合同复核已从3月1日改到4月1日。")),
                listOf(old, changed.copy(text = "财务复核已从3月1日改到4月1日。")),
                listOf(old.copy(text = "合同复核定在3月2日。"), changed),
                listOf(old, changed, changed.copy(id = "third", text = "合同复核已从3月1日改到6月3日。")),
            )) {
            val data = context(refs = refs)
            assertNull(CalendarChange.find(data))
            assertEquals(refs, CalendarChange.sources(data, refs))
        }
        for (q in
            listOf(
                "合同复核原来是哪天？",
                "合同复核之前定在哪一天？",
                "合同复核改到4月1日了吗？",
                "合同复核和财务复核分别在哪天？",
                "合同复核现在定在哪天，谁主持？",
                "合同复核什么时候取消？",
            )) assertNull(q, CalendarChange.find(context(q)))
        for (key in listOf("leadIn", "previous")) assertNull(
            CalendarChange.find(context().put(key, "改了。"))
        )
        assertNull(CalendarChange.find(context().put("projectUncertain", true)))
    }

    @Test
    fun liveRecallExcludesStalePinButHistoryIsSearchableAndDeletionSurvivesRestart() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "calendar-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            fun save(row: Source) {
                db.addDocument(row.id, row.title, "note", listOf(row.text))
                db.revise(row.id, db.document(row.id)!!.getLong("updated"), row.project, true, null)
            }
            save(old)
            save(changed.copy(id = "other", project = "白鹭", text = "合同复核已从3月1日改到5月1日。"))
            Thread.sleep(5)
            save(changed)
            db.close()
            db = Library(ctx, name)
            fun active(): List<Source> {
                val refs = db.search(question, old.project, old.id)
                return CalendarChange.sources(context(refs = refs), refs)
            }
            assertEquals(listOf(changed.id), active().map { it.id })
            assertEquals(
                setOf(old.id, changed.id),
                db.search("合同复核", old.project, browse = true).map { it.id }.toSet(),
            )
            val hit = active().single()
            db.revise(hit.id, hit.updated, hit.project, true, "合同复核已从3月1日改到5月12日。")
            val updated = active().single()
            assertNotEquals(updated.updated, hit.updated)
            assertEquals(
                "最新日期是5月12日。",
                CueEvidence.review("4月1日。", context(refs = listOf(updated)), "zh", null),
            )
            db.revise(updated.id, updated.updated, updated.project, false, null)
            assertEquals(listOf(old.id), active().map { it.id })
            db.delete(old.id)
            db.delete(updated.id)
            db.close()
            db = Library(ctx, name)
            assertTrue(db.search(question, old.project, old.id).isEmpty())
            assertTrue(db.search("合同复核", old.project, browse = true).isEmpty())
            assertNull(db.readMeeting(changed.id))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
