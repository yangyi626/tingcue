// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

internal class HermesBoardTest : ApprovalFixture() {
    @Test
    fun localPermissionDoesNotSendOrEnrolOlderMeetings() {
        val old = record()
        assertFalse(db.hermesStatePresent())
        val initial = db.studyBoard()
        for (k in listOf("keep", "reflect", "use")) assertFalse(
            initial.getJSONObject("options").getBoolean(k)
        )
        options(true, false)
        assertTrue(runCatching { db.studyPreview(old) }.isFailure)
        val item = record()
        assertTrue(approve(item, false))
        options()
        val jobs = db.studyBoard().getJSONArray("jobs")
        assertEquals("local", jobs.getJSONObject(0).getString("stage"))
        assertEquals(0, jobs.getJSONObject(0).getInt("requests"))
        assertTrue(approve(item))
        assertTrue(db.openStudy(false))
        assertFalse(db.learningOptions().reflect)
        assertEquals(
            "cancelled",
            db.studyBoard().getJSONArray("jobs").getJSONObject(0).getString("stage"),
        )
        assertNull(db.reviewWake())
        restart()
        assertNull(db.reviewWake())
        assertFalse(db.learningOptions().use)
    }

    @Test
    fun ignoreExactEvidenceAndShowOnlyTwoOriginalSources() {
        options()
        val d = proposal()
        val board = db.studyBoard()
        val pending = board.getJSONArray("drafts").getJSONObject(0)
        val proof = pending.getJSONArray("sources")
        assertEquals(2, proof.length())
        for (i in 0..1) {
            val q = proof.getJSONObject(i)
            assertEquals(db.document(q.getString("doc"))!!.getLong("updated"), q.getLong("version"))
            val turns = db.speakers(q.getString("doc"))
            assertEquals(q.getString("signal"), turns.getJSONObject(0).getString("text"))
            assertEquals(q.getString("response"), turns.getJSONObject(1).getString("text"))
            assertEquals(q.getLong("revision"), turns.getJSONObject(1).getLong("revision"))
        }
        val idempotent = action(d.id, 0, "ignore")
        db.reviewSkill(idempotent)
        db.reviewSkill(idempotent)
        restart()
        assertEquals(0, db.studyBoard().getJSONArray("drafts").length())
        assertFalse(approve(record("谁来确认回滚条件？")))
        assertEquals(2, jobs().size)
    }

    @Test
    fun pauseCancelsQueueAndExcludesWholeInProgressMeeting() {
        options(use = true)
        val id = UUID.randomUUID().toString()
        assertTrue(approve(record()))
        db.startSession("QA", "zh", id, anchor, "discussion", null, "")
        val store = PersonalStore(app, db)
        fun pause(enabled: Boolean) {
            store.save(
                operation(store.get().getLong("revision"))
                    .put("feature", "paused")
                    .put("enabled", enabled),
                true,
            )
        }
        pause(true)
        assertFalse(db.canStudy())
        assertNull(db.reviewWake())
        assertTrue(db.rows("SELECT 1 FROM hermes_session WHERE doc=?", id) { true }.isEmpty())
        pause(false)
        assertTrue(db.canStudy())
        assertNull(db.reviewWake())
        assertTrue(db.rows("SELECT 1 FROM hermes_session WHERE doc=?", id) { true }.isEmpty())
        assertEquals(
            "cancelled",
            db.studyBoard().getJSONArray("jobs").getJSONObject(0).getString("stage"),
        )
    }

    @Test
    fun rejectSecretsConflictsAndCapacityWithoutOverwritingAnApprovedPreference() {
        options()
        fun select(text: String) {
            val args =
                db.rows("SELECT uid,revision FROM pref_metadata WHERE text=?", text) {
                        operation(it.getLong(1)).put("id", it.getText(0)).put("enabled", true)
                    }
                    .single()
            db.selectMemory(args)
        }
        val a = "先说结论再说理由"
        val b = "先说理由再说结论"
        val sensitive = "password=synthetic-private"
        db.editPreference("", a)
        db.editPreference("", b)
        db.editPreference("", sensitive)
        select(a)
        select(a)
        assertFalse(db.studyBoard().toString().contains("synthetic-private"))
        assertTrue(runCatching { select(sensitive) }.isFailure)
        assertTrue(runCatching { select(b) }.isFailure)
        val tooLong = "长".repeat(1375)
        db.exec("INSERT INTO prefs(text) VALUES(?)", tooLong)
        db.exec(
            "INSERT INTO pref_metadata VALUES(?,?,NULL,NULL,1,1)",
            tooLong,
            UUID.randomUUID().toString(),
        )
        assertEquals("CAPACITY", runCatching { select(tooLong) }.exceptionOrNull()?.message)
        assertEquals(
            listOf(a),
            db.projectedObjects(preferenceRealm, db.learningOptions()).map {
                it.data.getString("value")
            },
        )
    }
}
