package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class MeetingAudioTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun peaksFromPcmAndLegacyAacAcrossSegmentAndTail() {
        val name = "wave-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        val id = db.start("记录", "zh")
        val dir = db.audioDir(id)
        try {
            db.beginRecording(id)
            val writer =
                RecordingWriter(
                    dir,
                    { db.segment(id, it) },
                    { status, _ -> db.recordingStatus(id, status) },
                )
            val source = ShortArray(segmentSamples + recordingRate * 2)
            for (i in source.indices) if (
                i in recordingRate * 5 until recordingRate * 6 ||
                    i >= source.size - recordingRate / 2
            )
                source[i] = (sin(i * 2.0 * Math.PI * 440 / recordingRate) * 10000).toInt().toShort()
            assertTrue(writer.offer(source, source.size))
            writer.finish()
            db.finish(id)
            val parts = db.parts(id)
            assertEquals(2, parts.size)
            fun verify() {
                val wave = RecordingWaveform.load(parts, false)!!
                assertEquals(320, wave.length())
                assertTrue(wave.getInt(54) > 100)
                assertTrue(wave.getInt(318) > 100)
                assertTrue(wave.getInt(10) < 8)
                assertTrue(wave.getInt(203) < 8)
                assertTrue(wave.getInt(304) < 8)
                assertEquals(96, RecordingWaveform.load(parts, true)!!.length())
            }
            assertNotNull(RecordingWaveform.load(parts, true))
            verify()
            dir.listFiles()!!.filter { it.name.endsWith(".rms") }.forEach { it.delete() }
            assertNull(RecordingWaveform.load(parts, true))
            assertNull(RecordingWaveform.load(parts, false) { true })
            verify()
            db.deleteAudio(id)
            assertFalse(dir.exists())
            assertNull(RecordingWaveform.load(parts, false))
        } finally {
            db.close()
            dir.deleteRecursively()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun renameBeforeAndAfterArchiveUpdatesSearchAndKeepsTasks() {
        val name = "rename-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            val id = db.start("主题", "zh")
            db.beginRecording(id)
            db.recordingStatus(id, "ready")
            db.line(id, "room", "评审")
            db.finish(id)
            val p = db.pending().single()
            db.renameMeeting(id, "  试点复盘  ")
            assertEquals("试点复盘", db.readMeeting(id)!!.getString("title"))
            assertEquals("试点复盘", db.visibleDocuments().getJSONObject(0).getString("title"))
            val version = db.saveArchive(p, "会议笔记", "- [ ] 发送报告")
            assertEquals("试点复盘", db.document(id)!!.getString("title"))
            assertTrue(db.search("试点复盘", "", browse = true).any { it.id == id })
            db.renameMeeting(id, "交付计划")
            assertTrue(runCatching { db.renameMeeting(id, "  ") }.isFailure)
            db.close()
            db = Library(ctx, name)
            assertEquals("交付计划", db.readMeeting(id)!!.getString("title"))
            assertEquals(version, db.document(id)!!.getLong("updated"))
            assertEquals("发送报告", db.tasks().getJSONObject(0).getString("title"))
            assertTrue(db.search("交付计划", "", browse = true).any { it.id == id })
            assertFalse(db.search("试点复盘", "", browse = true).any { it.id == id })
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
