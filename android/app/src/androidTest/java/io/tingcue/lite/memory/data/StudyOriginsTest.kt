// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

internal class StudyOriginsTest : ApprovalFixture() {
    private lateinit var project: String

    @Before
    fun setupOrigins() {
        options()
        val pin = anchor
        project =
            db.transaction {
                db.migrateMemoryData()
                val p = db.newMemoryProject("QA")
                db.bindMemorySource(pin, p, listOf("QA"))
                p
            }
    }

    private fun capture(
        parent: String? = null,
        offset: Long = 0,
        body: String = "谁负责回滚？",
        pin: String = anchor,
        grant: Boolean = true,
        crashBeforeBind: Boolean = false,
        withAudio: Boolean = false,
    ): DeliverySample {
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, pin, "discussion", null, "")
        db.transaction { db.beginStudyCapture(doc, pin, parent) }
        val first = db.roomLine(doc, "周五上线。", offset..offset + 15999)
        val last = db.roomLine(doc, body, offset + 16000..offset + 31999, Identity.SELF)
        if (withAudio) {
            db.beginRecording(doc)
            val pcm = ShortArray(32000) { if (it % 64 < 32) 2048 else -2048 }
            db.segment(
                doc,
                RecordingWriter.publish(db.audioDir(doc).apply { mkdirs() }, 0, pcm, pcm.size),
            )
            db.recordingStatus(doc, "ready")
        }
        db.checkpoint(doc, offset + 32000)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        if (crashBeforeBind) {
            restart()
            db.transaction { db.migrateMemoryData() }
        }
        db.transaction { db.bindStudyArchive(doc, listOf("QA")) }
        correct(doc, first, "OTHER")
        correct(doc, last, "SELF")
        val sample = db.deliverySample(doc, last, 2)!!
        if (grant)
            db.transaction {
                db.grantStudyTurn(doc, first, 2, Identity.OTHER)
                db.grantStudyTurn(doc, last, 2, Identity.SELF)
            }
        return sample
    }

    private fun resolve(
        s: DeliverySample,
        pin: String = anchor,
        role: String = db.learningRole(""),
        epoch: Long = db.learningOptions().epoch,
    ) = db.resolveStudyOrigin(s, pin, role, epoch)

    @Test
    fun nativeArchiveReimportResegmentationAndRestart() {
        val first = capture()
        val duplicate = capture(first.doc)
        val split = capture(first.doc, 8000, "谁来确认回滚条件？")
        val independent = capture(body = "回滚方案要怎么做？")
        val samples = listOf(first, duplicate, split, independent)
        val original = samples.map { resolve(it)!! }
        for ((i, s) in samples.withIndex()) {
            val (other, self) = original[i]
            assertEquals(other.rootId, self.rootId)
            assertEquals(s.doc, self.docId)
            assertEquals(s.version, other.sourceVersion)
            assertEquals(MemoryVersion(s.before.toString(), s.beforeRevision), other.turn)
            assertEquals(MemoryVersion(s.turn.toString(), s.revision), self.turn)
            assertNull(other.audio)
            Log.i(
                "MemoryA",
                "origin $i root=${other.rootId} before=${other.turn} self=${self.turn} count=${original.take(i+1).distinctBy{it.first.rootId}.size}",
            )
        }
        assertEquals(1, original.take(3).distinctBy { it.first.rootId }.size)
        assertNotEquals(original.first().first.rootId, original.last().first.rootId)
        restart()
        db.transaction { db.migrateMemoryData() }
        assertEquals(original, samples.map { resolve(it) })
        db.transaction { db.blockMemorySource(project, first.doc, true) }
        samples.take(3).forEach { assertNull(resolve(it)) }
        assertEquals(original.last(), resolve(independent))
    }

    @Test
    fun exactTurnsAndRevocation() {
        val s = capture(grant = false)
        assertNull(resolve(s))
        db.transaction { db.grantStudyTurn(s.doc, s.before, 2, Identity.OTHER) }
        assertNull(resolve(s))
        db.transaction { db.grantStudyTurn(s.doc, s.turn, 2, Identity.SELF) }
        assertNotNull(resolve(s))
        for (fake in
            listOf(
                s.copy(version = s.version + 1),
                s.copy(beforeRevision = 1),
                s.copy(revision = 1),
                s.copy(signal = "伪造"),
                s.copy(response = "伪造"),
                s.copy(before = s.turn),
            )) assertNull(resolve(fake))
        assertNull(resolve(s, role = "different"))
        assertNull(resolve(s, epoch = 0))
        val old = db.memoryEpoch(project)
        db.transaction { db.revokeStudyTurn(s.doc, s.before) }
        assertTrue(db.memoryEpoch(project) > old)
        assertNull(resolve(s))
        restart()
        assertNull(resolve(s))
    }

    @Test
    fun recoveryBetweenArchiveAndBindingDoesNotInventANewOrigin() {
        val first = capture()
        val split = capture(first.doc, 3000, "谁来确认回滚条件？", crashBeforeBind = true)
        assertEquals(resolve(first)!!.first.rootId, resolve(split)!!.first.rootId)
        assertEquals(1, db.independentRoots(project))
    }

    @Test
    fun exportedNotesAndReimportsStayOnTheSameRoot() {
        val first = capture()
        val copy = capture(first.doc)
        for (s in listOf(first, copy)) {
            val key = "meeting:" + s.doc
            val doc =
                db.addDocument(
                    UUID.randomUUID().toString(),
                    "Note",
                    "note",
                    listOf("summary"),
                    "QA",
                )
            val mapped =
                db.transaction { db.bindMemorySource(doc, project, listOf("summary"), key) }
            assertEquals(resolve(s)!!.first.rootId, mapped.rootId)
        }
        assertEquals(1, db.independentRoots(project))
    }

    @Test
    fun sameNameAndNonEnrollmentNeverExpandScope() {
        val a = capture()
        val second = makeAnchor()
        val secondProject =
            db.transaction {
                val id = db.newMemoryProject("QA")
                db.bindMemorySource(second, id, listOf("QA"))
                id
            }
        val b = capture(pin = second)
        assertNotNull(resolve(b, second))
        assertNull(resolve(a, second))
        assertNull(resolve(b, anchor))
        assertTrue(runCatching { capture(parent = a.doc, pin = second) }.isFailure)
        assertTrue(runCatching { capture(parent = "not-a-capture") }.isFailure)
        // The common record() fixture now signs both turns. Instead, archive an enrolled
        // meeting without native capture registration and try to backfill it afterward.
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, anchor, "discussion", null, "")
        val before = db.roomLine(doc, "周五上线。", 0L..15999L)
        val own = db.roomLine(doc, "谁负责回滚？", 16000L..31999L, Identity.SELF)
        db.checkpoint(doc, 32000L)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        correct(doc, before, "OTHER")
        correct(doc, own, "SELF")
        assertTrue(db.rows("SELECT 1 FROM hermes_session WHERE doc=?", doc) { true }.single())
        assertTrue(db.rows("SELECT 1 FROM mc_study_capture WHERE doc=?", doc) { true }.isEmpty())
        val missing = db.deliverySample(doc, own, 2)!!
        assertNull(resolve(missing))
        assertTrue(
            runCatching { db.transaction { db.beginStudyCapture(missing.doc, anchor) } }.isFailure
        )
        db.transaction { db.bindMemorySource(a.doc, secondProject, listOf("QA")) }
        assertNull(resolve(a))
        assertNotNull(resolve(b, second))
    }

    @Test
    fun fourLinksCheckedIndependentlyAndAuthorizationRollback() {
        for (index in 0..3) {
            val sessions = listOf(capture(), capture(body = "回滚方案要怎么做？"))
            val s = sessions[index / 2]
            val row = if (index % 2 == 0) s.before else s.turn
            val before = db.memoryEpoch(project)
            assertTrue(
                runCatching {
                        db.transaction {
                            db.revokeStudyTurn(s.doc, row)
                            assertNull(resolve(s))
                            error("abort")
                        }
                    }
                    .isFailure
            )
            assertEquals(before, db.memoryEpoch(project))
            assertTrue(sessions.all { resolve(it) != null })
            db.transaction { db.revokeStudyTurn(s.doc, row) }
            assertNull(resolve(s))
            assertNotNull(resolve(sessions[1 - index / 2]))
            Log.i("MemoryA", "turn revoked index=$index denied=1 other_session=valid")
        }
    }

    @Test
    fun staleSpeakerIntervalAndInterruptRemainInvalid() {
        val speaker = capture()
        correct(speaker.doc, speaker.turn, "SELF", 2)
        assertNull(resolve(speaker))
        val changed = db.deliverySample(speaker.doc, speaker.turn, 3)!!
        assertNull(resolve(changed))
        db.transaction { db.grantStudyTurn(changed.doc, changed.turn, 3, Identity.SELF) }
        assertNotNull(resolve(changed))
        val interval = capture()
        db.exec("UPDATE turns SET end_sample=end_sample+1 WHERE n=?", interval.before.toString())
        db.exec("UPDATE turns SET end_sample=end_sample-1 WHERE n=?", interval.before.toString())
        assertNull(resolve(interval))
        val gap = capture()
        db.exec("UPDATE meeting_usage SET interrupted=1 WHERE meeting=?", gap.doc)
        db.exec("UPDATE meeting_usage SET interrupted=0 WHERE meeting=?", gap.doc)
        restart()
        assertNull(resolve(gap))
        assertNull(resolve(interval))
        assertNotNull(resolve(changed))
        options(false, false, false)
        options()
        assertNull(resolve(changed))
    }

    @Test
    fun archiveAndAnchorVersionsAndLearningJobReplay() {
        val s = capture()
        val args = obj("meeting" to s.doc, "n" to s.turn, "revision" to s.revision)
        assertNotNull(resolve(s))
        assertTrue(approve(args, false))
        val jobs = jobs()
        assertEquals(1, jobs.size)
        restart()
        assertNotNull(resolve(s))
        assertFalse(approve(args, false))
        assertEquals(jobs, jobs())
        Log.i("MemoryA", "native local jobs after restart and approved-task replay=${jobs.size}")
        val other = capture()
        db.exec("UPDATE docs SET updated=updated+1 WHERE id=?", other.doc)
        assertNull(resolve(other))
        assertNotNull(resolve(s))
        db.exec("UPDATE docs SET updated=updated+1 WHERE id=?", anchor)
        assertNull(resolve(s))
        assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
    }

    @Test
    fun losingOriginalInvalidatesCopiesButNotAnotherProject() {
        val second = makeAnchor()
        db.transaction { db.bindMemorySource(second, db.newMemoryProject("QA"), listOf("QA")) }
        val safe = capture(pin = second)
        for (change in
            listOf("session", "turn", "revision", "delete", "role", "disable", "correct", "gap")) {
            val first = capture()
            val copy = capture(first.doc, 1000)
            val other = capture()
            assertNotNull(resolve(copy))
            when (change) {
                "session" -> db.exec("DELETE FROM hermes_session WHERE doc=?", first.doc)
                "turn" -> db.transaction { db.revokeStudyTurn(first.doc, first.turn) }
                "revision" -> correct(first.doc, first.before, "OTHER", 2)
                "delete" -> db.delete(first.doc)
                "role" -> db.exec("UPDATE docs SET project='different' WHERE id=?", first.doc)
                "disable" -> db.transaction { db.blockMemorySource(project, first.doc, false) }
                "correct" -> db.revise(first.doc, first.version, "QA", true, "edited")
                "gap" -> {
                    db.exec("INSERT INTO recordings VALUES(?,'ready')", first.doc)
                    db.exec("INSERT INTO recording_gaps VALUES(?,1,'test')", first.doc)
                    db.exec("DELETE FROM recording_gaps WHERE meeting=?", first.doc)
                }
            }
            restart()
            assertNull(change, resolve(first))
            assertNull(change, resolve(copy))
            assertNotNull(change, resolve(other))
            assertNotNull(change, resolve(safe, second))
            assertTrue(change, runCatching { capture(first.doc) }.isFailure)
            assertTrue(change, runCatching { capture(copy.doc) }.isFailure)
            assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
            Log.i(
                "MemoryA",
                "original invalidation=$change denied=2 reimportDenied=2 independent=2",
            )
        }
    }

    @Test
    fun revokeBeforeDerivedArchiveAndPermissionExpiry() {
        val first = capture()
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, anchor, "discussion", null, "")
        db.transaction { db.beginStudyCapture(doc, anchor, first.doc) }
        db.roomLine(doc, "周五上线。", 0L..15999L)
        db.roomLine(doc, "谁负责回滚？", 16000L..31999L, Identity.SELF)
        db.checkpoint(doc, 32000)
        db.exec("DELETE FROM hermes_session WHERE doc=?", first.doc)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        assertTrue(
            runCatching { db.transaction { db.bindStudyArchive(doc, listOf("QA")) } }.isFailure
        )
        val next = capture()
        val copy = capture(next.doc)
        val epoch = db.learningOptions().epoch
        options(false, false, false)
        options()
        restart()
        for (s in listOf(next, copy)) {
            assertNull(resolve(s, epoch = epoch))
            assertNull(resolve(s))
            assertTrue(runCatching { capture(s.doc) }.isFailure)
        }
        assertNotNull(resolve(capture()))
    }

    /** Optional runner stage pauses after durable writes for an external emulator force-stop. */
    @Test
    fun committedStudyAndRevokedCopySurviveProcessLoss() {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("studyCrashStage")
        val token = args.getString("studyCrashToken")?.let(UUID::fromString) ?: UUID.randomUUID()
        val marker = File(app.cacheDir, "study-$token.ready")
        if (stage != "resume") {
            val s = capture()
            val copy = capture(s.doc, 8000, "回滚方案要怎么做？")
            val root = resolve(s)!!.first.rootId
            assertEquals(root, resolve(copy)!!.first.rootId)
            val command = obj("meeting" to s.doc, "n" to s.turn, "revision" to s.revision)
            assertTrue(approve(command, false))
            db.transaction { db.revokeStudyTurn(copy.doc, copy.before) }
            assertNull(resolve(copy))
            assertNotNull(resolve(s))
            val saved =
                obj(
                    "db" to name,
                    "root" to root,
                    "anchor" to anchor,
                    "job" to jobs().single(),
                    "command" to command,
                    "copy" to copy.doc,
                    "turn" to copy.turn,
                )
            Log.i("MemoryA", "study $token committed jobs=1 root=$root copy=revoked")
            val tmp = File(app.cacheDir, "study-$token.tmp")
            tmp.writeText(saved.toString())
            check(tmp.renameTo(marker))
            if (stage == "pause") {
                CountDownLatch(1).await(60, TimeUnit.SECONDS)
                error("process was not stopped")
            }
            restart()
        }
        val saved = JSONObject(marker.readText())
        val fixture = saved.getString("db")
        val uid = UUID.fromString(fixture.removePrefix("delivery-").removeSuffix(".db"))
        check(fixture == "delivery-$uid.db" && app.getDatabasePath(fixture).isFile)
        val recovered = if (stage == "resume") Library(app, fixture) else db
        try {
            recovered.transaction { recovered.migrateMemoryData() }
            val command = saved.getJSONObject("command")
            val s =
                recovered.deliverySample(command.getString("meeting"), command.getLong("n"), 2)!!
            val copy = recovered.deliverySample(saved.getString("copy"), saved.getLong("turn"), 2)!!
            fun read(sample: DeliverySample) =
                recovered.resolveStudyOrigin(
                    sample,
                    saved.getString("anchor"),
                    recovered.learningRole(""),
                    recovered.learningOptions().epoch,
                )
            assertEquals(saved.getString("root"), read(s)!!.first.rootId)
            assertNull(read(copy))
            assertFalse(recovered.queueStudy(command))
            assertEquals(
                listOf(saved.getString("job")),
                recovered.rows("SELECT id FROM learning_job WHERE extractor=2") { it.getText(0) },
            )
            assertEquals(
                1L,
                recovered
                    .rows(
                        "SELECT count(DISTINCT fingerprint) FROM learning_job WHERE extractor=2"
                    ) {
                        it.getLong(0)
                    }
                    .single(),
            )
            Log.i(
                "MemoryA",
                "study $token replay jobs=1 fingerprints=1 root=${read(s)!!.first.rootId} copy=revoked",
            )
        } finally {
            if (stage == "resume") {
                recovered.close()
                app.deleteDatabase(fixture)
            }
            marker.delete()
        }
    }

    private fun DeliverySample.input() = obj("meeting" to doc, "n" to turn, "revision" to revision)

    // Supply local test content to the existing approval path. No model or learning port.
    private fun proposalFor(a: DeliverySample, b: DeliverySample): SkillDraft {
        observe(a.input())
        observe(b.input(), 0)
        return draft()
    }

    private fun approved(
        s: DeliverySample,
        method: MemoryVersion,
        epoch: Long,
        role: String = db.learningRole(""),
        pin: String = anchor,
    ) = db.resolveApprovedOrigin(s, pin, role, epoch, method)

    @Test
    fun approvedUseIsIndependentOfEnrollmentAndCannotRecoverRawSessions() {
        options(use = true)
        val a = capture()
        val b = capture(body = "谁来确认回滚条件？")
        val unrelated = capture(body = "回滚方案要怎么做？")
        val original = listOf(resolve(a)!!, resolve(b)!!)
        val d = proposalFor(a, b)
        val old = db.learningOptions().epoch
        assertNull(approved(a, MemoryVersion(d.id, 1), old))
        val card = confirm(d)
        val method = MemoryVersion(card.id, card.revision)
        assertEquals(original[0], approved(a, method, old))
        assertNull(approved(unrelated, method, old))
        options(keep = false, reflect = false, use = true)
        restart()
        val now = db.learningOptions()
        assertFalse(now.keep)
        assertTrue(now.use)
        assertNotEquals(old, now.epoch)
        assertEquals(listOf("skill"), db.projectedObjects(card.realm, now).map { it.kind })
        for ((i, s) in listOf(a, b).withIndex()) {
            assertEquals(original[i], approved(s, method, old))
            assertNull(resolve(s, epoch = old))
            assertNull(resolve(s))
            assertNull(approved(s, method, now.epoch))
            assertNull(approved(s, method.copy(revision = method.revision + 1), old))
            assertNull(approved(s, method.copy(id = "other"), old))
            assertNull(approved(s.copy(response = "forged"), method, old))
            assertNull(approved(s, method, old, role = "wrong"))
            assertNull(approved(s, method, old, pin = unrelated.doc))
            assertTrue(runCatching { db.studyPreview(s.input()) }.isFailure)
            assertTrue(
                runCatching {
                        db.transaction { db.grantStudyTurn(s.doc, s.turn, 2, Identity.SELF) }
                    }
                    .isFailure
            )
        }
        Log.i(
            "MemoryA",
            "approved method retained 2/2 epoch=$old current=${now.epoch} keep=0 use=1 session=0",
        )
        options(false, false, false)
        assertNull(approved(a, method, old))
        options(false, false, true)
        assertEquals(original[1], approved(b, method, old))
        db.transaction { db.revokeStudyTurn(b.doc, b.before) }
        assertNull(approved(a, method, old))
        assertNull(approved(b, method, old))
        restart()
        assertNull(approved(a, method, old))
    }

    @Test
    fun approvedMethodRejectsStalePausedOrContaminatedPeer() {
        options(use = true)
        val a = capture()
        val b = capture(body = "谁来确认回滚条件？")
        val card = confirm(proposalFor(a, b))
        val epoch = db.learningOptions().epoch
        val v1 = MemoryVersion(card.id, card.revision)
        assertNotNull(approved(a, v1, epoch))
        db.reviewSkill(action(card.id, card.revision, "pause"))
        assertNull(approved(a, v1, epoch))
        assertNull(approved(a, MemoryVersion(card.id, 2), epoch))
        db.reviewSkill(action(card.id, 2, "resume"))
        val v3 = MemoryVersion(card.id, 3)
        assertNotNull(approved(a, v3, epoch))
        options(false, false, true)
        assertNotNull(approved(b, v3, epoch))
        db.exec("UPDATE meeting_usage SET interrupted=1 WHERE meeting=?", a.doc)
        assertNull(approved(b, v3, epoch))
    }

    @Test
    fun sameRootNeverQualifiesEvenWithLegacyApproval() {
        options(use = true)
        val a = capture()
        val copy = capture(a.doc, 8000, "回滚方案要怎么做？")
        observe(a.input())
        assertEquals(resolve(a)!!.first.rootId, resolve(copy)!!.first.rootId)
        assertFalse(approve(copy.input()))
        assertEquals(1, jobs().size)
        assertTrue(db.rows("SELECT 1 FROM skill_draft") { true }.isEmpty())

        val b = capture(body = "谁来确认回滚条件？")
        observe(b.input(), 0)
        val card = confirm(draft())
        val method = MemoryVersion(card.id, card.revision)
        val epoch = db.learningOptions().epoch
        val root = approved(a, method, epoch)!!.first.rootId
        assertNotEquals(root, approved(b, method, epoch)!!.first.rootId)

        // Simulate discovering that the second approved archive was a split of the first.
        // Both individual pairs must still resolve. Only independence has been lost.
        db.transaction {
            db.exec(
                """UPDATE mc_study_capture SET (original,seed,event,zone)=
                (SELECT original,seed,event,zone FROM mc_study_capture WHERE doc=?) WHERE doc=?""",
                a.doc, b.doc,
            )
            db.exec("UPDATE mc_source SET root=? WHERE doc=?", root, b.doc)
        }
        assertEquals(root, resolve(a)!!.first.rootId)
        assertEquals(root, resolve(b)!!.first.rootId)
        assertNull(approved(a, method, epoch))
        options(false, false, true)
        assertNull(approved(a, method, epoch))
        assertNull(approved(b, method, epoch))
    }

    @Test
    fun deletingOnlyAudioAndReenablingLearningDoNotChangeApprovedSources() {
        options(use = true)
        val a = capture(withAudio = true)
        val b = capture(body = "谁来确认回滚条件？")
        val epoch = db.learningOptions().epoch
        val card = confirm(proposalFor(a, b))
        val method = MemoryVersion(card.id, card.revision)
        val pair = approved(a, method, epoch)!!
        val file = db.parts(a.doc).single().file
        assertTrue(file.length() > 0)
        db.deleteAudio(a.doc)
        assertFalse(file.exists())
        restart()
        assertEquals(pair, approved(a, method, epoch))
        options(false, false, true)
        restart()
        assertEquals(pair, approved(a, method, epoch))
        assertNull(resolve(a, epoch = epoch))
        options(true, true, true)
        restart()
        assertNull(resolve(a, epoch = epoch))
        assertNull(resolve(a))
        assertTrue(runCatching { db.studyPreview(a.input()) }.isFailure)
        assertEquals(pair, approved(a, method, epoch))
        assertEquals(
            listOf("skill"),
            db.projectedObjects(card.realm, db.learningOptions()).map { it.kind },
        )
        val newer = capture()
        assertNotNull(resolve(newer))
        assertNull(approved(newer, method, epoch))
        db.delete(b.doc)
        assertNull(approved(a, method, epoch))
        Log.i(
            "MemoryA",
            "audio removed, old LEARN denied, new LEARN allowed, approved only until peer deletion",
        )
    }

    @Test
    fun damagedOrExpiredEvidenceDoesNotAuthorizeTheOtherMeeting() {
        options(use = true)
        val a = capture()
        val b = capture(body = "谁来确认回滚条件？")
        val epoch = db.learningOptions().epoch
        val card = confirm(proposalFor(a, b))
        val method = MemoryVersion(card.id, card.revision)
        options(false, false, true)
        val pair = approved(a, method, epoch)!!
        val faults =
            mapOf<String, () -> Unit>(
                "expires" to { db.exec("UPDATE experience SET expires=1 WHERE id=?", card.id) },
                "scope" to { db.exec("UPDATE experience SET scene='speech' WHERE id=?", card.id) },
                "principal" to
                    {
                        db.exec("UPDATE mc_study_capture SET profile='other' WHERE doc=?", b.doc)
                    },
                "fingerprint" to
                    {
                        db.exec("UPDATE learning_job SET fingerprint='changed' WHERE doc=?", b.doc)
                    },
                "text" to
                    {
                        db.exec("UPDATE turns SET body='谁确定回滚计划？' WHERE n=?", b.turn.toString())
                    },
                "anchor" to { db.exec("UPDATE docs SET updated=updated+1 WHERE id=?", anchor) },
                "proof" to
                    {
                        db.exec(
                            "DELETE FROM experience_evidence WHERE job IN (SELECT id FROM learning_job WHERE doc=?)",
                            b.doc,
                        )
                    },
                "quality" to
                    {
                        db.exec(
                            "UPDATE turn_attribution SET quality='uncertain' WHERE n=?",
                            b.before.toString(),
                        )
                    },
                "revision" to
                    {
                        db.exec("UPDATE skill_revision SET digest='changed' WHERE item=?", card.id)
                    },
                "identity" to
                    {
                        db.exec(
                            "UPDATE turn_attribution SET identity='OTHER' WHERE n=?",
                            b.turn.toString(),
                        )
                    },
                "root" to { db.blockMemorySource(project, b.doc, true) },
                "pause" to
                    {
                        db.exec("INSERT OR REPLACE INTO personal_consent VALUES('paused',1,1)")
                    },
            )
        for ((label, damage) in faults) {
            val failure =
                runCatching {
                        db.transaction {
                            damage()
                            val before =
                                db.rows("SELECT total_changes()") { it.getLong(0) }.single()
                            assertNull(label, approved(a, method, epoch))
                            assertNull(label, approved(b, method, epoch))
                            assertEquals(
                                before,
                                db.rows("SELECT total_changes()") { it.getLong(0) }.single(),
                            )
                            error("rollback-$label")
                        }
                    }
                    .exceptionOrNull()
            assertEquals("rollback-$label", failure?.message)
            assertEquals(pair, approved(a, method, epoch))
            Log.i("MemoryA", "approved negative=$label denied=2 writes=0")
        }
    }

    @Test
    fun explicitCounterMakesBothApprovedProofsUnavailable() {
        options(use = true)
        val a = capture()
        val b = capture(body = "谁来确认回滚条件？")
        val epoch = db.learningOptions().epoch
        val card = confirm(proposalFor(a, b))
        val method = MemoryVersion(card.id, card.revision)
        assertNotNull(approved(a, method, epoch))
        val counter = capture(body = "我们不用确认回滚预案。")
        assertTrue(approve(counter.input(), false))
        val current = db.currentSkill(card.realm)!!
        assertEquals("conflict", current.status)
        assertNull(approved(a, method, epoch))
        assertNull(approved(b, MemoryVersion(current.id, current.revision), epoch))
    }
}
