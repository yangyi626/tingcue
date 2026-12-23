// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal class HermesEligibilityTest : StudyFixture() {
    @Test
    fun independentSpeechOnly() {
        val old = record()
        options()
        // Watch committed inserts and updates, even when a later delete hides the row.
        // These observers exist only on this fixture's SQLite connection.
        db.exec("CREATE TEMP TABLE study_writes(target TEXT)")
        for (table in listOf(
            "learning_job", "experience", "experience_evidence", "experience_event",
            "review_input", "review_run", "review_budget", "skill_draft", "skill_proof",
            "skill_revision", "hermes_projection",
        )) {
            for (event in listOf("INSERT", "UPDATE")) {
                db.exec(
                    """CREATE TEMP TRIGGER watch_${table}_$event AFTER $event ON main.$table
                       BEGIN INSERT INTO study_writes VALUES('$table'); END"""
                )
            }
        }
        fun writes() = db.rows("SELECT target FROM study_writes") { it.getText(0) }
        val leaks = mutableListOf<String>()
        fun reject(label: String, row: JSONObject) {
            val before = jobs()
            db.exec("DELETE FROM study_writes")
            val accepted = runCatching { approve(row) }.getOrDefault(false)
            val written = writes().size
            InstrumentationRegistry.getInstrumentation()
                .sendStatus(
                    2,
                    Bundle().apply { putString("eligibility", "$label writes=$written") },
                )
            if (accepted || written != 0 || jobs() != before) leaks.add("$label ${writes()}")
        }
        fun changed(sql: String) =
            record(pin = makeAnchor()).also { db.exec(sql, it.getString("meeting")) }
        reject("before-consent", old)
        reject("matcher-only", record(valid = false))
        for (identity in listOf("OTHER", "UNKNOWN")) {
            val row = record(valid = false)
            correct(row.getString("meeting"), row.getLong("n"), identity)
            reject(identity, row.put("revision", 2))
        }
        val doc = java.util.UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, anchor, "discussion", null, "")
        val other = db.roomLine(doc, "周五上线。", 0L..15999L)
        val turn = db.roomLine(doc, "谁负责回滚？", 16000L..31999L, clear = false)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        correct(doc, other, "OTHER")
        correct(doc, turn, "SELF")
        reject("manual-uncertain", obj("meeting" to doc, "n" to turn, "revision" to 2))
        reject("coach-echo", record(coach = true))
        reject("readback", record("照读谁负责回滚？"))
        reject("quoted", record("按屏幕提示，谁负责回滚？"))
        reject(
            "interruption",
            changed(
                "INSERT OR REPLACE INTO meeting_usage(meeting,samples,interrupted) VALUES(?,32000,1)"
            ),
        )
        val gap = record(pin = makeAnchor())
        db.beginRecording(gap.getString("meeting"))
        db.recordingGap(gap.getString("meeting"), 15999L, InputRecovery.NO_FRAMES)
        db.recordingStatus(gap.getString("meeting"), "ready")
        reject("recording-gap", gap)
        val interrupted = record(pin = makeAnchor())
        db.beginRecording(interrupted.getString("meeting"))
        db.recordingStatus(interrupted.getString("meeting"), "interrupted")
        reject("recording-interrupted", interrupted)
        val missing = record(valid = false)
        db.exec("DELETE FROM turn_attribution WHERE n=?", missing.getString("n"))
        correct(missing.getString("meeting"), missing.getLong("n"), "SELF", 0)
        reject("no-quality-history", missing)
        correct(missing.getString("meeting"), missing.getLong("n"), "SELF", 1)
        reject("repeated-label-no-history", missing.put("revision", 2))
        val relabel = record(valid = false, pin = makeAnchor())
        correct(relabel.getString("meeting"), relabel.getLong("n"), "OTHER")
        correct(relabel.getString("meeting"), relabel.getLong("n"), "SELF", 2)
        val original = db.speakers(relabel.getString("meeting")).getJSONObject(0)
        sources.grant(
            db,
            relabel.getString("meeting"),
            original.getLong("n"),
            relabel.getLong("n"),
            3L,
        )
        assertTrue(approve(relabel.put("revision", 3), false))
        reject("missing-range", changed("UPDATE turns SET end_sample=NULL WHERE meeting=?"))
        reject(
            "overlap",
            changed("UPDATE turns SET start_sample=15999 WHERE meeting=? AND start_sample=16000"),
        )
        reject("invalid-range", changed("UPDATE turns SET end_sample=start_sample WHERE meeting=?"))
        val clean = record(pin = makeAnchor())
        db.exec("DELETE FROM study_writes")
        assertTrue(approve(clean))
        assertTrue("observer missed accepted job", "learning_job" in writes())
        assertEquals(
            "queued",
            db.rows("SELECT stage FROM learning_job WHERE doc=?", clean.getString("meeting")) {
                    it.getText(0)
                }
                .single(),
        )
        assertEquals(emptyList<String>(), leaks)
        assertEquals(2, jobs().size)
    }

    @Test
    fun recheckAfterApproval() {
        options()
        val row = record()
        assertTrue(approve(row, false))
        val realm = scopes().single()
        assertEquals(1, db.projectedObjects(realm, db.learningOptions()).size)
        db.exec("UPDATE turns SET start_sample=0 WHERE n=?", row.getString("n"))
        restart()
        assertTrue(db.projectedObjects(realm, db.learningOptions()).isEmpty())
        assertTrue(runCatching { approve(row) }.isFailure)
    }

    @Test
    fun stringsCannotGrantPermissionsOrPromoteAnObservation() {
        val initial = db.learningOptions()
        for (field in listOf("keep", "reflect", "use", "confirmed")) {
            val command =
                operation(initial.revision)
                    .put("keep", true)
                    .put("reflect", true)
                    .put("use", true)
                    .put(field, "true")
            assertTrue(field, runCatching { db.setLearningOptions(command) }.isFailure)
            assertEquals(initial, db.learningOptions())
        }
        options()
        val turn = record()
        assertTrue(approve(turn, false))
        for (field in listOf("reflect", "confirmed")) {
            val command = JSONObject(turn.toString()).put("reflect", true).put(field, "true")
            assertTrue(field, runCatching { db.queueStudy(command) }.isFailure)
            assertNull(db.reviewWake())
        }
    }
}
