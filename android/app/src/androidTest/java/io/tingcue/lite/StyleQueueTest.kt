// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class StyleQueueTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "qa-style-queue-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)
    private val statement = "我习惯汇报时先讲结论，再说原因"
    private val proposed = "先说结论，再解释原因"
    private var activeConsent: Long? = 7L
    private var idle = true
    private var calls = 0

    @After
    fun dispose() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun restart() {
        db.close()
        db = Library(ctx, name)
    }

    private fun receive(consent: Long? = activeConsent, text: String = statement): String {
        val id = db.start("周会", "zh", scene = "briefing", styleConsent = consent)
        db.roomLine(id, "验收定在周五。", identity = Identity.SELF)
        db.roomLine(id, text + "。", identity = Identity.SELF)
        db.line(id, "coach", "我喜欢先讲反例。")
        db.finish(id)
        return id
    }

    private fun archive(id: String): Long {
        val p = db.pending().single { it.id == id }
        return checkNotNull(db.saveArchive(p, "周会", "验收定在周五。"))
    }

    private fun runOne(id: String = "", beforeReturn: () -> Unit = {}): Boolean =
        processStyle(db, activeConsent ?: -1L, id, { it == activeConsent }, { idle }) {
            sample,
            lang,
            authorize ->
            check(authorize())
            calls++
            assertEquals(statement, sample)
            assertEquals("zh", lang)
            beforeReturn()
            proposed
        }

    @Test
    fun noRetroactiveOptInEvenIfArchiveWasOffline() {
        val legacy = receive(null)
        val revoked = receive(6L)
        val other = receive(7L, "我希望周五交付")
        restart()
        listOf(legacy, revoked, other).forEach { archive(it) }
        assertFalse(runOne())
        assertEquals(0, calls)
        assertEquals(0, db.candidates(7).length())
        assertEquals(3, db.search("验收", "", browse = true).map { it.id }.distinct().size)
    }

    @Test
    fun activeMeetingDefersWithExactSourceAndNoDuplicateAfterRestart() {
        val id = receive()
        archive(id)
        idle = false
        assertFalse(runOne())
        assertEquals(0, calls)
        restart()
        idle = true
        val job = requireNotNull(db.nextStyle(7))
        assertTrue(runOne())
        assertFalse(db.claimStyle(job))
        restart()
        assertFalse(runOne())
        assertEquals(1, calls)
        val c = db.candidates(7).getJSONObject(0)
        assertEquals(id, c.getString("id"))
        assertEquals(proposed, c.getString("text"))
        assertEquals(statement, c.getString("sample"))
        assertEquals("briefing", c.getString("scene"))
        assertEquals("zh", c.getString("lang"))
        assertTrue(db.preferencesFor("briefing", "zh").isEmpty())
        db.editPreference("", proposed, id, c.getString("scene"), c.getString("lang"), 7)
        restart()
        assertEquals(listOf(proposed), db.preferencesFor("briefing", "zh"))
        assertTrue(db.preferencesFor("discussion", "zh").isEmpty())
        assertTrue(db.preferencesFor("briefing", "en").isEmpty())
        db.editPreference(proposed, "")
        restart()
        assertTrue(db.preferences().isEmpty())
        assertFalse(runOne())
        assertEquals(0, db.candidates(7).length())
    }

    @Test
    fun disablingDuringExtractionCannotRestoreTheCandidateOnReenable() {
        val first = receive()
        val other = receive()
        archive(first)
        archive(other)
        assertTrue(
            runOne(first) {
                activeConsent = 8L
                db.clearCandidates(8)
            }
        )
        restart()
        assertFalse(runOne())
        assertNull(db.nextStyle(7))
        assertEquals(0, db.candidates(7).length())
        assertEquals(0, db.candidates(8).length())
        val fresh = receive()
        archive(fresh)
        db.clearCandidates(8)
        assertTrue(runOne())
        assertEquals(fresh, db.candidates(8).getJSONObject(0).getString("id"))
        assertEquals(2, calls)
    }

    @Test
    fun revisionDeletionAndDismissalCannotRequeueTheSameSource() {
        val id = receive()
        val version = archive(id)
        val job = requireNotNull(db.nextStyle(7))
        db.revise(id, version, "", true, "新的会议决定。")
        assertFalse(db.claimStyle(job))
        val deleted = receive()
        archive(deleted)
        db.delete(deleted)
        assertFalse(runOne())
        val editing = receive()
        val rev = archive(editing)
        assertTrue(runOne(editing) { db.revise(editing, rev, "", false, null) })
        assertEquals(0, db.candidates(7).length())
        val dismiss = receive()
        archive(dismiss)
        assertTrue(runOne())
        db.dismissCandidate(dismiss)
        restart()
        assertFalse(runOne())
        assertEquals(2, calls)
        assertEquals(0, db.candidates(7).length())
    }

    @Test
    fun failedExtractionIsNotRetriedAsAPaidRequestAfterRestart() {
        val id = receive()
        archive(id)
        assertTrue(runCatching { runOne(id) { error("test failure") } }.isFailure)
        restart()
        assertFalse(runOne())
        assertEquals(1, calls)
        assertEquals(0, db.candidates(7).length())
        assertTrue(db.readMeeting(id)!!.getString("text").contains("周五"))
    }

    @Test
    fun explicitStatementsOnlyAndNoAdjacentProjectFacts() {
        assertEquals(
            "I prefer a concise answer",
            styleExample("Budget approved. I prefer a concise answer. Launch Friday."),
        )
        assertNull(styleExample("他举例说，我习惯先讲结论。"))
        assertNull(styleExample("“我希望先说结论”是示例。"))
        assertNull(styleExample("I prefer a brief answer?"))
        assertNull(styleExample("我喜欢先说结论吗？"))
        val id = db.start("项目", "zh", scene = "speech", styleConsent = 7)
        db.roomLine(id, statement + "。", identity = Identity.SELF)
        db.roomLine(id, "举例说，" + statement + "。", identity = Identity.SELF)
        db.line(id, "coach", "我喜欢发言时先讲故事。")
        db.finish(id)
        archive(id)
        assertTrue(runOne())
        val c = db.candidates(7).getJSONObject(0)
        assertEquals("speech", c.getString("scene"))
        assertEquals(statement, c.getString("sample"))
    }

    @Test
    fun projectFilterPrecedesRankingAndDisabledSourcesStayOutOfLiveAnswers() {
        fun note(project: String, enabled: Boolean): String {
            val doc = db.addDocument(UUID.randomUUID().toString(), "会议", "note", listOf("周五验收。"))
            db.revise(doc, db.document(doc)!!.getLong("updated"), project, enabled, null)
            return doc
        }
        val a = note("东区", true)
        val b = note("东区", false)
        repeat(35) { note("西区", true) }
        assertEquals(setOf(a, b), db.search("验收", "东区", browse = true).map { it.id }.toSet())
        assertTrue(db.search("验收", "不存在", browse = true).isEmpty())
        assertEquals(listOf(a), db.search("验收", "东区").map { it.id })
        assertEquals(1, db.search("验收", "西区").size)
        db.delete(a)
        assertTrue(db.search("验收", "东区").isEmpty())
        assertEquals(b, db.search("验收", "东区", browse = true).single().id)
    }

    @Test
    fun historyContainsOnlyCurrentEvidenceAndNeverResurrectsDismissedText() {
        val id = receive()
        archive(id)
        assertEquals(1, db.learningSummary(7).getInt("queued"))
        assertTrue(runOne())
        assertEquals(1, db.learningSummary(7).getInt("style"))
        val entry = db.history(Long.MAX_VALUE, 7).getJSONObject(0)
        assertEquals(statement, entry.getString("sample"))
        assertEquals(proposed, entry.getString("text"))
        assertEquals("style", entry.getString("review"))
        assertEquals("briefing", entry.getString("scene"))
        assertFalse(db.history(Long.MAX_VALUE, 8).toString().contains(statement))
        db.dismissCandidate(id)
        restart()
        assertEquals(0, db.learningSummary(7).getInt("style"))
        assertFalse(db.history(Long.MAX_VALUE, 7).toString().contains(proposed))
        assertFalse(db.history(Long.MAX_VALUE, 7).toString().contains(statement))
    }

    @Test
    fun offlineChecksAreDurableBoundedAndNeverBlockOtherJobs() {
        val id = receive()
        archive(id)
        var clock = 1000L
        fun offline() =
            processStyle(db, 7, id, { true }, { true }, { false }, { clock }) { _, _, _ ->
                error("network")
            }
        assertTrue(offline())
        assertEquals(16000L, db.nextStyleRetry(7))
        restart()
        clock = 15999L
        assertFalse(offline())
        val second = receive()
        archive(second)
        assertTrue(runOne(second))
        clock++
        assertTrue(offline())
        assertEquals(76000L, db.nextStyleRetry(7))
        restart()
        clock = 76000L
        assertTrue(offline())
        restart()
        assertNull(db.nextStyleRetry(7))
        assertFalse(runOne(id))
        assertEquals(1, calls)
        assertEquals(
            listOf("retrying", "retrying", "offline"),
            db.readRows("SELECT action FROM learning_event WHERE source=? ORDER BY id", id) {
                it.getText(0)
            },
        )
    }

    @Test
    fun meetingDuringPythonInitDefersWithoutClaimAndConsentIsRecheckedAtSend() {
        val id = receive()
        archive(id)
        assertFalse(
            processStyle(db, 7, id, { it == activeConsent }, { idle }) { _, _, send ->
                idle = false
                assertFalse(send())
                // Meeting has ended by the time Python reports that it did not send.
                idle = true
                error("unavailable")
            }
        )
        idle = true
        restart()
        assertNotNull(db.nextStyle(7, id))
        assertFalse(
            processStyle(db, 7, id, { it == activeConsent }, { idle }) { _, _, send ->
                activeConsent = 8
                db.clearCandidates(8)
                assertFalse(send())
                error("unavailable")
            }
        )
        assertNull(db.nextStyle(7))
        val next = receive()
        archive(next)
        assertTrue(
            processStyle(db, 8, next, { true }, { true }) { _, _, send ->
                assertTrue(send())
                assertFalse(send())
                proposed
            }
        )
        assertEquals(1, db.candidates(8).length())
    }

    @Test
    fun offlineRightBeforeTransportRecoversOnceAndStaleAttemptCannotClaim() {
        val id = receive()
        archive(id)
        val first = checkNotNull(db.nextStyle(7, id))
        var online = true
        assertTrue(
            processStyle(db, 7, id, { true }, { true }, { online }, { 1L }) { _, _, send ->
                online = false
                assertFalse(send())
                error("unavailable")
            }
        )
        assertFalse(db.claimStyle(first))
        restart()
        assertTrue(runOne(id))
        assertNull(db.nextStyleRetry(7))
        assertFalse(runOne(id))
        assertEquals(1, calls)
    }

    @Test
    fun reinstatingSameSpeakerCannotSaveOldResponseOrClaimNewRevision() {
        val id = receive()
        archive(id)
        val old = checkNotNull(db.nextStyle(7, id))
        assertTrue(
            runOne(id) {
                fun correct(rev: Long, who: String) {
                    db.correctSpeaker(
                        obj(
                            "opId" to UUID.randomUUID().toString(),
                            "meeting" to id,
                            "n" to old.turn,
                            "expectedRevision" to rev,
                            "identity" to who,
                        )
                    )
                }
                correct(1, "OTHER")
                correct(2, "SELF")
                assertTrue(db.queueConfirmedTurn(id, old.turn, 3, 7))
                assertFalse(db.claimStyle(old))
            }
        )
        assertEquals(0, db.candidates(7).length())
        assertEquals(3L, db.nextStyle(7, id)?.revision)
        assertTrue(runOne(id))
        assertEquals(1, db.candidates(7).length())
    }

    @Test
    fun meetingAfterSendDiscardsResultAndLeavesOtherJobsForWhenIdle() {
        val id = receive()
        archive(id)
        val second = receive()
        archive(second)
        assertTrue(runOne(id) { idle = false })
        assertEquals(0, db.candidates(7).length())
        assertFalse(runOne())
        restart()
        idle = true
        assertFalse(runOne(id))
        assertTrue(runOne(second))
        assertEquals(2, calls)
        assertEquals(second, db.candidates(7).getJSONObject(0).getString("id"))
        assertEquals(1, db.candidates(7).length())
    }

    @Test
    fun meetingAfterSendSuppressesStaleErrorsWithoutAnotherAttempt() {
        val id = receive()
        archive(id)
        assertTrue(
            runOne(id) {
                idle = false
                error("late")
            }
        )
        restart()
        idle = true
        assertFalse(runOne())
        assertEquals(1, calls)
        assertEquals(0, db.history(Long.MAX_VALUE, 7).length())
    }

    @Test
    fun shortMeetingInvalidatesTheWholeIdleWindowEvenAfterStop() {
        val app = ctx.applicationContext as TingCue
        val id = receive()
        archive(id)
        val window = app.styleWindow()
        fun startAndStop() {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                app.startingMeeting = true
                app.startingMeeting = false
            }
        }
        assertFalse(
            processStyle(db, 7, id, { true }, window) { _, _, send ->
                startAndStop()
                assertFalse(send())
                error("aborted before transport")
            }
        )
        assertNotNull(db.nextStyle(7, id))
        assertTrue(
            processStyle(db, 7, id, { true }, app.styleWindow()) { _, _, send ->
                assertTrue(send())
                startAndStop()
                proposed
            }
        )
        assertTrue(app.styleWindow()())
        assertEquals(0, db.candidates(7).length())
        restart()
        assertNull(db.nextStyle(7, id))
    }

    private fun pauseAll(value: Boolean) {
        val local = PersonalStore(ctx, db, java.io.File(ctx.cacheDir, name))
        local.save(
            obj(
                "opId" to UUID.randomUUID().toString(),
                "expectedRevision" to local.get().getLong("revision"),
                "feature" to "paused",
                "enabled" to value,
            ),
            true,
        )
    }

    @Test
    fun meetingStartedOnPauseCannotLearnWhenOfflineArchiveResumes() {
        pauseAll(true)
        val meeting = receive()
        val decision = receive(text = "我做决定时先看交付风险")
        restart()
        pauseAll(false)
        archive(meeting)
        archive(decision)
        restart()
        assertNull(db.nextStyle(7, meeting))
        assertTrue(db.rows("SELECT 1 FROM decision_signal") { true }.isEmpty())
        assertNotNull(db.document(meeting))
        val next = receive()
        archive(next)
        assertTrue(runOne(next))
        assertEquals(1, calls)
    }

    @Test
    fun pauseDuringMeetingRetiresItsLearningAuthorizationEvenIfResumedBeforeEnd() {
        val before = receive()
        archive(before)
        val id = db.start("会议", "zh", scene = "briefing", styleConsent = 7L)
        pauseAll(true)
        db.roomLine(id, statement + "。", identity = Identity.SELF)
        pauseAll(false)
        db.finish(id)
        archive(id)
        restart()
        assertNull(db.nextStyle(7, id))
        assertNotNull(db.document(id))
        assertTrue(runOne(before))
        assertEquals(1, calls)
    }

    @Test
    fun delayedManualRequestCannotQueueDuringGlobalPause() {
        val id = receive(null)
        archive(id)
        val n =
            db.rows("SELECT n FROM turns WHERE meeting=? AND role='room' ORDER BY n DESC", id) {
                    it.getLong(0)
                }
                .first()
        db.correctSpeaker(
            obj(
                "meeting" to id,
                "n" to n,
                "expectedRevision" to 1,
                "identity" to "SELF",
                "opId" to UUID.randomUUID().toString(),
            )
        )
        pauseAll(true)
        assertFalse(db.queueConfirmedTurn(id, n, 2L, 7))
        restart()
        pauseAll(false)
        assertNull(db.nextStyle(7, id))
        assertTrue(db.queueConfirmedTurn(id, n, 2L, 7))
        assertTrue(runOne(id))
    }
}
