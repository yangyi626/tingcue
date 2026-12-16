// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PersonalPrivacyTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "erase-" + UUID.randomUUID() + ".db"
    private var db = Library(ctx, name)

    @After
    fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun ticketsExpireAndDoNotCrossScopesOrRevisions() {
        var time = 0L
        val tickets = EraseTickets(db) { time }
        fun ticket() = tickets.preview("profile").getString("token")
        val a = ticket()
        assertTrue(runCatching { tickets.consume("all", a) }.isFailure)
        assertTrue(runCatching { tickets.consume("profile", a) }.isFailure)
        val b = ticket()
        db.editPreference("", "先讲结论")
        assertTrue(runCatching { tickets.consume("profile", b) }.isFailure)
        val c = ticket()
        time += 60001
        assertTrue(runCatching { tickets.consume("profile", c) }.isFailure)
        val d = ticket()
        tickets.consume("profile", d)
        assertTrue(runCatching { tickets.consume("profile", d) }.isFailure)
    }

    @Test
    fun deletingOnlyAudioAndThenProfileKeepsTheMeeting() {
        val id = db.start("资料", "zh")
        db.roomLine(id, "我周五补排期", identity = Identity.SELF)
        db.beginRecording(id)
        val dir = db.audioDir(id)
        dir.mkdirs()
        dir.resolve("0-100.m4a").writeBytes(ByteArray(8))
        dir.resolve("0-100.rms").writeBytes(ByteArray(4))
        db.recordingStatus(id, "ready")
        db.checkpoint(id, 16000)
        db.finish(id)
        db.saveArchive(db.pending().single(), "资料", "周会")
        db.editPreference("", "先讲结论")
        val audioJob = startCleanup("recordings")
        audioJob.finish { fail("recordings-only scope ran an unrelated operation") }
        assertNull(audioJob.pending())
        assertFalse(dir.exists())
        assertEquals(1, db.preferences().size)
        assertEquals(1, db.tasks().length())
        db.eraseUserProfile()
        db.close()
        db = Library(ctx, name)
        assertEquals(1, db.usage().getInt("meetings"))
        assertTrue(db.preferences().isEmpty())
        assertEquals(0, db.history(Long.MAX_VALUE).length())
        assertEquals("UNKNOWN", db.speakers(id).getJSONObject(0).getString("identity"))
        assertEquals(1, db.tasks().length())
        assertNotNull(db.document(id))
    }

    @Test
    fun updateFailureRollsBackAndLeavesDatabaseReadable() {
        db.editPreference("", "原偏好")
        db.exec(
            "CREATE TRIGGER simulate_failure BEFORE DELETE ON personal_profile BEGIN SELECT RAISE(ABORT,'test'); END"
        )
        assertTrue(
            runCatching {
                    db.transaction {
                        db.exec("DELETE FROM prefs")
                        db.exec("DELETE FROM personal_profile")
                    }
                }
                .isFailure
        )
        db.close()
        db = Library(ctx, name)
        assertEquals(listOf("原偏好"), db.preferences())
        assertEquals("ok", db.rows("PRAGMA quick_check") { it.getText(0) }.single())
    }

    @Test
    fun playbackDoesNotImplyVisibilityAndLateCallbacksCannotUndoInterruption() {
        val id = db.start("stats", "zh")
        db.checkpoint(id, 16000)
        db.tipPlayback(id, 1, "QUEUED")
        db.tipPlayback(id, 1, "PLAYED")
        db.tipVisible(id, 2)
        db.tipPlayback(id, 2, "FAILED")
        db.tipPlayback(id, 3, "PLAYING")
        db.tipVisible(id, 3)
        db.finish(id)
        db.close()
        db = Library(ctx, name)
        db.tipPlayback(id, 3, "PLAYED")
        assertEquals(2, db.usage().getInt("tips"))
        assertEquals(
            listOf("PLAYED", "FAILED", "INTERRUPTED"),
            db.rows("SELECT playback FROM tip_event ORDER BY turn") { it.getText(0) },
        )
    }

    @Test
    fun damagedCopyIsNotRebuiltOrRemoved() {
        val file = ctx.getDatabasePath(name + "-damaged")
        val bytes = ByteArray(8192) { 0x4a }
        file.writeBytes(bytes)
        try {
            assertTrue(runCatching { Library(ctx, file.name) }.isFailure)
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            ctx.deleteDatabase(file.name)
        }
    }

    @Test
    fun outOfSpaceAbortsWriteThenExistingDataCanBeReopened() {
        db.editPreference("", "原偏好")
        val count = db.rows("PRAGMA page_count") { it.getLong(0) }.single()
        db.exec("PRAGMA max_page_count=$count")
        val failed = runCatching {
            db.transaction {
                db.exec("DELETE FROM prefs")
                db.exec("INSERT INTO prefs(text) VALUES(hex(zeroblob(1048576)))")
            }
        }
        assertTrue(failed.isFailure)
        db.close()
        db = Library(ctx, name)
        assertEquals(listOf("原偏好"), db.preferences())
        assertEquals("ok", db.rows("PRAGMA quick_check") { it.getText(0) }.single())
    }

    private fun startCleanup(scope: String): EraseJournal {
        val tickets = EraseTickets(db)
        val token = tickets.preview(scope).getString("token")
        return EraseJournal(db).also { it.begin(tickets, scope, token, 9) }
    }

    @Test
    fun interruptedCleanupContinuesAtFirstIncompleteStepAfterRestart() {
        db.editPreference("", "先说重点")
        val note = db.addDocument("keep", "周会", "note", listOf("验票"))
        val journal = startCleanup("profile")
        val called = mutableListOf<EraseJournal.Step>()
        assertTrue(
            runCatching {
                    journal.finish {
                        assertEquals(9L, it.epoch)
                        called.add(it.step)
                        if (it.step == EraseJournal.Step.AVATAR) error("simulated interruption")
                    }
                }
                .isFailure
        )
        val revision = db.rows("SELECT revision FROM personal_profile") { it.getLong(0) }.single()
        db.close()
        db = Library(ctx, name)
        val recovery = EraseJournal(db)
        assertEquals(EraseJournal.Step.AVATAR, recovery.pending()?.step)
        recovery.finish { called.add(it.step) }
        recovery.finish { fail("completed job was replayed") }
        assertEquals(listOf("CONSENT", "VOICE", "AVATAR", "AVATAR"), called.map { it.name })
        assertEquals(
            revision,
            db.rows("SELECT revision FROM personal_profile") { it.getLong(0) }.single(),
        )
        assertNull(recovery.pending())
        assertTrue(db.preferences().isEmpty())
        assertNotNull(db.document(note))
    }

    @Test
    fun databaseFailureKeepsWorkPendingAndDoesNotDeleteSettings() {
        db.editPreference("", "先给结论")
        db.exec(
            "CREATE TRIGGER fail_reset BEFORE UPDATE ON personal_profile BEGIN SELECT RAISE(ABORT,'fixture'); END"
        )
        val journal = startCleanup("profile")
        assertTrue(runCatching { journal.finish {} }.isFailure)
        assertEquals(listOf("先给结论"), db.preferences())
        db.close()
        db = Library(ctx, name)
        val resumed = EraseJournal(db)
        assertEquals(EraseJournal.Step.PROFILE, resumed.pending()?.step)
        db.exec("DROP TRIGGER fail_reset")
        resumed.finish { assertEquals(EraseJournal.Step.AVATAR, it.step) }
        assertNull(resumed.pending())
        assertTrue(db.preferences().isEmpty())
    }

    @Test
    fun fullResetOnlyRequestsOsWipeAfterExplicitTicketAndCredentialRemoval() {
        // The OS wipe is deliberately a fake. Credential storage uses a random test-only alias.
        val credentials = Credentials(ctx, name)
        credentials.save("synthetic-value")
        try {
            val tickets = EraseTickets(db)
            val bad = EraseJournal(db)
            val token = tickets.preview("profile").getString("token")
            assertTrue(runCatching { bad.begin(tickets, "all", token, 9) }.isFailure)
            assertNull(bad.pending())
            val journal = startCleanup("all")
            var wiped = 0
            journal.finish {
                if (it.step == EraseJournal.Step.CREDENTIALS) credentials.erase()
                if (it.step == EraseJournal.Step.APP_DATA) {
                    assertFalse(credentials.configured())
                    assertFalse(
                        java.security.KeyStore.getInstance("AndroidKeyStore")
                            .apply { load(null) }
                            .containsAlias("tingcue.deepseek.$name")
                    )
                    wiped++
                }
            }
            assertEquals(1, wiped)
            assertEquals(EraseJournal.Step.APP_DATA, journal.pending()?.step)
        } finally {
            credentials.erase()
            ctx.deleteSharedPreferences(name)
        }
    }

    @Test
    fun upgradeAbortedAfterSchemaWritesRollsBackAndRetriesWithoutDataLoss() {
        val legacy = ctx.getDatabasePath("$name-legacy")
        val driver = androidx.sqlite.driver.bundled.BundledSQLiteDriver()
        try {
            driver.open(legacy.path).use { c ->
                fun run(q: String) {
                    c.prepare(q).use { it.step() }
                }
                run(
                    "CREATE TABLE docs(id TEXT PRIMARY KEY,title TEXT NOT NULL,kind TEXT NOT NULL,body TEXT NOT NULL,created INTEGER NOT NULL)"
                )
                run("INSERT INTO docs VALUES('old','周会','note','保留记录',123)")
                run("CREATE TABLE prefs(text TEXT PRIMARY KEY)")
                run("INSERT INTO prefs VALUES('先给结论')")
                run("CREATE TABLE meetings(id TEXT PRIMARY KEY,topic TEXT,lang TEXT,state TEXT)")
                run("INSERT INTO meetings VALUES('old','周会','zh','archived')")
                run(
                    "CREATE TRIGGER fail_migration BEFORE UPDATE ON meetings BEGIN SELECT RAISE(ABORT,'fixture'); END"
                )
                run("INSERT INTO meetings VALUES('interrupted','','zh','active')")
            }
            val failure = runCatching { Library(ctx, legacy.name).close() }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("fixture"))
            driver.open(legacy.path).use { c ->
                fun scalar(q: String) =
                    c.prepare(q).use {
                        assertTrue(it.step())
                        it.getText(0)
                    }
                assertEquals(
                    "0",
                    scalar("SELECT count(*) FROM sqlite_master WHERE name='erase_job'"),
                )
                assertEquals(
                    "0",
                    scalar("SELECT count(*) FROM pragma_table_info('docs') WHERE name='project'"),
                )
                assertEquals("保留记录", scalar("SELECT body FROM docs WHERE id='old'"))
                assertEquals("active", scalar("SELECT state FROM meetings WHERE id='interrupted'"))
                c.prepare("DROP TRIGGER fail_migration").use { it.step() }
            }
            repeat(2) {
                val upgraded = Library(ctx, legacy.name)
                try {
                    assertEquals(123L, upgraded.document("old")!!.getLong("updated"))
                    assertEquals(listOf("先给结论"), upgraded.preferences())
                    assertEquals(
                        "pending",
                        upgraded
                            .rows("SELECT state FROM meetings WHERE id='interrupted'") {
                                it.getText(0)
                            }
                            .single(),
                    )
                    assertEquals(
                        "ok",
                        upgraded.rows("PRAGMA quick_check") { it.getText(0) }.single(),
                    )
                    assertNull(upgraded.nextStyle(0))
                } finally {
                    upgraded.close()
                }
            }
        } finally {
            ctx.deleteDatabase(legacy.name)
        }
    }

    @Test
    fun interruptedVoiceHistoryRemovalResumesWithoutDeletingManualRulesOrConfirmedTasks() {
        val prefix = "test.owner.$name."
        val vault = OwnerVault(db, prefix)
        val id = db.start("QA", "zh", scene = "briefing", styleConsent = 9)
        db.roomLine(id, "我周五补排期", identity = Identity.SELF)
        db.roomLine(id, "我明天整理报告", identity = Identity.SELF)
        db.roomLine(id, "我习惯先给结论", identity = Identity.SELF)
        db.roomLine(id, "旁听")
        db.finish(id)
        db.saveArchive(db.pending().single(), "QA", "QA")
        db.changeTask(db.tasks().getJSONObject(0).put("status", "open"))
        db.editPreference("", "手填")
        assertTrue(
            processStyle(db, 9, id, { true }, { true }) { _, _, send ->
                check(send())
                "先给结论"
            }
        )
        vault.write("QA", floatArrayOf(0.6f, 0.8f))
        try {
            val tickets = EraseTickets(db)
            val preview = tickets.preview("voiceHistory")
            assertEquals(3, preview.getInt("labels"))
            assertEquals(1, preview.getInt("candidates"))
            assertEquals(1, preview.getInt("drafts"))
            assertEquals(0, preview.getInt("learned"))
            val journal = EraseJournal(db)
            db.exec(
                "CREATE TRIGGER fail_history BEFORE DELETE ON turn_attribution BEGIN SELECT RAISE(ABORT,'test'); END"
            )
            journal.begin(tickets, "voiceHistory", preview.getString("token"), 9)
            val failure = runCatching {
                journal.finish {
                    assertEquals(EraseJournal.Step.VOICE, it.step)
                    vault.delete()
                }
            }
            assertTrue(failure.isFailure)
            assertEquals(EraseJournal.Step.SPEAKER_HISTORY, journal.pending()?.step)
            assertNull(vault.read("QA"))
            assertFalse(
                java.security.KeyStore.getInstance("AndroidKeyStore")
                    .apply { load(null) }
                    .aliases()
                    .toList()
                    .any { it.startsWith(prefix) }
            )
            assertEquals(2, db.tasks().length())
            assertEquals(1, db.candidates(9).length())
            db.close()
            db = Library(ctx, name)
            val resumed = EraseJournal(db)
            assertEquals("voiceHistory", resumed.pending()?.scope)
            db.exec("DROP TRIGGER fail_history")
            repeat(2) { resumed.finish { fail("repeated an unrelated cleanup") } }
            assertNull(resumed.pending())
            assertEquals(1, db.tasks().length())
            assertEquals("open", db.tasks().getJSONObject(0).getString("status"))
            assertEquals(listOf("手填"), db.preferences())
            assertEquals(0, db.candidates(9).length())
            assertEquals(0, db.history(Long.MAX_VALUE, 9).length())
            assertTrue(db.rows("SELECT n FROM turn_attribution") { true }.isEmpty())
            assertNotNull(db.document(id))
            assertEquals(4, db.speakers(id).length())
        } finally {
            OwnerVault(db, prefix).delete()
        }
    }

    @Test
    fun cleanupCountsMatchActualTargetsIncludingUnindexedInterruptedAudio() {
        val id = db.start("QA", "zh")
        db.roomLine(id, "测试", identity = Identity.SELF)
        db.beginRecording(id)
        val tickets = EraseTickets(db)
        val dir = db.audioDir(id)
        try {
            dir.mkdirs()
            dir.resolve("0-100.rms").writeBytes(ByteArray(4))
            for (scope in listOf("all", "recordings")) assertEquals(
                "BUSY",
                runCatching { tickets.preview(scope) }.exceptionOrNull()?.message,
            )
            db.recordingStatus(id, "interrupted")
            db.finish(id)
            db.saveArchive(db.pending().single(), "QA", "QA")
            db.addDocument("qa-note", "QA", "note", listOf("QA"))
            db.exec("INSERT INTO style_candidates(doc,suggestion) VALUES(?,?)", id, "QA")
            val impact = tickets.preview("all")
            for (field in listOf("documents", "meetings", "recordings", "candidates")) assertEquals(
                field,
                1,
                impact.getInt(field),
            )
            assertEquals(0, impact.getInt("memories"))
            val store = PersonalStore(ctx, db)
            assertEquals(1, store.storage().getInt("audioCount"))
            startCleanup("recordings").finish { fail("wrong scope") }
            assertFalse(dir.exists())
            assertEquals(0, store.storage().getInt("audioCount"))
            assertEquals(0, tickets.preview("all").getInt("recordings"))
            assertNotNull(db.document(id))
        } finally {
            dir.deleteRecursively()
        }
    }
}
