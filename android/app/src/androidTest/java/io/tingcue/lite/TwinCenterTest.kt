// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

internal class TwinCenterTest : SnapshotFixture() {
    private fun items(consent: Long = -1L, lab: Boolean = false) =
        db.twinCenter(consent, lab).getJSONArray("items")

    private fun tips() = db.twinCenter(-1L, false).getJSONArray("tips")

    @Test
    fun scopedMethodsAreLabOnlyAndLoseDeletedSources() {
        assertEquals(0, items().length())
        snapshot()
        assertEquals(0, items(3).length())
        val card = items(3, true).getJSONObject(0)
        assertEquals("method", card.getString("kind"))
        assertEquals(2, card.getJSONArray("sources").length())
        db.delete(card.getJSONArray("sources").getJSONObject(0).getString("doc"))
        assertEquals(0, items(3, true).length())
    }

    @Test
    fun confirmedAndPendingAreSeparateAndConsentBound() {
        val meetings =
            listOf("我做决定时先看交付风险。", "我选择方案时通常优先考虑交付风险。").map {
                val id = db.start("QA", "zh", scene = "discussion", styleConsent = 4)
                db.roomLine(id, it, identity = Identity.SELF)
                db.finish(id)
                db.saveArchive(db.pending().single { p -> p.id == id }, "交付例会", "测试")
                id
            }
        assertEquals(0, items().length())
        val candidate = items(4).getJSONObject(0)
        assertEquals("pending", candidate.getString("status"))
        val refs = candidate.getJSONArray("sources")
        assertEquals(
            meetings.toSet(),
            (0 until refs.length()).map { refs.getJSONObject(it).getString("doc") }.toSet(),
        )
        db.applyMemory(
            candidate
                .put("body", candidate.getString("text"))
                .put("action", "accept")
                .put("opId", UUID.randomUUID().toString())
                .put("expectedRevision", candidate.getLong("revision")),
            4,
        )
        restart()
        assertEquals("active", items().getJSONObject(0).getString("status"))
        db.delete(meetings[0])
        assertEquals(0, items().length())
        db.editPreference("", "先给出结论")
        val style = items().getJSONObject(0)
        assertEquals("style", style.getString("kind"))
        assertEquals(0, style.getJSONArray("sources").length())
        db.controlPreference(
            style
                .put("action", "pause")
                .put("expectedRevision", style.getLong("revision"))
                .put("opId", UUID.randomUUID().toString())
        )
        assertEquals("paused", items().getJSONObject(0).getString("status"))
    }

    @Test
    fun reviewIsLimitedToTwentyEnabledCuesNewestFirst() {
        val id = db.start("QA", "zh")
        db.roomLine(id, "测试")
        for (index in 1..23) db.line(id, "coach", "提示 $index")
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "测试会议", "测试")
        val page = tips()
        assertEquals(20, page.length())
        assertEquals("提示 23", page.getJSONObject(0).getString("text"))
        assertEquals("提示 4", page.getJSONObject(19).getString("text"))
        db.exec("UPDATE docs SET enabled=0 WHERE id=?", id)
        assertEquals(0, tips().length())
        assertTrue(runCatching { db.rateCue(page.getJSONObject(0).put("adopted", true)) }.isFailure)
    }

    @Test
    fun archivedTipsOnlyAndFeedbackIsLocalAndIndependent() {
        val id = db.start("QA", "zh")
        val room = db.roomLine(id, "谁来确认？")
        val n = db.line(id, "coach", "先核对负责人。")
        assertEquals(0, tips().length())
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "交付评审", "测试")
        val tip = tips().getJSONObject(0)
        assertEquals(n, tip.getLong("turn"))
        assertFalse(tip.getBoolean("adopted"))
        assertEquals("", tip.getString("rating"))
        assertTrue(runCatching { db.rateCue(tip.put("turn", room)) }.isFailure)
        assertTrue(
            runCatching { db.rateCue(tip.put("turn", n).put("meeting", "another")) }.isFailure
        )
        assertTrue(
            runCatching { db.rateCue(tip.put("meeting", id).put("rating", "invalid")) }.isFailure
        )
        db.rateCue(tip.put("rating", "helpful"))
        restart()
        val result = tips().getJSONObject(0)
        assertEquals("helpful", result.getString("rating"))
        assertFalse(result.getBoolean("adopted"))
        db.rateCue(tip.put("adopted", true).put("rating", ""))
        assertTrue(tips().getJSONObject(0).getBoolean("adopted"))
        db.eraseUserProfile()
        assertFalse(tips().getJSONObject(0).getBoolean("adopted"))
        db.rateCue(tip)
        db.delete(id)
        assertEquals(0, tips().length())
        assertTrue(db.rows("SELECT n FROM cue_feedback") { true }.isEmpty())
        assertTrue(runCatching { db.rateCue(tip) }.isFailure)
    }
}
