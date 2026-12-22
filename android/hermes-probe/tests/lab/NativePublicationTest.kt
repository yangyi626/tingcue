// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * Seed an Android approval locally. All published bytes and reopen operations use the real worker.
 */
internal class NativePublicationTest : ApprovalFixture() {
    private val api = (app.applicationContext as HermesApplication).learningPort
    private val files = LearningFiles(app)

    private fun drain() {
        val index = HermesIndex(db, api)
        var count = 0
        while (index.step { true }) check(++count <= 6)
        assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isEmpty())
    }

    private fun report(line: String) =
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("stream", line) })

    @Test
    fun diskFullBeforeCompletionThenRestoreOnlyValidHistory() {
        val profile = options(use = true).profile
        val pending = proposal()
        val first = confirm(pending)
        val scope = first.realm
        fun ready(revision: Long) {
            val card = db.currentSkill(scope)!!
            assertEquals(revision, card.revision)
            assertTrue(db.skillReady(card))
            val book =
                db.liveSkills(MeetingScope("QA", anchor, "QA"), "discussion", "zh", "") { true }!!
            try {
                val hit = book.snapshot.match(book.scope, "回滚", Applicability.OPEN)!!
                assertEquals(revision, hit.revision)
                assertEquals(card.action, hit.method)
            } finally {
                book.close()
            }
        }
        try {
            // Abort only the last SQL statement after native files have been replaced.
            db.exec(
                """CREATE TRIGGER no_completion BEFORE DELETE ON hermes_sync
                WHEN EXISTS(SELECT 1 FROM hermes_projection WHERE scope=OLD.scope)
                BEGIN SELECT RAISE(ABORT,'disk full'); END"""
            )
            assertTrue(HermesIndex(db, api).step { true })
            assertFalse(db.skillReady(first))
            assertTrue(db.rows("SELECT 1 FROM hermes_projection") { true }.isEmpty())
            assertEquals(1L, db.rows("SELECT attempts FROM hermes_sync") { it.getLong(0) }.single())
            restart()
            assertFalse(db.skillReady(first))
            db.exec("DROP TRIGGER no_completion")
            drain()
            ready(1)
            db.reviewSkill(action(first.id, 1, "edit").put("method", "什么情况下需要回滚？"))
            drain()
            ready(2)
            assertTrue(
                runCatching {
                        db.reviewSkill(
                            action(first.id, 2, "restore").put("from", 1).put("confirmed", false)
                        )
                    }
                    .isFailure
            )
            db.reviewSkill(action(first.id, 2, "restore").put("from", 1))
            drain()
            restart()
            ready(3)
            assertEquals(first.action, db.currentSkill(scope)!!.action)
            val source = db.validProof(pending.job, scope)!!.sample
            db.delete(source.doc)
            restart()
            drain()
            assertNull(db.currentSkill(scope))
            assertTrue(
                runCatching { db.reviewSkill(action(first.id, 3, "restore").put("from", 1)) }
                    .isFailure
            )
            report("PUBLICATION fault=before-completion visible=0 revisions=1,2,3 invalidRestore=0")
        } finally {
            files.erase(profile, scope)
        }
    }

    @Test
    fun repeatedSelectionCapacityAndDeletionAcrossReopen() {
        val profile = options().profile
        val text = "先说成本再说收益"
        fun select(value: String) {
            val request =
                db.rows("SELECT uid,revision FROM pref_metadata WHERE text=?", value) {
                        operation(it.getLong(1)).put("id", it.getText(0)).put("enabled", true)
                    }
                    .single()
            db.selectMemory(request)
        }
        try {
            db.editPreference("", text)
            repeat(2) { select(text) }
            drain()
            restart()
            val locator =
                db.rows("SELECT locator FROM hermes_projection WHERE kind='user'") { it.getText(0) }
                    .single()
            val path = File(files.locate(profile, preferenceRealm, locator), "memories/USER.md")
            assertEquals(text, path.readText().trim())
            val tooLarge = "长".repeat(1375)
            db.exec("INSERT INTO prefs(text) VALUES(?)", tooLarge)
            db.exec(
                "INSERT INTO pref_metadata VALUES(?,?,NULL,NULL,1,1)",
                tooLarge,
                java.util.UUID.randomUUID().toString(),
            )
            assertEquals("CAPACITY", runCatching { select(tooLarge) }.exceptionOrNull()?.message)
            assertEquals(text, path.readText().trim())
            db.editPreference(text, "")
            restart()
            drain()
            assertFalse(path.exists())
            assertTrue(db.rows("SELECT 1 FROM hermes_projection") { true }.isEmpty())
            report("MEMORY selections=2 copies=1 overflow=CAPACITY lost=0 deletedResidual=0")
        } finally {
            files.erase(profile, preferenceRealm)
        }
    }

    @Test
    fun recordingAndLegacyStyleCannotSupplyStudyPairs() {
        fun capture(style: Long?, scene: String): org.json.JSONObject {
            val id = java.util.UUID.randomUUID().toString()
            db.startSession("QA", "zh", id, anchor, scene, style, null)
            db.beginRecording(id)
            db.recordingStatus(id, "ready")
            val before = db.roomLine(id, "周五上线。", 0L..15999L)
            val own = db.roomLine(id, "谁负责回滚？", 16000L..31999L)
            db.finish(id)
            db.saveArchive(db.pending().single { it.id == id }, "QA", "QA")
            correct(id, before, "OTHER")
            correct(id, own, "SELF")
            return obj("meeting" to id, "n" to own, "revision" to 2)
        }
        val recording = capture(null, "recording")
        val legacy = capture(1L, "discussion")
        val profile = options(reflect = false).profile
        val echoed = record("谁来核对回滚预案？", coach = true)
        db.exec(
            "UPDATE turns SET body='请先了解谁负责回退安排。' WHERE meeting=? AND role='coach'",
            echoed.getString("meeting"),
        )
        for (denied in listOf(recording, legacy, echoed, record(valid = false))) {
            assertTrue(runCatching { approve(denied, false) }.isFailure)
        }
        assertTrue(jobs().isEmpty())
        val selected = record("谁确认回滚预案？")
        assertTrue(approve(selected, false))
        val realm = scopes().single()
        try {
            drain()
            restart()
            val result = HermesIndex(db, api).search(jobs().single(), "回滚") { true }
            assertEquals(1, result.length())
            assertEquals(selected.getString("meeting"), result.getJSONObject(0).getString("doc"))
            assertTrue(db.rows("SELECT 1 FROM review_budget") { true }.isEmpty())
            report("CONSENT recording=0 legacy=0 coach=0 matcher=0 authorized=1 sends=0")
        } finally {
            files.erase(profile, realm)
        }
    }
}
