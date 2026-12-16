// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Uses real projection/service lifetimes. Method validation itself is in NativeSkillTest. */
internal class NativeLearningLifecycleTest : ApprovalFixture() {
    private val api
        get() = (app.applicationContext as HermesApplication).learningPort

    private fun drain() {
        var count = 0
        val index = HermesIndex(db, api)
        while (index.step { true }) check(++count <= 8)
        assertEquals(0, db.studyBoard().getJSONObject("sync").getInt("failed"))
    }

    private fun ready(c: MethodCard): java.io.File {
        drain()
        check(db.skillReady(c))
        val token =
            db.rows("SELECT locator FROM hermes_projection WHERE object_id=?", c.id) {
                    it.getText(0)
                }
                .single()
        return LearningFiles(app).locate(db.learningOptions().profile, c.realm, token)
    }

    private fun cue(c: MethodCard): Pair<String, Long> {
        val doc = db.start("QA", "zh", pinned = anchor, scene = "discussion")
        val q = db.roomLine(doc, "能否交付？")
        val n = db.line(doc, "coach", c.action)
        db.transaction { db.linkSkillCue(n, q, c.id, c.revision, false) }
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        return doc to n
    }

    private fun feedback(
        c: MethodCard,
        used: Pair<String, Long>,
        rating: String,
        adopted: Boolean,
    ): JSONObject {
        val version = db.cueSkill(used.second)!!.getLong("version")
        return operation(version)
            .put("turn", used.second)
            .put("meeting", used.first)
            .put("id", c.id)
            .put("revision", c.revision)
            .put("rating", rating)
            .put("adopted", adopted)
    }

    @Test
    fun displayPlayAdoptionRatingAndWrongRevisionAreSeparate() {
        val o = options(use = true)
        val c = confirm(proposal())
        try {
            ready(c)
            val used = cue(c)
            val n = used.second
            assertFalse(db.cueSkill(n)!!.getBoolean("played"))
            db.markSkillPlayed(n)
            restart()
            val tip = db.recentCues().getJSONObject(0)
            assertFalse(tip.getBoolean("adopted"))
            assertEquals("", tip.getJSONObject("skill").getString("rating"))
            assertTrue(tip.getJSONObject("skill").getBoolean("played"))
            assertEquals("能否交付？", tip.getJSONObject("skill").getString("question"))
            db.rateSkillCue(feedback(c, used, "intrusive", false))
            db.rateSkillCue(feedback(c, used, "helpful", true))
            assertTrue(db.recentCues().getJSONObject(0).getBoolean("adopted"))
            val wrong = feedback(c, used, "wrong", true)
            db.rateSkillCue(wrong)
            db.rateSkillCue(wrong)
            val paused = db.currentSkill(c.realm)!!
            assertEquals(2L, paused.revision)
            assertEquals("paused", paused.status)
            assertFalse(db.skillReady(c))
            db.rateSkillCue(feedback(c, used, "", false))
            restart()
            assertFalse(db.recentCues().getJSONObject(0).getBoolean("adopted"))
            assertEquals("", db.cueSkill(n)!!.getString("rating"))
            assertEquals(
                listOf("PLAYED", "SHOWN"),
                db.rows("SELECT kind FROM experience_event ORDER BY kind") { it.getText(0) },
            )
            db.reviewSkill(action(c.id, 2, "resume"))
            db.rateSkillCue(feedback(c, used, "wrong", false))
            val next = db.currentSkill(c.realm)!!
            assertEquals("active", next.status)
            assertEquals(3L, next.revision)
            assertEquals(1L, db.cueSkill(n)!!.getLong("revision"))
            db.reviewSkill(action(c.id, 3, "forget"))
            assertNull(db.cueSkill(n))
            assertTrue(db.rows("SELECT 1 FROM cue_feedback") { true }.isEmpty())
            assertTrue(db.rows("SELECT 1 FROM experience_event") { true }.isEmpty())
            assertNotNull(db.document(used.first))
            drain()
        } finally {
            LearningFiles(app).erase(o.profile, c.realm)
        }
    }

    @Test
    fun disableLearningPreserveApprovedOnlyAndRecoverErasureAfterRestart() {
        val o = options(use = true)
        val draft = proposal()
        val c = confirm(draft)
        try {
            val home = ready(c)
            val row = db.validProof(draft.proofs.first(), c.realm)!!.sample
            db.beginRecording(row.doc)
            val dir = db.audioDir(row.doc)
            dir.mkdirs()
            dir.resolve("0-10.m4a").writeBytes(ByteArray(10))
            db.recordingStatus(row.doc, "ready")
            db.deleteAudio(row.doc)
            restart()
            assertTrue(db.skillReady(c))
            assertFalse(dir.exists())
            assertTrue(home.isDirectory)
            options(false, false, true)
            assertTrue(db.learningOptions().use)
            assertTrue(
                db.projectedObjects(c.realm, db.learningOptions()).all { it.kind == "skill" }
            )
            restart()
            val retained = ready(c)
            assertFalse(home.exists())
            assertTrue(db.learningOptions().use)
            assertEquals(0, db.studyBoard().getJSONArray("jobs").length())
            assertTrue(
                runCatching { HermesIndex(db, api).search(draft.proofs.first(), "回滚") { true } }
                    .isFailure
            )
            db.delete(row.doc)
            assertFalse(db.skillReady(c))
            assertTrue(retained.isDirectory)
            restart()
            assertTrue(db.cards("realm=?", c.realm).isEmpty())
            assertTrue(
                db.rows("SELECT 1 FROM hermes_projection WHERE scope=?", c.realm) { true }.isEmpty()
            )
            drain()
            assertFalse(retained.exists())
            assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
        } finally {
            LearningFiles(app).erase(o.profile, c.realm)
        }
    }

    @Test
    fun eraseProfileLeavesNoSearchableCopyOrPendingReview() {
        val o = options(use = true)
        val c = confirm(proposal())
        try {
            val home = ready(c)
            assertTrue(approve(record("谁安排回滚预案？")))
            db.eraseUserProfile()
            restart()
            assertFalse(db.learningOptions().keep)
            assertNull(db.currentSkill(c.realm))
            assertTrue(jobs().isEmpty())
            assertFalse(db.skillReady(c))
            drain()
            assertFalse(home.parentFile!!.exists())
            assertFalse(db.hermesStatePresent())
        } finally {
            LearningFiles(app).erase(o.profile, c.realm)
        }
    }
}
