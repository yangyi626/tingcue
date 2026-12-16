// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class RecordingRecoveryTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun restoresUnsealedSpeechOnceWithoutChangingCaptureAccounting() {
        val name = "tail-${UUID.randomUUID()}.db"
        var db = Library(ctx, name)
        val id = db.start("test", "zh")
        val dir = db.audioDir(id)
        val live = File(ctx.cacheDir, name)
        val audio = ShortArray(recordingRate * 3) { if (it % 64 < 32) 3000 else -3000 }
        try {
            db.beginRecording(id)
            db.roomLine(id, "最后一句", 32000L until 48000L)
            db.checkpoint(id, audio.size.toLong())
            val writer = RecordingWriter(live, {}, { _, _ -> })
            try {
                assertTrue(writer.offer(audio, audio.size))
                // Freeze only files already on disk, without giving the writer a clean stop.
                val deadline = SystemClock.elapsedRealtime() + 1800
                while (
                    live.listFiles().orEmpty().sumOf { it.length() } < audio.size * 2 &&
                        SystemClock.elapsedRealtime() < deadline
                ) Thread.sleep(20)
                assertTrue(live.copyRecursively(dir))
            } finally {
                writer.finish()
            }
            assertEquals(setOf("0-48000.m4a", "0-48000.m4a.rms"), live.list()!!.toSet())
            repeat(2) {
                db.close()
                db = Library(ctx, name)
                assertEquals(listOf(audio.size), db.parts(id).map { it.count })
                assertEquals("最后一句", db.pending().single().text)
                assertEquals(3000, db.usage().getInt("ms"))
                assertEquals(1, db.usage().getInt("interrupted"))
                assertEquals(
                    "interrupted",
                    db.readMeeting(id)!!.getJSONObject("recording").getString("status"),
                )
                assertEquals(live.list()!!.toSet(), dir.list()!!.toSet())
                assertTrue(RecordingWaveform.load(db.parts(id), true)!!.getInt(0) > 0)
            }
            db.deleteAudio(id)
            assertFalse(dir.exists())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
            live.deleteRecursively()
            dir.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun interruptedWriteOnlyRecoversTheContiguousVerifiedPrefix() {
        val dir = File(ctx.cacheDir, "crash-${UUID.randomUUID()}")
        val step = RecordingTail.step
        val pcm = ShortArray(4 * step) { 2700 }
        try {
            assertTrue(dir.mkdirs())
            for (damage in listOf("truncated", "corrupted")) {
                val tail = RecordingTail(dir)
                tail.preserve(0, pcm, step)
                tail.preserve(0, pcm, pcm.size)
                val file = File(dir, "0.tail")
                java.io.RandomAccessFile(file, "rw").use {
                    val size = it.length() / 4
                    if (damage == "truncated") it.setLength(2 * size - 1)
                    else {
                        it.seek(size + 42)
                        it.write(0x42)
                    }
                }
                val part = checkNotNull(RecordingTail.restore(dir, 0))
                assertEquals(step, part.count)
                assertFalse(file.exists())
                assertTrue(part.file.delete())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun publishedSegmentWinsAndPendingEraseNeverRestoresAJournal() {
        val name = "publish-${UUID.randomUUID()}.db"
        var db = Library(ctx, name)
        val id = db.start("keep", "zh")
        val dir = db.audioDir(id)
        val erased = db.start("delete", "zh")
        val removing = db.audioDir(erased)
        val pcm = ShortArray(recordingRate) { 1800 }
        try {
            db.beginRecording(id)
            db.beginRecording(erased)
            assertTrue(dir.mkdirs())
            assertTrue(removing.mkdirs())
            RecordingTail(removing).preserve(0, pcm, pcm.size)
            db.recordingStatus(erased, "deleting")
            val tail = RecordingTail(dir)
            tail.preserve(0, pcm, pcm.size)
            val published = RecordingWriter.publish(dir, 0, pcm, pcm.size)
            val original = published.file.readBytes()
            tail.preserve(pcm.size.toLong(), pcm, pcm.size)
            repeat(2) {
                db.close()
                db = Library(ctx, name)
                assertEquals(listOf(0L, pcm.size.toLong()), db.parts(id).map { it.start })
                assertEquals(listOf(pcm.size, pcm.size), db.parts(id).map { it.count })
                assertArrayEquals(original, published.file.readBytes())
                assertTrue(dir.list()!!.none { it.endsWith(".tail") })
                assertFalse(removing.exists())
                assertTrue(db.parts(erased).isEmpty())
                // Missing usage checkpoints must never be fabricated from recovered audio.
                assertEquals(0, db.usage().getInt("ms"))
            }
        } finally {
            db.close()
            ctx.deleteDatabase(name)
            dir.parentFile?.deleteRecursively()
        }
    }
}
