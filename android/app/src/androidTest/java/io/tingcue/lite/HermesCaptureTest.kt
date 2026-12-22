// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** No fixture-created roots or grants. Follow the native meeting and review entry points. */
internal class HermesCaptureTest : StudyFixture() {
    private fun project(): String {
        db.memory.command("memory.create", obj("name" to "QA"))
        return db.rows("SELECT selected FROM mc_profile") { it.getText(0) }.single()
    }

    private fun prepare(): String {
        options(reflect = false)
        db.memory.command("memory.enable", obj("enabled" to true))
        val p = project()
        val version = db.rows("SELECT updated FROM docs WHERE id=?", anchor) { it.getLong(0) }.single()
        db.memory.command(
            "memory.extract",
            obj("projectId" to p, "docId" to anchor, "version" to version),
        )
        return p
    }

    private fun capture(gap: Boolean = false): JSONObject {
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, anchor, "discussion", null, "", nativeStudy = true)
        val before = db.roomLine(doc, "周五上线。", 0L..15999L)
        if (gap) db.markStudyInterrupted(doc)
        val own = db.roomLine(doc, "谁负责回滚？", 16000L..31999L, identity = Identity.SELF)
        db.checkpoint(doc, 32000L)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        correct(doc, before, "OTHER")
        correct(doc, own, "SELF")
        return operation(2)
            .put("meeting", doc)
            .put("n", own)
            .put("revision", 2)
            .put("reflect", false)
            .put("allowContext", true)
    }

    private fun grants() =
        db.rows("SELECT count(*) FROM mc_study_turn WHERE revision IS NOT NULL") { it.getLong(0) }
            .single()

    private fun submit(args: JSONObject) =
        db.epochs.aroundCommit { db.queueStudy(args, localReview = true) }

    private fun preview(args: JSONObject): JSONObject =
        db.studyPreview(args, localReview = true)

    @Test
    fun bothTurnsRequireFinalConsentAndWithdrawalIsDurable() {
        prepare()
        val req = capture()
        val ticket = preview(req).getString("ticket")
        assertTrue(runCatching { db.studyPreview(req) }.isFailure)
        assertEquals(0L, grants())
        assertTrue(runCatching { submit(req.put("ticket", "changed")) }.isFailure)
        assertTrue(runCatching { submit(req.put("ticket", ticket).put("allowContext", "true")) }.isFailure)
        assertEquals(0L, grants())
        assertTrue(jobs().isEmpty())
        assertTrue(submit(req.put("allowContext", true)))
        restart()
        assertEquals(2L, grants())
        assertFalse(submit(req))
        assertEquals(ticket, db.studyPreview(req).getString("ticket"))
        val withdrawal = operation(2).put("id", jobs().single()).put("stage", "local")
        db.epochs.aroundCommit { db.withdrawStudy(withdrawal, revokeTurns = true) }
        restart()
        assertEquals(0L, grants())
        assertTrue(jobs().isEmpty())
        assertTrue(runCatching { preview(req) }.isFailure)
        assertFalse(submit(req))
    }

    @Test
    fun sameProjectLabelNeverSelectsTheOtherAnchor() {
        val first = prepare()
        assertNotEquals(first, project())
        val req = capture()
        assertTrue(runCatching { preview(req) }.isFailure)
        assertEquals(0L, grants())
        assertTrue(db.rows("SELECT 1 FROM mc_study_capture") { true }.isEmpty())
    }

    @Test
    fun disablingProjectMemoryRetiresExistingPreviewAndProjection() {
        prepare()
        val req = capture()
        assertTrue(submit(req.put("ticket", preview(req).getString("ticket"))))
        assertEquals(2L, grants())
        db.memory.command("memory.enable", obj("enabled" to false))
        restart()
        assertEquals(0L, grants())
        assertTrue(runCatching { preview(req) }.isFailure)
        assertTrue(db.rows("SELECT 1 FROM hermes_projection") { true }.isEmpty())
        assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isNotEmpty())
    }

    @Test
    fun unrecordedDecoderGapSurvivesCheckpointAndRestart() {
        prepare()
        val req = capture(gap = true)
        restart()
        assertEquals(
            32000L,
            db.rows("SELECT samples FROM meeting_usage WHERE interrupted=1") { it.getLong(0) }.single(),
        )
        assertTrue(runCatching { preview(req) }.isFailure)
        assertEquals(0L, grants())
        assertTrue(db.rows("SELECT 1 FROM mc_study_capture") { true }.isEmpty())
    }

    @Test
    fun missingInitialQualityNeverBecomesClearThroughRelabeling() {
        val (doc, turn) = meeting(speaker = null)
        db.exec("DELETE FROM turn_attribution WHERE n=?", turn.toString())
        correct(doc, turn, "OTHER", 0)
        correct(doc, turn, "SELF", 1)
        restart()
        assertNull(db.deliverySample(doc, turn, 2))
        assertEquals(
            "uncertain",
            db.rows("SELECT quality FROM turn_attribution WHERE n=?", turn.toString()) {
                it.getText(0)
            }.single(),
        )
    }
}
