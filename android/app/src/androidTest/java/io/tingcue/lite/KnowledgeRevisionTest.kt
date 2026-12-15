// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class KnowledgeRevisionTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun pinnedPreviewsCannotCrossARevisionDisableOrDelete() {
        val name = "pin-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.addDocument("z", "晨会", "note", listOf("## 决议\n- 项目周三启动。\n- 何敏负责验收。"))
            val cache = PreparedVoice()
            val original = db.pinnedQuotes(id, "zh")
            assertEquals(2, original.size)
            assertTrue(db.pinnedQuotes(id, "en").isEmpty())
            val preview = db.visibleDocuments(id, "zh").getJSONObject(0).getJSONArray("voiceQuotes")
            assertEquals(
                original.map { it.ticket },
                (0..1).map { preview.getJSONObject(it).getString("ticket") },
            )
            db.revise(id, original.first().line.source.updated, "", true, "项目周四启动。何敏负责验收。")
            val revised = db.pinnedQuotes(id, "zh")
            assertEquals(2, revised.size)
            assertEquals(
                0,
                cache.warmQuotes(cache.reserveQuote()!!, original.map { it.ticket }, revised) { _, _
                    ->
                    error("stale")
                },
            )
            assertTrue(db.search("谁负责验收？", "", id).contains(revised.last().line.source))
            db.revise(id, revised.first().line.source.updated, "", false, null)
            assertTrue(db.pinnedQuotes(id, "zh").isEmpty())
            db.delete(id)
            assertTrue(db.pinnedQuotes(id, "zh").isEmpty())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun aNewOptInCannotRestoreAnOldDraftOrBeClearedByALateCleanup() {
        val name = "consent-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            fun draft(id: String, consent: Long) {
                db.addDocument(id, id, "note", listOf("QA"))
                db.saveCandidate(id, db.document(id)!!.getLong("updated"), "语气轻松", consent)
            }
            draft("old", 0)
            draft("new", 1)
            db.close()
            db = Library(ctx, name)
            assertEquals(1, db.candidates(1).length())
            assertTrue(runCatching { db.editPreference("", "test", "old", consent = 1) }.isFailure)
            assertTrue(runCatching { db.editPreference("", "test", "new", consent = -1) }.isFailure)
            db.clearCandidates(1)
            assertEquals(0, db.candidates(0).length())
            assertEquals("new", db.candidates(1).getJSONObject(0).getString("id"))
            db.editPreference("", "轻松", "new", consent = 1)
            db.clearCandidates(2)
            assertEquals(listOf("轻松"), db.preferences())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun scopeSurvivesMigrationAndCannotAccidentallyWiden() {
        val name = "scope-" + UUID.randomUUID() + ".db"
        val old =
            androidx.sqlite.driver.bundled
                .BundledSQLiteDriver()
                .open(ctx.getDatabasePath(name).path)
        old.prepare("CREATE TABLE prefs(text TEXT PRIMARY KEY)").use { it.step() }
        old.prepare("INSERT INTO prefs VALUES('简洁')").use { it.step() }
        old.close()
        var db = Library(ctx, name)
        try {
            db.editPreference("", "先讲时间", scene = "briefing", lang = "zh")
            db.editPreference("", "先讲结论", scene = "briefing")
            db.editPreference("", "Brief answer", lang = "en")
            db.close()
            db = Library(ctx, name)
            assertEquals(listOf("简洁", "先讲结论", "先讲时间"), db.preferencesFor("briefing", "zh"))
            assertEquals(listOf("简洁", "先讲结论", "Brief answer"), db.preferencesFor("briefing", "en"))
            assertEquals(listOf("简洁", "Brief answer"), db.preferencesFor("speech", "en"))
            assertEquals(listOf("简洁"), db.preferencesFor("discussion", "zh"))
            val row = db.preferenceDetails().getJSONObject(1)
            assertEquals("briefing", row.getString("scene"))
            assertEquals("zh", row.getString("lang"))
            assertTrue(runCatching { db.editPreference("简洁", "先讲时间") }.isFailure)
            assertTrue(runCatching { db.editPreference("简洁", "x", lang = "fr") }.isFailure)
            assertTrue(runCatching { db.editPreference("简洁", "x", scene = "other") }.isFailure)
            assertEquals(listOf("简洁"), db.preferencesFor("speech", "zh"))
            db.editPreference("先讲时间", "先讲时间", scene = "discussion", lang = "zh")
            assertEquals(listOf("简洁", "先讲时间"), db.preferencesFor("discussion", "zh"))
            assertFalse(db.preferencesFor("briefing", "zh").contains("先讲时间"))
            db.editPreference("先讲时间", "")
            db.close()
            db = Library(ctx, name)
            assertFalse(db.preferences().contains("先讲时间"))
            db.editPreference("", "先讲时间")
            assertTrue(db.preferencesFor("speech", "en").contains("先讲时间"))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun brevityDoesNotRemoveAnExclusiveDecision() {
        val data =
            obj(
                "question" to "本轮只保留哪项服务？",
                "references" to jsonList(listOf(obj("text" to "本轮只保留上门收件。"))),
                "preferences" to jsonList(listOf("尽量简短")),
            )
        assertFalse(CueEvidence.supported("保留上门收件。", data))
        assertTrue(CueEvidence.supported("仅保留上门收件。", data))
        assertTrue(CueEvidence.supported("范围尚未确认。", data))
        data.put("previous", "现在不再有这个限制。")
        assertTrue(CueEvidence.supported("保留上门收件。", data))
        val en =
            obj(
                "question" to "Which feature do we keep only?",
                "previous" to "Keep only the search box.",
            )
        assertFalse(CueEvidence.supported("Keep search.", en))
        assertTrue(CueEvidence.supported("Keep only search.", en))
        assertTrue(
            CueEvidence.supported(
                "Vote now.",
                obj("question" to "Only ten minutes left. How do we pick?"),
            )
        )
        val timing =
            obj(
                "question" to "When is the event?",
                "references" to
                    jsonList(listOf(obj("text" to "It moved from Wednesday to Friday."))),
            )
        assertTrue(CueEvidence.guidance(timing).isNotEmpty())
        timing.put("question", "What was the original date?")
        assertEquals("", CueEvidence.guidance(timing))
    }

    @Test
    fun draftRequiresConfirmationAndForgettingSurvivesRestart() {
        val name = "profile-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            val statement = "我习惯先说结论，再讲原因"
            assertNull(styleExample("我希望周五上线。"))
            assertEquals(statement, styleExample("决定周五交付。" + statement + "。"))
            val id = db.start("汇报", "zh")
            db.line(id, "room", "决定周五交付。")
            db.line(id, "coach", statement)
            db.finish(id)
            assertNull(styleExample(db.pending().single().text))
            db.saveArchive(db.pending().single(), "汇报", "周五交付。")
            val version = db.document(id)!!.getLong("updated")
            db.saveCandidate(id, version, statement)
            assertTrue(db.preferences().isEmpty())
            assertEquals(1, db.candidates().length())
            db.editPreference("", "先讲结论", id)
            assertEquals(0, db.candidates().length())
            db.close()
            db = Library(ctx, name)
            assertEquals(listOf("先讲结论"), db.preferences())
            db.editPreference("先讲结论", "")
            db.saveCandidate(id, version, statement)
            db.revise(id, version, "", false, null)
            assertTrue(runCatching { db.editPreference("", statement, id) }.isFailure)
            db.close()
            db = Library(ctx, name)
            assertTrue(db.preferences().isEmpty())
            assertEquals(0, db.candidates().length())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun pinnedProjectFollowsTheMeetingIntoTheNextSession() {
        val name = "scope-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            db.addDocument("seed", "合同", "note", listOf("正在审批"))
            db.revise("seed", db.document("seed")!!.getLong("updated"), "蓝鹭", true, null)
            val meeting = db.start("合同", "zh", pinned = "seed")
            db.line(meeting, "room", "终审定在周二")
            db.finish(meeting)
            db.delete("seed")
            db.saveArchive(db.pending().single(), "合同", "终审定在周二")
            assertEquals("蓝鹭", db.document(meeting)!!.getString("project"))
            assertEquals(meeting, db.search("终审日期", "蓝鹭").first().id)
            assertTrue(db.search("终审日期", "白鹭").isEmpty())
            assertTrue(db.recent().isEmpty())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun latestDecisionsSurviveRepeatedOpenQuestions() {
        val name = "crowded-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        val projects = listOf("蓝鹭", "白鹭", "星桥", "晨星", "北站", "南站")
        val cases =
            listOf(
                "合同复核日期最终定在哪一天" to "合同复核改到四月",
                "如果预算减半应该优先保留什么功能" to "预算减半只保留离线验票模块",
                "发布评审由哪个团队负责" to "平台组负责发布评审",
                "Which office hosts the kickoff meeting" to "Kickoff meeting venue is office",
                "How many spare seats can we reserve" to "Reserve spare seats for group",
            )
        val expected = mutableMapOf<Pair<String, String>, Pair<String, String>>()
        fun meeting(project: String, body: String): String {
            val id = db.start(project, "zh")
            db.line(id, "room", body)
            db.finish(id)
            checkNotNull(db.saveArchive(db.pending().single { it.id == id }, "周会", body))
            return id
        }
        try {
            for ((n, project) in projects.withIndex()) {
                val pin = "pin$n"
                db.addDocument(pin, project, "note", listOf("项目索引"))
                db.revise(pin, db.document(pin)!!.getLong("updated"), project, true, null)
                val open = cases.joinToString("？ ") { it.first } + "？"
                repeat(36) { meeting(project, open + "  待确认 " + it) }
                for ((question, fact) in cases) {
                    val id = meeting(project, "旧安排已撤销")
                    val body = "$fact${n+1}。"
                    db.revise(id, db.document(id)!!.getLong("updated"), project, true, body)
                    expected[project to question] = id to body
                }
                meeting(project, open)
            }
            db.close()
            db = Library(ctx, name)
            val missed = mutableListOf<String>()
            val samples = mutableListOf<Long>()
            for ((index, project) in projects.withIndex()) for ((q, _) in cases) {
                val (id, body) = expected.getValue(project to q)
                val pin = if (index % 2 == 0) "pin$index" else ""
                val started = SystemClock.elapsedRealtimeNanos()
                val result = db.search(q, project, pin)
                samples.add((SystemClock.elapsedRealtimeNanos() - started) / 1000)
                assertTrue(result.all { it.project == project && "旧安排" !in it.text })
                if (result.take(3).none { it.id == id && it.text == body })
                    missed.add("$project $q")
            }
            samples.sort()
            java.io
                .File(ctx.cacheDir, "qa-recall-summary.json")
                .writeText(
                    obj(
                            "missed" to missed.size,
                            "total" to samples.size,
                            "medianUs" to samples[14],
                            "p95Us" to samples[28],
                            "maxUs" to samples.last(),
                        )
                        .toString()
                )
            for ((index, project) in projects.withIndex()) for ((q, _) in cases) {
                val (id, _) = expected.getValue(project to q)
                val pin = if (index % 2 == 0) "pin$index" else ""
                db.delete(id)
                assertFalse(db.search(q, project, pin).any { it.id == id })
            }
            assertEquals("Missed ${missed.size}/30: ${missed.take(5)}", emptyList<String>(), missed)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun recentEvidenceUsesTheAnswerClauseAndOnlyEnabledProjectSources() {
        val name = "mixed-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            fun save(id: String, body: String, project: String = "北站", enabled: Boolean = true) {
                db.addDocument(id, id, "note", listOf(body))
                db.revise(id, db.document(id)!!.getLong("updated"), project, enabled, null)
            }
            val question = "合同复核日期最终定在哪一天"
            repeat(35) { save("open$it", "$question？") }
            save("decision", "谁负责？合同复核日期改到周六。")
            save("recent", "$question？场地已经预订。")
            save("hidden", "合同复核日期改到周一。", enabled = false)
            save("other", "合同复核日期改到周二。", "南站")
            save("pin", "项目索引")
            val result = db.search(question, "南站", "pin")
            assertEquals("pin", result.first().id)
            assertTrue(result.any { it.id == "decision" })
            assertTrue(result.none { it.id == "hidden" || it.project != "北站" })
            assertTrue(db.search("周一", "", browse = true).any { it.id == "hidden" })
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun thirtyProjectRevisionsSurviveRestartAndDeletion() {
        val name = "versions-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            val ask = "合同复核日期是哪一天？"
            for (i in 1..30) {
                val id = "source-$i"
                db.addDocument(id, "合同复核", "note", listOf("旧合同复核日期是三月一日。"))
                val first = db.document(id)!!.getLong("updated")
                db.revise(id, first, "组$i", true, "合同复核日期已改到四月${i}日。")
                assertTrue(runCatching { db.revise(id, first, "组$i", true, "过时修改") }.isFailure)
            }
            db.close()
            db = Library(ctx, name)
            for (i in 1..30) {
                val id = "source-$i"
                val project = "组$i"
                val hits = db.search(ask, project)
                assertEquals(listOf(id), hits.map { it.id })
                assertEquals(project, hits.first().project)
                assertTrue(hits.first().text.contains("四月${i}日"))
                assertTrue(db.search("三月", project).isEmpty())
                val doc = db.readMeeting(id)!!
                assertEquals(1, doc.getJSONArray("versions").length())
                assertTrue(
                    doc.getJSONArray("versions")
                        .getJSONObject(0)
                        .getString("excerpt")
                        .contains("三月")
                )
                val updated = doc.getLong("updated")
                db.revise(id, updated, project, false, null)
                assertTrue(db.search(ask, project, id).isEmpty())
                db.delete(id)
                assertNull(db.readMeeting(id))
                assertTrue(db.search(ask, project).isEmpty())
            }
            assertTrue(db.search(ask, "", browse = true).isEmpty())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun interruptedCommitIsInvisibleAndRetryPreservesTheCurrentProject() {
        val name = "atomic-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        fun ddl(sql: String) {
            androidx.sqlite.driver.bundled
                .BundledSQLiteDriver()
                .open(ctx.getDatabasePath(name).path)
                .use { c -> c.prepare(sql).use { it.step() } }
        }
        try {
            for (project in listOf("东区", "西区")) {
                db.addDocument(project, "实施", "note", listOf("项目启动。"))
                db.revise(project, db.document(project)!!.getLong("updated"), project, true, null)
            }
            val id = db.start("复核", "zh", pinned = "东区")
            db.line(id, "room", "复核日是周五。")
            db.line(id, "coach", "不作为发言。")
            db.finish(id)
            val p = db.pending().single()
            ddl(
                "CREATE TRIGGER abort_archive BEFORE UPDATE OF state ON meetings WHEN NEW.state='archived' BEGIN SELECT RAISE(ABORT,'synthetic fault'); END"
            )
            try {
                assertTrue(runCatching { db.saveArchive(p, "复核", "复核日是周五。") }.isFailure)
                assertNull("Half-committed note", db.document(id))
                assertTrue(db.search("复核日", "东区").none { it.id == id })
                assertEquals(p, db.pending().single())
            } finally {
                ddl("DROP TRIGGER abort_archive")
            }
            db.close()
            db = Library(ctx, name)
            val version = requireNotNull(db.saveArchive(db.pending().single(), "复核", "复核日是周五。"))
            assertEquals(version, db.document(id)!!.getLong("updated"))
            db.revise(id, version, "东区", true, "复核日改到周三。")
            db.saveCandidate(id, version, "先讲结论")
            assertNull(db.saveArchive(p, "复核", "复核日是周五。"))
            db.close()
            db = Library(ctx, name)
            assertEquals(0, db.candidates().length())
            assertTrue(db.pending().isEmpty())
            assertTrue(db.search("复核日", "西区").none { it.id == id })
            val result = db.search("复核日", "东区").single { it.id == id }
            assertEquals("复核日改到周三。", result.text)
            db.delete(id)
            assertNull(db.saveArchive(p, "复核", "复核日又改了。"))
            db.saveCandidate(id, result.updated, "迟到的偏好")
            db.close()
            db = Library(ctx, name)
            assertNull(db.document(id))
            assertEquals(0, db.candidates().length())
            assertTrue(db.search("复核日", "东区").none { it.id == id })
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun archiveRetryKeepsCorrectionsAndOriginalSpeechEvenWithoutAudio() {
        val name = "archive-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("发布会", "zh")
            db.line(id, "room", "发布日期暂定周五。")
            db.line(id, "coach", "不应作为原话。")
            db.finish(id)
            val pending = db.pending().single()
            db.saveArchive(pending, "发布会", "发布日期为周五。")
            db.revise(id, db.document(id)!!.getLong("updated"), "发布会", true, "发布日期待定。")
            db.saveArchive(pending, "发布会", "发布日期为周五。")
            val doc = db.readMeeting(id)!!
            assertEquals("发布日期待定。", doc.getString("text"))
            assertEquals(1, doc.getJSONArray("transcript").length())
            assertEquals("发布日期暂定周五。", doc.getJSONArray("transcript").getString(0))
            db.delete(id)
            assertTrue(db.search("发布日期", "发布会").isEmpty())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
