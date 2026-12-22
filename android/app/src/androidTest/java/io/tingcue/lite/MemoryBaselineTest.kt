// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Export only isolated synthetic databases on an explicit runner argument, never the user library.
 */
class MemoryBaselineTest {
    @Test
    fun reopenSyntheticLibraries() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val export =
            InstrumentationRegistry.getArguments().getString("exportMemoryFixtures") == "yes"
        for (kind in listOf("empty", "normal", "interrupted")) {
            val name = "fixture-" + UUID.randomUUID() + ".db"
            val id = "00000000-0000-4000-8000-000000000044"
            val audio = File(ctx.filesDir, "recordings-$name")
            val populated = kind != "empty"
            val interrupted = kind == "interrupted"
            try {
                val db = Library(ctx, name)
                try {
                    if (populated) {
                        db.addDocument(
                            "doc-44",
                            "Sample",
                            "file",
                            listOf("Synthetic task 44."),
                            "Example",
                        )
                        db.start("Test", "en", id)
                        db.beginRecording(id)
                        val tone = ShortArray(16000) { if (it % 64 < 32) 4096 else -4096 }
                        val dir = db.audioDir(id).apply { mkdirs() }
                        db.segment(id, RecordingWriter.publish(dir, 0L, tone, tone.size))
                        db.recordingStatus(id, "ready")
                        db.archived(id)
                        if (interrupted)
                            db.exec(
                                "INSERT INTO recording_jobs(meeting,ticket,options,phase,done,total) VALUES(?,?,?,'speech',0,1)",
                                id,
                                "ticket-44",
                                RecordingReview.options(obj(), "en").toString(),
                            )
                    }
                } finally {
                    db.close()
                }
                fun save(suffix: String) {
                    if (!export) return
                    val out = File(ctx.cacheDir, "memory-fixtures/$kind$suffix").apply { mkdirs() }
                    ctx.getDatabasePath(name).copyTo(File(out, "library.db"), overwrite = true)
                    if (populated) audio.copyRecursively(File(out, "recordings"), overwrite = true)
                }
                save("")
                val reopened = Library(ctx, name)
                try {
                    fun number(query: String) = reopened.rows(query) { it.getLong(0) }.single()
                    assertEquals(LEARNING_SCHEMA, number("PRAGMA user_version"))
                    val count = if (populated) 1L else 0L
                    assertEquals(count, number("SELECT COUNT(*) FROM docs"))
                    assertEquals(
                        count,
                        number("SELECT COUNT(*) FROM meetings WHERE state='archived'"),
                    )
                    assertEquals(
                        count,
                        number("SELECT COUNT(*) FROM recording_segments WHERE count=16000"),
                    )
                    assertEquals(
                        if (interrupted) 1L else 0L,
                        number("SELECT COUNT(*) FROM recording_jobs WHERE phase='paused'"),
                    )
                    assertEquals(
                        0L,
                        number("SELECT COUNT(*) FROM recording_jobs WHERE phase='speech'"),
                    )
                } finally {
                    reopened.close()
                }
                save("-reopened")
            } finally {
                ctx.deleteDatabase(name)
                audio.deleteRecursively()
            }
        }
    }
}
