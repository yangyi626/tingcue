// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal open class StudyFixture : DeliveryFixture() {
    protected lateinit var sources: StudySources

    @org.junit.Before
    fun connectOrigins() {
        sources = StudySources.requireNative()
        sources.connect()
    }

    @org.junit.After
    fun disconnectOrigins() {
        HermesOrigins.resolve = null
    }

    val anchor by lazy { makeAnchor() }

    fun makeAnchor() =
        db.addDocument(UUID.randomUUID().toString(), "Review", "text", listOf("QA"), "QA")

    fun operation(revision: Long) =
        obj(
            "opId" to UUID.randomUUID().toString(),
            "expectedRevision" to revision,
            "confirmed" to true,
        )

    fun options(keep: Boolean = true, reflect: Boolean = true, use: Boolean = false) =
        db.setLearningOptions(
            operation(db.learningOptions().revision)
                .put("keep", keep)
                .put("reflect", reflect)
                .put("use", use)
        )

    fun record(
        response: String = "谁负责回滚？",
        signal: String = "周五上线。",
        pin: String = anchor,
        role: String = "",
        valid: Boolean = true,
        coach: Boolean = false,
        scene: String = "discussion",
        lang: String = "zh",
    ): JSONObject {
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", lang, doc, pin, scene, null, role)
        val enrolled =
            db.rows("SELECT 1 FROM hermes_session WHERE doc=?", doc) { true }.isNotEmpty()
        if (enrolled) sources.begin(db, doc, pin)
        val before = db.roomLine(doc, signal, 0L..15999L)
        if (coach) db.line(doc, "coach", response)
        val turn =
            db.roomLine(doc, response, 16000L..31999L, identity = Identity.SELF, clear = true)
        if (enrolled) db.checkpoint(doc, 32000L)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        if (enrolled) sources.archive(db, doc)
        correct(doc, before, "OTHER")
        if (valid) correct(doc, turn, "SELF")
        if (enrolled && valid && !coach) sources.grant(db, doc, before, turn, 2L)
        return obj("meeting" to doc, "n" to turn, "revision" to if (valid) 2 else 1)
    }

    fun approve(turn: JSONObject, reflect: Boolean = true): Boolean {
        val preview = db.studyPreview(turn)
        return db.queueStudy(
            turn
                .put("ticket", preview.getString("ticket"))
                .put("confirmed", true)
                .put("reflect", reflect)
        )
    }

    fun jobs() =
        db.rows("SELECT id FROM learning_job WHERE extractor=2 ORDER BY rowid") { it.getText(0) }

    fun scopes() = db.rows("SELECT DISTINCT scope FROM review_run") { it.getText(0) }
}

internal class StudyTest : StudyFixture() {
    @Test
    fun onlyFutureApprovedPairsBecomeEvidence() {
        val old = record()
        assertTrue(runCatching { approve(old) }.isFailure)
        options(reflect = false)
        for (bad in listOf(old, record(valid = false), record(coach = true), record(pin = ""))) {
            assertTrue(runCatching { approve(bad, false) }.isFailure)
        }
        val own = record()
        assertTrue(runCatching { approve(own) }.isFailure)
        assertTrue(approve(own, false))
        assertFalse(approve(own, false))
        assertFalse(approve(record(), false))
        assertEquals(listOf("local"), db.rows("SELECT stage FROM review_run") { it.getText(0) })
        assertTrue(approve(record(pin = makeAnchor()), false))
        assertTrue(approve(record(role = "Chair"), false))
        assertEquals(3, scopes().size)
        val preview = db.studyPreview(own)
        assertEquals("谁负责回滚？", preview.getString("A"))
        assertEquals("周五上线。", preview.getString("S"))
        restart()
        assertEquals(3, jobs().size)
        assertFalse(approve(own, false))
    }

    @Test
    fun staleOrTransferredSourceCannotEnterAProjection() {
        options()
        val turn = record()
        assertTrue(approve(turn, false))
        assertTrue(approve(turn, true))
        assertFalse(approve(turn, true))
        val before = db.learningOptions()
        db.exec("UPDATE docs SET project='other' WHERE id=?", anchor)
        assertTrue(jobs().isEmpty())
        assertTrue(runCatching { db.queueStudy(turn) }.isFailure)
        restart()
        assertEquals(before, db.learningOptions())
        assertTrue(db.rows("SELECT 1 FROM hermes_sync WHERE op='erase'") { true }.single())
        assertTrue(HermesIndex(db, null).step { true })
        assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isEmpty())
    }

    @Test
    fun solvedDependencyIsNotAStandingCounterexample() {
        options()
        for (sample in
            listOf(
                record("我们不用确认外部依赖。", signal = "外部依赖已到位，周五上线。"),
                record("我们不用检查回滚方案。", signal = "回滚方案已经确认，周五发布。"),
                record(
                    "We can skip checking the vendor.",
                    signal = "The vendor has signed off, we ship Friday.",
                    lang = "en",
                ),
            )) {
            assertTrue(
                "a solved prerequisite cannot suspend a method",
                runCatching { approve(sample, false) }.isFailure,
            )
        }
        assertTrue(jobs().isEmpty())
        assertTrue(approve(record("我们不用确认外部依赖。"), false))
    }

    @Test
    fun revokingStudyBeforeSendingCannotReenrollAPriorTurn() {
        options()
        val row = record()
        assertTrue(approve(row))
        options(false, false, false)
        options()
        assertTrue(runCatching { db.queueStudy(row) }.isFailure)
        assertEquals(0, jobs().size)
        assertTrue(db.rows("SELECT * FROM hermes_projection") { true }.isEmpty())
    }

    @Test
    fun escapedPayloadCannotInvalidateAnEarlierIndexOrCreateAPaidTask() {
        options()
        // A backslash occupies two characters on the wire. Enforce the serialized size, too.
        val padding = "\\".repeat(155)
        var saturated = false
        for (i in 1..128) {
            val turn = record("第${i}组${padding}谁来确认回滚方案？", "${padding}周五上线。")
            val before = jobs()
            val sync = db.rows("SELECT token FROM hermes_sync") { it.getText(0) }
            val result = runCatching { approve(turn, false) }
            if (result.isSuccess) {
                assertTrue(result.getOrThrow())
                continue
            }
            assertEquals("SESSION_CAPACITY", result.exceptionOrNull()?.message)
            assertTrue(before.size in 1..127)
            val paid = assertThrows(IllegalStateException::class.java) { approve(turn, true) }
            assertEquals("SESSION_CAPACITY", paid.message)
            assertEquals(before, jobs())
            assertEquals(sync, db.rows("SELECT token FROM hermes_sync") { it.getText(0) })
            assertTrue(
                db.rows("SELECT 1 FROM review_run WHERE stage <> 'local'") { true }.isEmpty()
            )
            assertTrue(approve(record(pin = makeAnchor()), false))
            saturated = true
            break
        }
        assertTrue(saturated)
    }
}
