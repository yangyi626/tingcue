package io.tingcue.lite

import android.media.MediaMetadataRetriever
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingTest {
    @Test
    fun aacKeepsTheLastVoicedFramesAtEverySegmentBoundary() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        for (tail in listOf(16 * 1024, 16 * 1024 + 1, recordingRate + 117, 17 * 1024 - 1)) {
            val dir = File(ctx.cacheDir, "tone-" + UUID.randomUUID())
            val parts = mutableListOf<AudioPart>()
            val source = ShortArray(segmentSamples + tail)
            for (end in listOf(segmentSamples, source.size)) {
                // Two separated bursts, the second ends on the very last sample.
                for (i in (end - 6400) until end) if (i < end - 4800 || i >= end - 1280)
                    source[i] =
                        (9000 * kotlin.math.sin(i * 2.0 * Math.PI * 725 / recordingRate))
                            .toInt()
                            .toShort()
            }
            try {
                val writer = RecordingWriter(dir, { parts.add(it) }, { _, _ -> })
                try {
                    assertTrue(writer.offer(source, source.size))
                } finally {
                    writer.finish()
                }
                assertEquals(listOf(segmentSamples, tail), parts.map { it.count })
                val checks = mutableListOf<Int>()
                for (part in parts) {
                    val bytes = java.io.ByteArrayOutputStream()
                    AudioContinuityTest().decodedVoicedMs(part.file, bytes)
                    val pcm =
                        java.nio.ByteBuffer.wrap(bytes.toByteArray())
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer()
                    val data = ShortArray(pcm.remaining())
                    pcm.get(data)
                    val first = data.indexOfFirst { kotlin.math.abs(it.toInt()) > 2000 }
                    val last = data.indexOfLast { kotlin.math.abs(it.toInt()) > 2000 }
                    val span = last - first + 1
                    android.util.Log.i(
                        "CueTailCheck",
                        "in=${part.count},decoded=${data.size},first=$first,last=$last,span=$span",
                    )
                    checks.add(span)
                }
                for (length in checks) assertTrue(
                    "Expected bursts spanning 400 ms, got $checks samples",
                    length in 6240..6560,
                )
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun delayedSealDoesNotLoseTheNextFiveSeconds() {
        val dir =
            File(
                InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                "slow-${UUID.randomUUID()}",
            )
        val sealing = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val sizes = mutableListOf<Int>()
        var result = ""
        val writer =
            RecordingWriter(
                dir,
                {
                    sizes.add(it.count)
                    sealing.countDown()
                    resume.await(10, java.util.concurrent.TimeUnit.SECONDS)
                },
                { status, _ -> result = status },
            )
        try {
            try {
                writer.offer(ShortArray(segmentSamples), segmentSamples)
                assertTrue(sealing.await(10, java.util.concurrent.TimeUnit.SECONDS))
                repeat(125) { writer.offer(ShortArray(640) { 4096 }, 640) }
            } finally {
                resume.countDown()
                writer.finish()
            }
            assertEquals(listOf(segmentSamples, 5 * recordingRate), sizes)
            assertEquals("ready", result)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun retainReplayRecoverAndDelete() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val name = "recording-test-${UUID.randomUUID()}.db"
        var db = Library(ctx, name)
        val id = db.start("录音测试", "zh")
        val dir = db.audioDir(id)
        val playerError = AtomicBoolean(false)
        val playback = RecordingPlayback { playerError.set(true) }
        try {
            db.beginRecording(id)
            val writer =
                RecordingWriter(
                    dir,
                    { db.segment(id, it) },
                    { state, _ -> db.recordingStatus(id, state) },
                )
            val tone = ShortArray(recordingRate) { if (it % 64 < 32) 4096 else -4096 }
            repeat(120) {
                writer.offer(tone, tone.size)
                Thread.sleep(20)
            }
            writer.finish()
            val parts = db.parts(id)
            assertEquals(listOf(0L, 480000L, 960000L, 1440000L), parts.map { it.start })
            for (part in parts) {
                assertEquals(segmentSamples, part.count)
                val decoder = MediaMetadataRetriever()
                try {
                    decoder.setDataSource(part.file.path)
                    val duration =
                        decoder
                            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!
                            .toLong()
                    assertTrue("AAC duration: $duration", duration in 29900..30200)
                } finally {
                    decoder.release()
                }
            }
            ins.runOnMainSync { playback.play(id, parts, 29700) }
            val before = SystemClock.elapsedRealtime()
            var crossed = false
            while (!crossed && SystemClock.elapsedRealtime() - before < 7000) {
                Thread.sleep(60)
                ins.runOnMainSync { crossed = playback.state().optLong("position") >= 30500 }
            }
            assertTrue("Playback should reach the next segment", crossed)
            assertFalse(playerError.get())
            val row = db.line(id, "room", "初稿", 472000L until 488000L)
            db.correct(id, row, "定稿")
            db.finish(id)
            assertEquals(
                "ready",
                db.readMeeting(id)!!.getJSONObject("recording").getString("status"),
            )
            // Simulate process loss after a final rename, before indexing the file.
            db.recordingStatus(id, "writing")
            val loose = File(dir, "1920000-480000.m4a")
            parts.first().file.copyTo(loose)
            val partial = File(dir, "2400000-16000.m4a.part").apply { writeText("partial") }
            db.close()
            db = Library(ctx, name)
            assertEquals(5, db.parts(id).size)
            assertFalse(partial.exists())
            assertEquals(
                "interrupted",
                db.readMeeting(id)!!.getJSONObject("recording").getString("status"),
            )
            db.deleteAudio(id)
            assertFalse(dir.exists())
            val transcript = db.readMeeting(id)!!.getJSONObject("recording")
            assertEquals("deleted", transcript.getString("status"))
            assertEquals(0L, transcript.getLong("samples"))
            val turn = transcript.getJSONArray("turns").getJSONObject(0)
            assertEquals("定稿", turn.getString("text"))
            assertEquals(472000L, turn.getLong("start"))
            assertEquals(488000L, turn.getLong("end"))
            db.saveArchive(db.pending().single(), "笔记", "保留的笔记")
            assertEquals("保留的笔记", db.readMeeting(id)!!.getString("text"))
            db.delete(id)
            assertNull(db.readMeeting(id))
        } finally {
            ins.runOnMainSync { playback.stop() }
            db.close()
            ctx.deleteDatabase(name)
            dir.parentFile?.deleteRecursively()
        }
    }
}
