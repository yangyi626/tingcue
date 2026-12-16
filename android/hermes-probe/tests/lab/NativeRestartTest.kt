// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Two invocations on an offline disposable emulator. The host force-stops the first process at an
 * explicit durable boundary. No production hook, user database or real endpoint.
 */
internal class NativeRestartTest : ApprovalFixture() {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val api
        get() = (app.applicationContext as HermesApplication).learningPort

    private val files = LearningFiles(app)
    private val ticket = File(app.cacheDir, "qa-native-restart.json")
    private val cases =
        setOf("audio", "forget", "source", "profile", "sending", "partial", "renamed", "published")

    private fun mode(): String {
        val m = InstrumentationRegistry.getArguments().getString("restartCase").orEmpty()
        assumeTrue(m in cases)
        check(Build.HARDWARE in listOf("ranchu", "goldfish"))
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        return m
    }

    private fun waitForHost(info: JSONObject) {
        ticket.writeText(info.put("pid", Process.myPid()).toString())
        ins.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "stream",
                    "INTERRUPT_READY " + info.getString("case") + " " + Process.myPid(),
                )
            },
        )
        CountDownLatch(1).await(60, TimeUnit.SECONDS)
        error("host did not stop the test process")
    }

    @Test
    fun interruptAtDurableBoundary() {
        val m = mode()
        assertFalse(ticket.exists())
        val options = options(use = true)
        val info = obj("case" to m, "db" to name, "profile" to options.profile, "anchor" to anchor)
        val index = HermesIndex(db, api)
        if (m == "sending") {
            val turn = record()
            check(approve(turn))
            val task = jobs().single()
            val realm = scopes().single()
            info.put("scope", realm).put("job", task)
            val worker =
                HermesReviews(
                    db,
                    api,
                    { true },
                    { _, _, _ ->
                        waitForHost(info)
                        error("unexpected resume")
                    },
                )
            worker.step { true }
            error("no native request")
        }
        val draft = proposal()
        val source = db.validProof(draft.proofs.first(), draft.method.realm)!!.sample
        val c = confirm(draft)
        info.put("scope", c.realm).put("item", c.id).put("source", source.doc)
        val token = UUID.randomUUID().toString()
        if (m == "partial" || m == "renamed") {
            info.put("entry", token)
            assertTrue(
                db.rows("SELECT 1 FROM hermes_sync WHERE scope=?", c.realm) { true }.single()
            )
            files.stage(options.profile, c.realm, token) { partial ->
                File(partial, "incomplete").writeText("QA_UNPUBLISHED")
                if (m == "partial") waitForHost(info)
            }
            waitForHost(info)
        }
        check(index.step { true })
        check(db.skillReady(c))
        val real =
            db.rows("SELECT locator FROM hermes_projection WHERE object_id=?", c.id) {
                    it.getText(0)
                }
                .single()
        info.put("entry", real)
        val context = MeetingScope("QA", anchor, "QA")
        val book = db.liveSkills(context, "discussion", "zh", "") { true }!!
        val hit = book.snapshot.match(c.scope, "回滚", Applicability.OPEN)!!
        val doc = db.start("QA", "zh", pinned = anchor, scene = "discussion")
        val question = db.roomLine(doc, "能按时上线吗？")
        val line = db.line(doc, "coach", c.action)
        db.transaction { db.linkSkillCue(line, question, c.id, c.revision, true) }
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        info.put("turn", line)
        val journal = EraseJournal(db)
        fun begin(scope: String) {
            val tickets = EraseTickets(db)
            journal.begin(tickets, scope, tickets.preview(scope).getString("token"), 3)
        }
        when (m) {
            "source" -> db.delete(source.doc)
            "forget" -> db.reviewSkill(action(c.id, c.revision, "forget"))
            "profile" -> {
                begin("profile")
                val aborted = runCatching {
                    journal.finish { if (it.step == EraseJournal.Step.AVATAR) error("power") }
                }
                check(aborted.exceptionOrNull()?.message == "power")
            }
            "audio" -> {
                db.beginRecording(source.doc)
                val dir = db.audioDir(source.doc)
                check(dir.mkdirs() || dir.isDirectory)
                File(dir, "qa.raw").writeText("SYNTHETIC_AUDIO_ONLY")
                db.recordingStatus(source.doc, "ready")
                begin("recordings")
            }
        }
        if (m in listOf("source", "forget", "profile")) {
            assertFalse(book.snapshot.current(hit))
            assertFalse(db.skillReady(c))
            assertNull(db.cueSkill(line))
            assertTrue(files.locate(options.profile, c.realm, real).isDirectory)
        }
        waitForHost(info)
    }

    @Test
    fun recoverNoSecondSendNoStaleProjection() {
        val m = mode()
        val info = JSONObject(ticket.readText())
        check(info.getString("case") == m && info.getInt("pid") != Process.myPid())
        val tempName = info.getString("db")
        check(
            tempName ==
                "delivery-" +
                    UUID.fromString(tempName.removePrefix("delivery-").removeSuffix(".db")) +
                    ".db"
        )
        val old = Library(app, tempName)
        val profile = info.getString("profile")
        val realm = info.getString("scope")
        val location =
            files.locate(profile, realm, info.optString("entry", UUID.randomUUID().toString()))
        val anchor = info.getString("anchor")
        val retained = m in listOf("audio", "partial", "renamed", "published")
        try {
            if (m == "sending") {
                assertEquals(
                    "unknown",
                    old.rows("SELECT stage FROM review_run") { it.getText(0) }.single(),
                )
                assertEquals(
                    1L,
                    old.rows("SELECT request_count FROM review_run") { it.getLong(0) }.single(),
                )
                assertFalse(
                    HermesReviews(old, api, { true }, { _, _, _ -> error("resend") }).step { true }
                )
            }
            if (m != "published") {
                val first =
                    old.liveSkills(MeetingScope("QA", anchor, "QA"), "discussion", "zh", "") {
                        true
                    }
                assertNull(first?.snapshot?.match(first.scope, "回滚", Applicability.OPEN))
            }
            EraseJournal(old).finish { check(it.step == EraseJournal.Step.AVATAR) }
            val index = HermesIndex(old, api)
            var steps = 0
            while (index.step { true }) check(++steps < 6)
            assertEquals(null, EraseJournal(old).pending())
            assertTrue(old.rows("SELECT 1 FROM hermes_sync") { true }.isEmpty())
            assertTrue(old.rows("PRAGMA foreign_key_check") { true }.isEmpty())
            val card = old.currentSkill(realm)
            assertEquals(retained, card != null)
            if (retained) {
                assertTrue(old.skillReady(card!!))
                assertEquals(
                    1,
                    old.rows("SELECT 1 FROM hermes_projection WHERE kind='skill'") { true }.size,
                )
                val live =
                    old.liveSkills(MeetingScope("QA", anchor, "QA"), "discussion", "zh", "") {
                        true
                    }!!
                assertNotNull(live.snapshot.match(live.scope, "回滚", Applicability.OPEN))
                if (m == "audio") {
                    assertFalse(old.audioDir(info.getString("source")).exists())
                    assertNotNull(old.cueSkill(info.getLong("turn")))
                }
            }
            if (m !in setOf("audio", "published")) assertFalse(location.exists())
            if (m in setOf("forget", "profile", "source")) {
                assertNull(old.cueSkill(info.getLong("turn")))
                assertEquals(m != "source", old.document(info.getString("source")) != null)
                assertFalse(location.parentFile!!.exists() && m != "source")
            }
            assertFalse(
                location.parentFile!!.walkTopDown().any {
                    it.name in setOf(".review", ".writing", "incomplete")
                }
            )
            assertFalse(index.step { true })
            ins.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        "INTERRUPT_RESUMED $m ${Process.myPid()} retained=$retained steps=$steps resend=0",
                    )
                },
            )
        } finally {
            old.close()
            app.deleteDatabase(tempName)
            files.erase(profile, realm)
            ticket.delete()
        }
    }
}
