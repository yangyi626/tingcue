// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

internal class HermesStorageTest : DeliveryFixture() {
    private val files = LearningFiles(app)
    private val profile = UUID.randomUUID().toString()
    private val scope = learningKey("qa", "project")

    private fun token() = UUID.randomUUID().toString()

    @Test
    fun concurrentQueriesCannotSeeRolledBackPermissionOrShareNativeStatement() {
        val executor = Executors.newFixedThreadPool(3)
        val reading = CountDownLatch(2)
        val release = CountDownLatch(1)
        val staged = CountDownLatch(1)
        try {
            val writer =
                executor.submit<Boolean> {
                    runCatching {
                            db.transaction {
                                db.exec("UPDATE hermes_settings SET keep=1")
                                staged.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                                error("interrupt")
                            }
                        }
                        .exceptionOrNull()
                        ?.message == "interrupt"
                }
            assertTrue(staged.await(3, TimeUnit.SECONDS))
            val readers =
                (1..2).map {
                    executor.submit<Boolean> {
                        reading.countDown()
                        (1..100).none { db.learningOptions().keep }
                    }
                }
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            assertFalse(
                db.readRows("SELECT keep FROM hermes_settings") { it.getLong(0) != 0L }.single()
            )
            release.countDown()
            assertTrue(writer.get(3, TimeUnit.SECONDS))
            readers.forEach { assertTrue(it.get(5, TimeUnit.SECONDS)) }
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(3, TimeUnit.SECONDS)
        }
    }

    @Test
    fun optInIsNeverInferredFromTheOldSchema() {
        val meeting = meeting()
        db.editPreference("", "Keep it brief")
        db.exec(
            "INSERT INTO followups(id,title,due,status,meeting,position) VALUES('first','QA','','open',?,7)",
            meeting.first,
        )
        db.exec("INSERT INTO recordings VALUES(?,'ready')", meeting.first)
        db.exec("INSERT INTO recording_segments VALUES(?,0,16000)", meeting.first)
        val copy = "migrate-$name"
        val path = app.getDatabasePath(copy).path
        try {
            db.exec("VACUUM INTO ?", path)
            val old = BundledSQLiteDriver().open(path)
            old.removeMemorySchemaForLegacyFixture()
            fun sql(q: String) = old.prepare(q).use { it.step() }
            for (trigger in
                listOf(
                    "expire_preference",
                    "unmirror_pref",
                    "move_anchor",
                    "forget_review",
                    "forget_method",
                    "forget_anchor",
                )) sql("DROP TRIGGER $trigger")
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
                )) sql("DROP TABLE $table")
            sql("DROP INDEX experience_scope")
            sql("ALTER TABLE experience DROP COLUMN realm")
            sql(
                "CREATE UNIQUE INDEX experience_scope ON experience(project,scene,lang,goal) WHERE current=1"
            )
            sql("PRAGMA user_version=1")
            sql("CREATE TABLE review_run(collision)")
            old.close()
            assertTrue(runCatching { Library(app, copy) }.isFailure)
            val raw = BundledSQLiteDriver().open(path)
            raw.prepare("PRAGMA user_version").use {
                assertTrue(it.step())
                assertEquals(1, it.getLong(0).toInt())
            }
            raw.prepare("SELECT 1 FROM sqlite_master WHERE name='hermes_settings'").use {
                assertFalse(it.step())
            }
            raw.prepare("DROP TABLE review_run").use { it.step() }
            raw.close()
            val next = Library(app, copy)
            try {
                assertEquals(
                    0L,
                    next
                        .rows("SELECT keep+reflect+apply_methods FROM hermes_settings") {
                            it.getLong(0)
                        }
                        .single(),
                )
                assertEquals(
                    7L,
                    next.rows("SELECT position FROM followups") { it.getLong(0) }.single(),
                )
                assertEquals(
                    16000L,
                    next.rows("SELECT count FROM recording_segments") { it.getLong(0) }.single(),
                )
                assertEquals(
                    "Keep it brief",
                    next.rows("SELECT text FROM prefs") { it.getText(0) }.single(),
                )
                assertNotNull(next.document(meeting.first))
                assertTrue(next.rows("SELECT * FROM hermes_session") { true }.isEmpty())
                assertTrue(next.rows("PRAGMA foreign_key_check") { true }.isEmpty())
                next.exec("PRAGMA user_version=999")
            } finally {
                next.close()
            }
            assertTrue(runCatching { Library(app, copy) }.isFailure)
        } finally {
            app.deleteDatabase(copy)
        }
    }

    @Test
    fun publishingIsAtomicAndInterruptedWritesDoNotReplaceTheReader() {
        val live = token()
        val fresh = token()
        try {
            files.stage(profile, scope, live) { File(it, "value").writeText("live") }
            assertTrue(
                runCatching {
                        files.stage(profile, scope, fresh) {
                            File(it, "value").writeText("partial")
                            throw java.io.IOException("disk full")
                        }
                    }
                    .isFailure
            )
            val current = files.locate(profile, scope, live)
            assertEquals("live", File(current, "value").readText())
            assertFalse(files.locate(profile, scope, fresh).exists())
            val partial = File(current.parentFile, ".writing").apply { mkdirs() }
            File(partial, "orphan").writeText("private")
            files.stage(profile, scope, fresh) { File(it, "value").writeText("new") }
            // Killed after rename but before replacing the DB pointer. Both are readable until GC.
            assertTrue(current.exists())
            val after = LearningFiles(app)
            after.trim(profile, scope, fresh)
            assertFalse(current.exists())
            val next = after.locate(profile, scope, fresh)
            assertEquals("new", File(next, "value").readText())
            assertFalse(File(next, "orphan").exists())
            after.erase(profile, scope)
            after.erase(profile, scope)
            assertFalse(next.exists())
        } finally {
            files.erase(profile, scope)
        }
    }

    @Test
    fun pathsAreOpaqueAndAnEscapingLinkIsNotTraversed() {
        val outside = File(app.cacheDir, token()).apply { writeText("keep") }
        try {
            assertTrue(runCatching { files.erase(profile, "../other") }.isFailure)
            assertTrue(runCatching { files.locate(profile, scope, "../../x") }.isFailure)
            files.stage(profile, scope, token()) {
                Files.createSymbolicLink(File(it, "link").toPath(), outside.toPath())
            }
            files.erase(profile, scope)
            assertEquals("keep", outside.readText())
            assertNotEquals(learningKey("a", "b:c"), learningKey("a:b", "c"))
        } finally {
            files.erase(profile, scope)
            outside.delete()
        }
    }
}
