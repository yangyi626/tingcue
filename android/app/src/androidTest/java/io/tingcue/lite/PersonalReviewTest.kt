// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

internal class PersonalReviewTest : SnapshotFixture() {
    @Test
    fun adoptionNeverProvesOutcomeAndResultsNeedLaterEvidence() {
        val hit = snapshot().match(scope, "回滚", Applicability.OPEN)!!
        val c = active().single()
        assertFalse(db.recordMethodEvent(c.id, c.revision, 1, MethodEvent.ADOPTED))
        fun record(kind: MethodEvent, proof: MethodSource? = null) =
            db.recordMethodEvent(c.id, c.revision, 1, kind, true, proof)
        assertFalse(record(MethodEvent.RESOLVED))
        assertFalse(record(MethodEvent.RESOLVED, hit.source))
        repeat(2) { assertTrue(record(MethodEvent.ADOPTED)) }
        val list = db.deliveryBoard().getJSONArray("cards").getJSONObject(0).getJSONArray("events")
        assertEquals(1, list.length())
        assertEquals("ADOPTED", list.getJSONObject(0).getString("kind"))
        val wrong = sample(meeting(project = "wrong"))!!
        assertFalse(
            record(
                MethodEvent.RESOLVED,
                MethodSource(wrong.doc, wrong.version, wrong.turn, wrong.revision),
            )
        )
        val (doc, n) = meeting("回滚已由测试组完成。")
        val args = obj("meeting" to doc, "n" to n, "revision" to 2)
        val choice = db.outcomeChoices(args).getJSONObject(0)
        args
            .put("id", c.id)
            .put("expectedRevision", c.revision)
            .put("version", choice.getLong("version"))
            .put("confirmed", true)
            .put("kind", "RESOLVED")
        db.personalFeedback(args)
        restart()
        assertEquals(2, db.reviewEvents(c).length())
        assertEquals(
            doc,
            db.reviewEvents(c).getJSONObject(0).getJSONObject("source").getString("doc"),
        )
        db.personalFeedback(args.put("kind", "UNRESOLVED"))
        assertEquals(2, db.reviewEvents(c).length())
        assertEquals("UNRESOLVED", db.reviewEvents(c).getJSONObject(0).getString("kind"))
        correct(doc, n, "OTHER", 2)
        restart()
        assertEquals(1, db.reviewEvents(c).length())
        assertTrue(runCatching { db.personalFeedback(args) }.isFailure)
        db.reviewDelivery(edit("forget").put("confirmed", true), 3)
        assertTrue(db.rows("SELECT 1 FROM experience_event") { true }.isEmpty())
    }

    @Test
    fun sameTitleNewDateAndDeletion() {
        repeat(20) { i ->
            db.addDocument(
                "note$i",
                "交付评审",
                "note",
                listOf("上线日期 5 月 ${i+1} 日"),
                if (i == 19) "B" else "A",
            )
        }
        val rev = db.rows("SELECT updated FROM docs WHERE id='note1'") { it.getLong(0) }.single()
        db.revise("note1", rev, "A", true, "📌 上线日期改为 6 月 15 日")
        val result = db.decisionTrail("A", "上线日期")
        assertEquals(19, result.length())
        val top = result.getJSONObject(0)
        assertEquals("note1", top.getString("doc"))
        assertEquals(1, top.getInt("changes"))
        assertTrue(top.getString("quote").contains("6 月 15 日"))
        db.revise("note1", top.getLong("version"), "A", false, null)
        assertEquals(0, db.decisionTrail("A", "日期改为").length())
        db.delete("note1")
        restart()
        assertEquals(0, db.decisionTrail("A", "日期改为").length())
        assertEquals(1, db.decisionTrail("B", "上线日期").length())
    }
}
