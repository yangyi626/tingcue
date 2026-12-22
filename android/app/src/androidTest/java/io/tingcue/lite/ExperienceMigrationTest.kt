// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import org.junit.Assert.*
import org.junit.Test

internal class ExperienceMigrationTest : DeliveryFixture() {
    @Test
    fun emptyAndReopen() {
        repeat(3) {
            assertEquals(DATABASE_SCHEMA, db.rows("PRAGMA user_version") { it.getLong(0) }.single())
            assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
            assertTrue(db.rows("SELECT * FROM learning_job") { true }.isEmpty())
            restart()
        }
    }

    @Test
    fun copyLegacyDataFailMidUpgradeThenRetry() {
        val doc = meeting().first
        db.editPreference("", "先说结论")
        db.exec(
            "INSERT INTO followups(id,title,due,status,meeting,position) VALUES('q','QA','','open',?,7)",
            doc,
        )
        db.exec("INSERT INTO recordings VALUES(?,'ready')", doc)
        db.exec("INSERT INTO recording_segments VALUES(?,0,16000)", doc)
        val copy = "copy-$name"
        val path = app.getDatabasePath(copy).path
        try {
            db.exec("VACUUM INTO ?", path)
            run {
                val old = BundledSQLiteDriver().open(path)
                old.removeMemorySchemaForLegacyFixture()
                fun exec(sql: String) = old.prepare(sql).use { it.step() }
                // Restore the v0 table layout, including removal of dependent v2 objects.
                for (trigger in
                    listOf(
                        "expire_preference",
                        "unmirror_pref",
                        "move_anchor",
                        "forget_review",
                        "forget_method",
                        "forget_anchor",
                    )) exec("DROP TRIGGER $trigger")
                for (table in
                    listOf(
                        "hermes_preference",
                        "review_input",
                        "skill_revision",
                        "hermes_cue",
                        "hermes_feedback",
                        "skill_proof",
                        "skill_draft",
                        "review_budget",
                        "review_run",
                        "hermes_projection",
                        "hermes_sync",
                        "hermes_session",
                        "hermes_settings",
                    )) exec("DROP TABLE $table")
                exec("DROP VIEW current_observation")
                for (table in
                    listOf(
                        "experience_event",
                        "experience_evidence",
                        "experience",
                        "learning_job",
                    )) exec("DROP TABLE $table")
                exec("PRAGMA user_version=0")
                exec("CREATE TABLE experience_event(collision)")
                old.close()
            }
            assertTrue(runCatching { Library(app, copy) }.isFailure)
            val rolled = BundledSQLiteDriver().open(path)
            for (sql in
                listOf(
                    "PRAGMA user_version",
                    "SELECT count(*) FROM sqlite_master WHERE name='learning_job'",
                )) rolled.prepare(sql).use {
                assertTrue(it.step())
                assertEquals(0L, it.getLong(0))
            }
            rolled.prepare("SELECT body FROM turns ORDER BY n").use {
                assertTrue(it.step())
                assertEquals("周五上线。", it.getText(0))
            }
            rolled.prepare("DROP TABLE experience_event").use { it.step() }
            rolled.close()
            repeat(2) {
                val next = Library(app, copy)
                try {
                    for ((table, column) in
                        listOf(
                            "meetings" to "state",
                            "docs" to "updated",
                            "followups" to "position",
                            "recording_segments" to "count",
                            "turns" to "body",
                            "prefs" to "text",
                            "turn_attribution" to "revision",
                        )) {
                        val sql = "SELECT $column FROM $table ORDER BY rowid"
                        assertEquals(
                            table,
                            db.rows(sql) { it.getText(0) },
                            next.rows(sql) { it.getText(0) },
                        )
                    }
                    assertTrue(next.rows("SELECT * FROM learning_job") { true }.isEmpty())
                    assertNotNull(next.document(doc))
                } finally {
                    next.close()
                }
            }
        } finally {
            app.deleteDatabase(copy)
        }
    }
}

// A legacy copy predates both the Hermes schema and its dependent memory triggers.
internal fun androidx.sqlite.SQLiteConnection.removeMemorySchemaForLegacyFixture() {
    prepare("PRAGMA foreign_keys=OFF").use { it.step() }
    for (type in listOf("trigger", "view", "table")) {
        val names =
            prepare("SELECT name FROM sqlite_master WHERE type='$type' AND name GLOB 'mc_*'").use { s ->
                buildList { while (s.step()) add(s.getText(0)) }
            }
        for (name in names) {
            require(name.matches(Regex("mc_[a-zA-Z0-9_]+")))
            prepare("DROP $type $name").use { it.step() }
        }
    }
}
