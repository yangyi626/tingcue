// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class RecordingReviewTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "review-" + UUID.randomUUID() + ".db"
    private var db = Library(ctx, name)
    private val id = db.start("本机录音", "zh")
    private val store
        get() = RecordingReview(db)

    private val dir = db.audioDir(id)
    private val defaults = RecordingReview.options(obj(), "zh")
    private val job
        get() = store.list().getJSONObject(0)

    private val ticket
        get() = job.getString("ticket")

    @After
    fun clean() {
        db.close()
        dir.deleteRecursively()
        ctx.deleteDatabase(name)
    }

    private fun record(count: Int = 2, archived: Boolean = true) {
        db.beginRecording(id)
        val tone = ShortArray(recordingRate) { if (it % 64 < 32) 4096 else -4096 }
        repeat(count) { i ->
            dir.mkdirs()
            db.segment(id, RecordingWriter.publish(dir, i * 16000L, tone, tone.size))
        }
        db.recordingStatus(id, "ready")
        if (archived) db.archived(id)
    }

    private fun answer(n: Int = 1): JSONObject {
        val body =
            obj(
                "summary" to "雨天注意物料防潮。",
                "tasks" to JSONArray().put(obj("n" to n, "title" to "准备防水布")),
                "insights" to
                    JSONArray()
                        .put(
                            obj(
                                "n" to n,
                                "statement" to "雨天覆盖物料。",
                                "basis" to "防止受潮",
                                "scope" to "雨天",
                                "method" to "遮盖",
                                "concept" to "仓储防护",
                            )
                        ),
            )
        return obj(
            "choices" to
                JSONArray()
                    .put(
                        obj(
                            "finish_reason" to "stop",
                            "message" to obj("content" to body.toString()),
                        )
                    )
        )
    }

    private fun runJob(
        resume: String = "",
        opts: JSONObject = defaults,
        token: Generation = Generation(),
        speech: (AudioPart) -> String = { if (it.start == 0L) "准备防水布" else "雨天覆盖物料防止受潮。" },
        model: (JSONObject) -> JSONObject = { answer() },
    ) {
        store.process(
            id,
            resume,
            opts,
            token,
            { p, _ -> speech(p) },
            { req, _ -> model(req) },
            {},
            { it.message ?: "error" },
        )
    }

    @Test
    fun editedTaskCannotBorrowAnotherPassageOrBypassArchiveDeduplication() {
        record(2, false)
        db.line(id, "room", "提前准备防水布")
        db.finish(id)
        db.saveArchive(db.pending().single(), "仓储", "- [ ] Prepare tarp")
        runJob()
        val t = ticket
        val draft = store.draft(id, t).put("title", "物料")
        val task = draft.getJSONArray("tasks").getJSONObject(0)
        task.put("n", 0)
        assertTrue(runCatching { store.save(id, t, draft) }.isFailure)
        assertNull(db.document("rec-" + id))
        task.put("n", 1).put("title", "prepare  tarp")
        store.save(id, t, draft)
        assertEquals(1, db.tasks().length())
    }

    @Test
    fun deletionWhileRecognitionIsInFlightPreventsAllLaterSteps() {
        record()
        var attempts = 0
        runJob(
            speech = {
                attempts++
                db.deleteAudio(id)
                "迟到转写"
            },
            model = {
                fail("late analysis")
                answer()
            },
        )
        db.close()
        db = Library(ctx, name)
        assertEquals(1, attempts)
        assertTrue(db.parts(id).isEmpty())
        assertTrue(db.search("迟到转写", "").isEmpty())
        assertEquals(0, store.list().length())
        assertEquals(0, db.tasks().length())
        assertFalse(dir.exists())
    }

    @Test
    fun existingRecordOnlyLibraryUpgradesWithFullSegmentAndShortTail() {
        // Reopen the pre-review schema with two existing AAC files. No import or re-encoding.
        db.exec("DROP TABLE recording_steps")
        db.exec("DROP TABLE recording_jobs")
        db.exec("DROP TABLE recording_notes")
        db.beginRecording(id)
        val tone = ShortArray(segmentSamples) { if (it % 64 < 32) 4096 else -4096 }
        dir.mkdirs()
        db.segment(id, RecordingWriter.publish(dir, 0L, tone, tone.size))
        db.segment(id, RecordingWriter.publish(dir, tone.size.toLong(), tone, recordingRate / 4))
        db.recordingStatus(id, "ready")
        db.archived(id)
        val audio = db.parts(id).map { it.file.readBytes() }
        db.close()
        db = Library(ctx, name)
        assertEquals(0, store.list().length())
        runJob(
            speech = { part ->
                val pcm = MediaTranscript.decodeRecording(part) {}
                assertTrue(pcm.size >= (part.count - 2048) * 2)
                if (part.start == 0L) "物料入库" else "注意防潮"
            }
        )
        val draft = store.draft(id, ticket).put("title", "整理")
        assertEquals(30000L, draft.getJSONArray("segments").getJSONObject(1).getLong("ms"))
        val doc = store.save(id, ticket, draft)
        assertTrue(db.document(doc)!!.getString("text").contains("[00:30] 注意防潮"))
        assertEquals(2, db.parts(id).size)
        db.parts(id).forEachIndexed { i, part ->
            assertArrayEquals(audio[i], part.file.readBytes())
        }
    }

    @Test
    fun historyReviewRetainsOriginalAndCitesExactPassage() {
        record(2, false)
        db.line(id, "room", "原先的发言")
        db.finish(id)
        db.saveArchive(db.pending().single(), "旧纪要", "原先的摘要")
        runJob(
            speech = { part ->
                val bytes = MediaTranscript.decodeRecording(part) {}
                assertTrue(bytes.size > 28000)
                if (part.start > 0) "雨天覆盖物料防止受潮。" else "准备防水布"
            }
        )
        assertEquals("review", job.getString("phase"))
        assertTrue(db.search("仓储防护", "").isEmpty())
        assertEquals(0, db.tasks().length())
        val t = ticket
        db.close()
        db = Library(ctx, name)
        val draft = store.draft(id, t).put("title", "物料会")
        assertEquals(1000L, draft.getJSONArray("segments").getJSONObject(1).getLong("ms"))
        val doc = store.save(id, t, draft)
        assertEquals("原先的摘要", db.document(id)!!.getString("text"))
        assertEquals("原先的发言", db.readMeeting(id)!!.getJSONArray("transcript").getString(0))
        assertEquals(doc, db.search("仓储防护", "").first().id)
        val graph = FileInsights.graph(db).getJSONObject(0)
        assertEquals("仓储防护", graph.getString("concept"))
        assertTrue(
            db.document(doc)!!.getString("text").startsWith("雨天覆盖物料防止受潮。", graph.getInt("offset"))
        )
        assertEquals(id, db.tasks().getJSONObject(0).getString("meeting"))
        assertTrue(runCatching { store.save(id, t, draft) }.isFailure)
        assertTrue(runCatching { runJob() }.isFailure)
        assertEquals(1, db.tasks().length())
        db.deleteAudio(id)
        assertNotNull(db.document(doc))
        db.delete(id)
        assertNull(db.document(doc))
        assertEquals(0, store.list().length())
    }

    @Test
    fun retryDoesNotSendCompletedAudio() {
        record()
        runJob(speech = { if (it.start > 0) error("network") else "已完成" })
        assertEquals("failed", job.getString("phase"))
        assertEquals(1, job.getInt("done"))
        val t = ticket
        db.close()
        db = Library(ctx, name)
        runJob(
            t,
            speech = {
                assertEquals(16000L, it.start)
                "雨天覆盖物料。"
            },
        )
        assertEquals("review", job.getString("phase"))
    }

    @Test
    fun pauseAndDiscardNeverPublish() {
        record()
        val token = Generation()
        runJob(
            token = token,
            speech = {
                token.cancel()
                "不应存下"
            },
        )
        assertEquals("paused", job.getString("phase"))
        store.discard(id, ticket)
        assertEquals(0, store.list().length())
        assertTrue(db.search("不应存下", "").isEmpty())
        assertEquals(2, db.parts(id).size)
    }

    @Test
    fun transcriptionOnlyAndDeletion() {
        record()
        runJob(
            opts = obj("summary" to false, "tasks" to false, "insights" to false),
            model = { error("must not call") },
        )
        val draft = store.draft(id, ticket)
        assertEquals("", draft.getString("summary"))
        assertEquals(0, draft.getJSONArray("insights").length())
        db.deleteAudio(id)
        assertEquals(0, store.list().length())
        assertTrue(runCatching { runJob() }.isFailure)
    }

    @Test
    fun interruptedReviewResumesAtAnalysisAndRollsBackInvalidEdits() {
        record()
        db.recordingStatus(id, "interrupted")
        runJob(model = { answer(50) })
        assertEquals("failed", job.getString("phase"))
        val t = ticket
        runJob(t, speech = { error("already transcribed") })
        val draft = store.draft(id, t).put("title", "整理")
        draft.getJSONArray("insights").getJSONObject(0).put("n", 3000)
        assertTrue(runCatching { store.save(id, t, draft) }.isFailure)
        assertNull(db.document("rec-" + id))
        assertEquals("review", job.getString("phase"))
        db.delete(id)
        assertEquals(0, store.list().length())
    }

    @Test
    fun silentInputNeverCreatesEmptyDocument() {
        record(1)
        runJob(speech = { "" }, model = { error("unexpected") })
        assertEquals("noSpeech", job.getString("issue"))
        assertNull(db.document("rec-" + id))
    }
}
