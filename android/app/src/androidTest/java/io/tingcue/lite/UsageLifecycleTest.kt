// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class UsageLifecycleTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "usage-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)

    @After
    fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun stalledReadsClockChangesAndLateTranscriptCannotInflateElapsedTime() {
        val id = db.start("中断测试", "zh")
        val watchdog = InputWatchdog()
        var clock = 0L
        var frames = 0
        var restarts = 0
        var last = 0L
        MicPump({ clock }, { clock += it })
            .run(
                stopped = { frames >= 50 },
                read = { block, _ ->
                    when {
                        frames == 50 -> 0
                        frames == 25 && restarts == 0 -> 0
                        else -> {
                            if (frames >= 25) block.fill(1200)
                            frames++
                            clock += 40
                            640
                        }
                    }
                },
                restricted = { false },
                emit = { data, count, at ->
                    assertFalse(watchdog.shouldRestart(data, count, at) { false })
                    if (watchdog.total % recordingRate == 0L) {
                        db.checkpoint(id, watchdog.total)
                        db.checkpoint(id, last)
                        last = watchdog.total
                    }
                    false
                },
                cut = {},
                reopen = {
                    assertEquals(InputRecovery.NO_FRAMES, it)
                    // Alter only this fixture's wall-clock origin, not the device clock.
                    db.exec("UPDATE meetings SET started=started+86400000 WHERE id=?", id)
                    restarts++
                },
            )
        assertEquals(1, restarts)
        assertTrue(clock >= 2000 + MicPump.stallMs)
        assertEquals(32000L, watchdog.total)
        assertEquals(16000L, watchdog.zeroSamples)
        val direct = Executor { it.run() }
        val pending = mutableListOf<Runnable>()
        val observed = mutableListOf<Long>()
        val transcript =
            CloudTranscript(
                db,
                id,
                direct,
                Executor { pending.add(it) },
                direct,
                { _, _ -> error("offline") },
                { observed.add(db.usage().getLong("ms")) },
            )
        transcript.appendRoom("结束前一句", null, null, { TurnAction.NOTE }, { fail() }) { _, _, _ -> }
        transcript.close(interrupted = true)
        transcript.close()
        assertEquals(0, db.usage().getInt("meetings"))
        assertTrue(observed.isEmpty())
        pending.single().run()
        assertEquals(listOf(2000L), observed)
        assertEquals("结束前一句", db.pending().single().text)
        db.archived(id)
        db.finish(id)
        db.checkpoint(id, 999999)
        repeat(2) {
            db.close()
            db = Library(ctx, name)
            assertTrue(db.pending().isEmpty())
            assertEquals(1, db.usage().getInt("meetings"))
            assertEquals(2000L, db.usage().getLong("ms"))
            assertEquals(1, db.usage().getInt("interrupted"))
        }
    }

    @Test
    fun pendingDeletionCannotBePlayedAndRestartFinishesAudioOnlyCleanup() {
        val id = db.start("恢复", "zh")
        val dir = db.audioDir(id)
        try {
            db.beginRecording(id)
            dir.mkdirs()
            val part = AudioPart(dir.resolve("0-16000.m4a"), 0L, 16000)
            part.file.writeBytes(ByteArray(120))
            RecordingWaveform.save(part, ShortArray(16000))
            db.segment(id, part)
            db.recordingStatus(id, "ready")
            db.roomLine(id, "会后发送测试表格", 0L until 16000)
            db.checkpoint(id, 16000)
            db.tipVisible(id, 1)
            db.finish(id)
            db.saveArchive(db.pending().single(), "恢复", "- [ ] 发送测试表格")
            assertEquals(2, dir.listFiles()!!.size)
            assertEquals(1, db.parts(id).size)
            db.recordingStatus(id, "deleting")
            assertTrue(db.parts(id).isEmpty())
            repeat(2) {
                db.close()
                db = Library(ctx, name)
                assertFalse(dir.exists())
                val record = db.readMeeting(id)!!.getJSONObject("recording")
                assertEquals("deleted", record.getString("status"))
                assertEquals(0L, record.getLong("samples"))
                assertEquals(
                    "会后发送测试表格",
                    record.getJSONArray("turns").getJSONObject(0).getString("text"),
                )
                assertEquals("发送测试表格", db.tasks().getJSONObject(0).getString("title"))
                assertEquals(1000, db.usage().getInt("ms"))
                assertEquals(1, db.usage().getInt("tips"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
