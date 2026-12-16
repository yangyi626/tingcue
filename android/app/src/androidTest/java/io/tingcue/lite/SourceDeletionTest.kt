// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SourceDeletionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "delete-${UUID.randomUUID()}.db"
    private var db = Library(context, name)
    private var time = 0L
    private val changes = SourceDeletion(db) { time }
    private val id = db.start("QA", "zh", scene = "briefing", styleConsent = 1)
    private val dir = db.audioDir(id)

    private fun archive() {
        db.roomLine(id, "我习惯先讲结论。", identity = Identity.SELF)
        db.beginRecording(id)
        dir.mkdirs()
        dir.resolve("0-100.m4a").writeBytes(ByteArray(12))
        dir.resolve("0-100.rms").writeBytes(ByteArray(4))
        db.recordingStatus(id, "ready")
        db.checkpoint(id, 16000)
        db.finish(id)
        db.saveArchive(db.pending().single(), "合成测试", "会议决定离线核验。\n- [ ] 制作清单\n- [ ] 复核报告")
    }

    @After
    fun dispose() {
        db.close()
        dir.deleteRecursively()
        context.deleteDatabase(name)
    }

    @Test
    fun countsAreAccurateAndDeletedSourcesCannotBeRecalled() {
        archive()
        assertTrue(
            processStyle(db, 1, id, { true }, { true }) { _, _, send ->
                check(send())
                "我喜欢先说结论"
            }
        )
        val first = changes.preview(id, id)
        assertEquals(1, first.getInt("pending"))
        val task = db.tasks().getJSONObject(0).put("status", "open")
        db.changeTask(task)
        db.editPreference("", "先说结论", id, "briefing", "zh", 1)
        val other = db.start("QA", "zh")
        db.recordInputs(
            other,
            2,
            listOf(InputSource("doc", id, db.document(id)!!.getLong("updated"))),
        )
        db.finish(other)
        val preview = changes.preview(id, id)
        assertEquals(16, preview.getInt("audioBytes"))
        assertTrue(preview.getBoolean("pinned"))
        for (k in listOf("drafts", "retained", "turns", "paused", "tips")) assertEquals(
            k,
            1,
            preview.getInt(k),
        )
        assertEquals(0, preview.getInt("pending"))
        assertTrue(changes.remove(id, preview.getString("token"), id))
        assertFalse(dir.exists())
        db.close()
        db = Library(context, name)
        assertEquals(0, db.usage().getInt("meetings"))
        assertTrue(db.search("离线核验", "", browse = true).isEmpty())
        assertEquals("", db.tipInputs(other).getJSONObject(0).getString("label"))
        assertEquals(1, db.tasks().length())
        assertEquals("", db.tasks().getJSONObject(0).getString("meeting"))
        assertFalse(db.preferenceDetails().getJSONObject(0).getBoolean("active"))
        assertNull(db.readMeeting(id))
    }

    @Test
    fun wrongExpiredOrChangedPreviewCannotRemoveAnything() {
        assertTrue(runCatching { changes.preview(id, "") }.isFailure)
        archive()
        fun token() = changes.preview(id, "").getString("token")
        fun rejected(t: String, doc: String = id, pin: String = "") {
            assertEquals(
                "STALE",
                runCatching { changes.remove(doc, t, pin) }.exceptionOrNull()?.message,
            )
            assertNotNull(db.document(id))
            assertTrue(dir.exists())
        }
        val a = token()
        rejected(a, "other")
        rejected(a)
        val b = token()
        time += 60000
        rejected(b)
        rejected(token(), pin = id)
        val c = token()
        db.renameMeeting(id, "新标题")
        rejected(c)
        val d = token()
        db.changeTask(db.tasks().getJSONObject(0).put("status", "open"))
        rejected(d)
        val e = token()
        db.addDocument("other", "资料", "note", listOf("合成测试"))
        assertTrue(changes.remove(id, e, ""))
        assertNotNull(db.document("other"))
    }

    @Test
    fun failureBeforeCommitPreservesTheAudioAndRestartFinishesCommittedCleanup() {
        archive()
        db.exec(
            "CREATE TRIGGER abort_delete BEFORE DELETE ON meetings BEGIN SELECT RAISE(ABORT,'qa'); END"
        )
        assertTrue(runCatching { db.delete(id) }.isFailure)
        assertTrue(dir.resolve("0-100.m4a").exists())
        assertNotNull(db.document(id))
        db.exec("DROP TRIGGER abort_delete")
        // Simulate interruption immediately after the commit but before file cleanup.
        db.transaction {
            db.exec("INSERT INTO removed_audio VALUES(?)", id)
            db.exec("DELETE FROM docs WHERE id=?", id)
            db.exec("DELETE FROM meetings WHERE id=?", id)
        }
        db.close()
        db = Library(context, name)
        assertFalse(dir.exists())
        assertTrue(db.rows("SELECT 1 FROM removed_audio") { true }.isEmpty())
    }
}
