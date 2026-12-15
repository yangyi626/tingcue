package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class FollowUpTest {
    @Test
    fun meetingDraftsAndManualTasks() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "task-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            val id = db.start("例会", "zh")
            db.line(id, "room", "请整理原型")
            db.finish(id)
            val p = db.pending().single()
            val note = "这只是一个建议。\n- [ ] 整理原型\n- [ ] 整理原型\n- [ ] 补齐报告\n- [ ] 【金额待核实】"
            val revision = checkNotNull(db.saveArchive(p, "例会", note))
            assertNull(db.saveArchive(p, "重复", note))
            val draft = db.tasks()
            assertEquals(2, draft.length())
            assertEquals("draft", draft.getJSONObject(0).getString("status"))
            val edit = draft.getJSONObject(0).put("status", "open").put("due", "2027-01-02")
            db.changeTask(edit)
            db.revise(id, revision, "", true, "更正记录")
            assertEquals(1, db.tasks().length())
            db.close()
            db = Library(ctx, name)
            val saved = db.tasks().getJSONObject(0)
            assertEquals(id, saved.getString("meeting"))
            assertEquals("2027-01-02", saved.getString("due"))
            db.changeTask(saved.put("status", "done"))
            db.delete(id)
            assertEquals("", db.tasks().getJSONObject(0).getString("meeting"))
            assertEquals("done", db.tasks().getJSONObject(0).getString("status"))
            db.changeTask(saved.put("status", "delete"))
            assertEquals(0, db.tasks().length())
            assertEquals(1, db.changeTask(obj("title" to "任务", "status" to "open")).length())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun recordingTimeline() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "task-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("例会", "zh")
            db.beginRecording(id)
            db.segment(id, AudioPart(java.io.File(db.audioDir(id), "example"), 0L, 16000))
            db.finishRecording(id, "ready", emptyList())
            db.finish(id)
            val first = db.visibleDocuments().getJSONObject(0)
            assertTrue(first.getLong("started") > 0)
            assertEquals(1000L, first.getLong("audioMs"))
            db.saveArchive(db.pending().single(), "例会", "摘要")
            assertEquals(1000L, db.visibleDocuments().getJSONObject(0).getLong("audioMs"))
            db.deleteAudio(id)
            assertEquals(0L, db.visibleDocuments().getJSONObject(0).getLong("audioMs"))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
