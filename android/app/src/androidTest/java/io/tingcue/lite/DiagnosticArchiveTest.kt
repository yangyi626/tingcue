// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DiagnosticArchiveTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "diagnostics-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)
    private var clock = System.currentTimeMillis()
    private var archive = DiagnosticArchive(db) { clock }

    @After
    fun dispose() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun record(): String {
        val id = db.start("SYNTHETIC_MEETING", "zh")
        db.roomLine(id, "SYNTHETIC_WORDS")
        db.finish(id)
        val log = TurnDiagnostics(true, false)
        repeat(122) { n ->
            val row = log.capture(n, 16000, 6, false, 150)
            row.screened(TurnAction.REPLY, 6, false, false, 300)
            row.metrics.failed(TurnStage.PLAYBACK, Exception("SYNTHETIC_SECRET"))
            row.show(
                obj(
                    "approvedMs" to 410,
                    "transcript" to "SYNTHETIC_WORDS",
                    "ttsStartMs" to "/private/path",
                    "voice" to listOf(0.1, 0.2),
                )
            )
            row.started(CueOutput.BLUETOOTH)
            row.finished(null)
        }
        log.end("")
        val snapshot = DiagnosticArchive.Entry.capture(log, "off", 0, "0.2.23", clock)
        archive.save(id, snapshot)
        return id
    }

    @Test
    fun retentionIsSevenDaysPerReportWithNoExportOfSourceOrLocalTime() {
        val start = clock
        val meeting = record()
        val first = archive.preview()!!
        clock += 5000
        record()
        db.close()
        db = Library(ctx, name)
        archive = DiagnosticArchive(db) { clock }
        assertEquals(2, archive.list().length())
        assertNotEquals(first.batch, archive.preview()!!.batch)
        assertEquals(first, archive.preview(first.batch))
        val content = String(archive.export(first.handle))
        for (secret in
            listOf(
                "SYNTHETIC",
                meeting,
                "/private",
                start.toString(),
                "voice",
                "transcript",
            )) assertFalse(secret, content.contains(secret))
        val report = JSONObject(content)
        assertEquals(first.batch, report.getString("batch"))
        assertEquals(120, report.getJSONArray("turns").length())
        assertEquals(2, report.getInt("earlierTurnsOmitted"))
        assertEquals("BLUETOOTH", report.getJSONArray("turns").getJSONObject(0).getString("output"))
        clock = start + DiagnosticArchive.retention - 1
        assertEquals(1L, archive.prune())
        clock++
        assertTrue(runCatching { archive.export(first.handle) }.isFailure)
        assertNull(archive.preview(first.batch))
        assertEquals(1, archive.list().length())
        clock += 5000
        assertNull(archive.preview())
        assertTrue(db.rows("SELECT 1 FROM diagnostic_report") { true }.isEmpty())
    }

    @Test
    fun clearSourceRemovalAndRolledBackClockRevokePreviewAcrossRestarts() {
        val id = record()
        val first = archive.preview()!!
        val removal = SourceDeletion(db)
        val impact = removal.preview(id, "")
        assertEquals(1, impact.getInt("diagnostics"))
        assertTrue(removal.remove(id, impact.getString("token"), ""))
        assertTrue(runCatching { archive.export(first.handle) }.isFailure)
        val keep = record()
        val next = archive.preview()!!
        archive.clear()
        assertTrue(runCatching { archive.export(next.handle) }.isFailure)
        assertEquals(1, db.speakers(keep).length())
        record()
        clock--
        assertEquals(0, archive.list().length())
        db.close()
        db = Library(ctx, name)
        assertNull(DiagnosticArchive(db).preview())
        assertEquals(1, db.speakers(keep).length())
    }

    @Test
    fun editedPayloadWithSameBatchDoesNotMatchExportConfirmation() {
        record()
        val handle = archive.preview()!!.handle
        db.exec("UPDATE diagnostic_report SET report='{}' WHERE batch=?", handle.batch)
        assertTrue(runCatching { archive.export(handle) }.isFailure)
    }

    @Test
    fun lateWriteAfterRemovalCannotReviveReport() {
        val id = db.start("QA", "zh")
        db.finish(id)
        val entry =
            DiagnosticArchive.Entry.capture(TurnDiagnostics(true, false), "off", 0, "0.2.23", clock)
        db.delete(id)
        archive.save(id, entry)
        assertNull(archive.preview())
    }
}
