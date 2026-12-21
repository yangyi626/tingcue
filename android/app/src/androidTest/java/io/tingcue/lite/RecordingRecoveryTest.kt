// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class RecordingRecoveryTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun retainedBeanGapSurvivesTailRecoveryWithoutInventingAudio() {
        val name = "bean-tail-${UUID.randomUUID()}.db"
        var db = Library(ctx, name)
        val id = db.start("bean", "zh")
        val dir = db.audioDir(id)
        try {
            db.beginRecording(id, bean = true)
            check(dir.mkdirs() || dir.isDirectory)
            val index = BeanIndex(dir)
            index.bind()
            val step = RecordingTail.step
            val pcm = ShortArray(step * 2) { 3500 }
            index.offer(BeanSpan(0, 0, null, step, false))
            index.offer(BeanSpan(step + 320, step, null, step, false))
            val saved = RecordingTail(dir).preserve(0, pcm, pcm.size, sync = true)
            assertEquals(pcm.size, saved)
            index.checkpoint(saved.toLong())
            assertFalse(index.failed)
            repeat(2) {
                db.close()
                db = Library(ctx, name)
                val recording = db.readMeeting(id)!!.getJSONObject("recording")
                assertEquals("interrupted", recording.getString("status"))
                assertEquals(pcm.size, recording.getInt("samples"))
                val gaps = recording.getJSONArray("gaps")
                assertEquals(1, gaps.length())
                assertEquals(step, gaps.getJSONObject(0).getInt("sample"))
            }
            db.deleteAudio(id)
            db.close()
            db = Library(ctx, name)
            assertFalse(dir.exists())
            assertTrue(db.parts(id).isEmpty())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
            dir.deleteRecursively()
        }
    }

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

    @Test
    fun indexFailureCannotDiscardLaterAudioAndRecoveryIsIdempotent() {
        for (permanent in listOf(false, true)) {
            val name = "index-${UUID.randomUUID()}.db"
            var db = Library(ctx, name)
            val id = db.start("QA", "zh")
            val dir = db.audioDir(id)
            var state = ""
            var saved = -1L
            var attempts = 0
            val lengths = listOf(segmentSamples, segmentSamples, 8159)
            try {
                db.beginRecording(id)
                val writer =
                    RecordingWriter(
                        dir,
                        { part ->
                            if (++attempts == 1 || permanent)
                                error("temporary local transaction failure")
                            db.segment(id, part)
                        },
                        { result, total ->
                            state = result
                            saved = total
                            db.recordingStatus(id, state)
                        },
                    )
                try {
                    for (size in lengths) assertTrue(
                        writer.offer(ShortArray(size) { if (it % 60 < 30) 8200 else -8200 }, size)
                    )
                } finally {
                    writer.finish()
                }
                assertEquals(if (permanent) "interrupted" else "ready", state)
                assertEquals(if (permanent) 0L else lengths.sum().toLong(), saved)
                assertEquals(3, dir.list()!!.count { it.endsWith(".m4a") })
                repeat(2) {
                    db.close()
                    db = Library(ctx, name)
                    val parts = db.parts(id)
                    assertEquals(lengths, parts.map { it.count })
                    assertEquals(listOf(0L, 480000L, 960000L), parts.map { it.start })
                    assertTrue(parts.all { it.file.isFile && it.file.length() > 0 })
                }
                db.deleteAudio(id)
                assertFalse(dir.exists())
            } finally {
                db.close()
                ctx.deleteDatabase(name)
                dir.parentFile?.deleteRecursively()
            }
        }
    }

    @Test
    fun stopCheckpointRecoversAShortSuffixExactlyOnceAndRejectsDamage() {
        val dir = File(ctx.cacheDir, "last-${UUID.randomUUID()}")
        try {
            assertTrue(dir.mkdirs())
            val step = RecordingTail.step
            for (size in listOf(1, 123, step - 1, step + 123, segmentSamples - 1)) {
                val pcm = ShortArray(size) { if (it % 60 < 30) 4000 else -4000 }
                val journal = RecordingTail(dir)
                journal.preserve(0, pcm, size)
                journal.preserve(0, pcm, size, complete = true)
                val part = requireNotNull(RecordingTail.restore(dir, 0))
                assertEquals(size, part.count)
                assertTrue(part.file.length() > 0)
                assertNull(RecordingTail.restore(dir, 0))
                assertTrue(part.file.delete())
            }
            for (damage in listOf("length", "data", "truncated", "extra")) {
                val pcm = ShortArray(step + 321) { 5000 }
                RecordingTail(dir).preserve(0, pcm, pcm.size, complete = true)
                java.io.RandomAccessFile(File(dir, "0.tail"), "rw").use { out ->
                    when (damage) {
                        "length" -> {
                            out.seek(out.length() - 6)
                            out.writeShort(42)
                        }
                        "data" -> {
                            out.seek(out.length() / 2)
                            out.writeShort(42)
                        }
                        "extra" -> out.setLength(out.length() + 1)
                        else -> out.setLength(out.length() - 1)
                    }
                }
                val part = requireNotNull(RecordingTail.restore(dir, 0))
                assertEquals(damage, step, part.count)
                assertTrue(part.file.delete())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun interruptedStopAndASecondStopStillWaitForTheSameFinalFile() {
        val dir = File(ctx.cacheDir, "drain-${UUID.randomUUID()}")
        val published = CountDownLatch(1)
        val allowIndex = CountDownLatch(1)
        val returned = CountDownLatch(2)
        val interrupted = AtomicBoolean()
        val statuses = mutableListOf<Pair<String, Long>>()
        val parts = mutableListOf<Int>()
        val writer =
            RecordingWriter(
                dir,
                {
                    parts.add(it.count)
                    published.countDown()
                    check(allowIndex.await(5, TimeUnit.SECONDS))
                },
                { status, saved -> statuses.add(status to saved) },
            )
        try {
            assertTrue(writer.offer(ShortArray(1337) { 47 }, 1337))
            val first = thread {
                writer.finish()
                interrupted.set(Thread.currentThread().isInterrupted)
                returned.countDown()
            }
            assertTrue(published.await(3, TimeUnit.SECONDS))
            val second = thread {
                writer.finish()
                returned.countDown()
            }
            first.interrupt()
            assertFalse(writer.offer(ShortArray(1), 1))
            assertFalse(returned.await(100, TimeUnit.MILLISECONDS))
            assertEquals(2L, returned.count)
            allowIndex.countDown()
            first.join(3000)
            second.join(3000)
            assertEquals(0L, returned.count)
            assertTrue(interrupted.get())
            assertEquals(listOf(1337), parts)
            assertEquals(listOf("ready" to 1337L), statuses)
        } finally {
            allowIndex.countDown()
            writer.finish()
            dir.deleteRecursively()
        }
    }
}
