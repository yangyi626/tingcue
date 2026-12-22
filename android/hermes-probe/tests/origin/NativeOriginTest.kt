// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Optional integration source set. Compile alongside A's verified memory/data sources. */
internal open class OriginFixture : ReviewFixture() {
    protected fun setupOrigins() {
        db.transaction { db.migrateMemoryData() }
        options(use = true)
        val pin = anchor
        db.transaction { db.bindMemorySource(pin, db.newMemoryProject("QA"), listOf("QA")) }
    }

    protected fun capture(answer: String, parent: String? = null, offset: Long = 0): JSONObject {
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, anchor, "discussion", null, "")
        db.transaction { db.beginStudyCapture(doc, anchor, parent) }
        val before = db.roomLine(doc, "周五上线。", offset..offset + 15999L)
        val turn =
            db.roomLine(doc, answer, offset + 16000L..offset + 31999L, identity = Identity.SELF)
        db.checkpoint(doc, offset + 32000L)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        db.transaction { db.bindStudyArchive(doc, listOf("QA")) }
        correct(doc, before, "OTHER")
        correct(doc, turn, "SELF")
        db.transaction {
            db.grantStudyTurn(doc, before, 2L, Identity.OTHER)
            db.grantStudyTurn(doc, turn, 2L, Identity.SELF)
        }
        return obj("meeting" to doc, "n" to turn, "revision" to 2)
    }

    protected fun origin(t: JSONObject): String? {
        val s = db.deliverySample(t.getString("meeting"), t.getLong("n"), 2L)!!
        return db.resolveStudyOrigin(s, anchor, db.learningRole(""), db.learningOptions().epoch)
            ?.first
            ?.rootId
    }

    protected fun report(msg: String) =
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, android.os.Bundle().apply { putString("stream", msg) })

    protected fun revoke(t: JSONObject) {
        db.transaction { db.revokeHermesTurn(t.getString("meeting"), t.getLong("n")) }
    }

    protected fun review(t: JSONObject, create: Boolean = false) {
        assertTrue(approve(t))
        consume(t, create)
    }

    protected fun consume(t: JSONObject, create: Boolean) {
        val expected = contract(t)
        var calls = 0
        val goal = DeliveryCheck.ROLLBACK
        val worker = experiment { body ->
            calls++
            if (create && calls == 1) {
                check(body.has("tools"))
                answer(
                    "",
                    obj(
                        "name" to "skill_manage",
                        "arguments" to
                            obj(
                                    "name" to "tc-delivery-review",
                                    "action" to "create",
                                    "content" to goal.skillText("zh", goal.phrasings("zh").first()),
                                )
                                .toString(),
                    ),
                )
            } else answer(expected)
        }
        assertTrue(worker.step { true })
        assertEquals("observed", states().last())
        assertEquals(if (create) 2 else 1, calls)
        report(
            "ORIGIN_REVIEW root=${db.studyPair(t.getString("meeting"),t.getLong("n"),2L)?.root} calls=$calls drafts=${drafts().size}"
        )
    }

    protected fun drafts() = db.rows("SELECT id FROM skill_draft") { it.getText(0) }

    protected fun accept(id: String) =
        db.reviewSkill(operation(0).put("id", id).put("action", "approve"))
}

internal class NativeOriginRestartTest : OriginFixture() {
    @Test
    fun reopenAfterForceStop() {
        val phase =
            androidx.test.platform.app.InstrumentationRegistry.getArguments()
                .getString("originPhase")
        org.junit.Assume.assumeTrue(phase in listOf("queued", "draft", "revoke"))
        check(android.os.Build.HARDWARE in listOf("ranchu", "goldfish"))
        check(
            android.provider.Settings.Global.getInt(
                app.contentResolver,
                android.provider.Settings.Global.AIRPLANE_MODE_ON,
            ) == 1
        )
        val ticket = java.io.File(app.cacheDir, "qa-origin-restart.json")
        val pid = android.os.Process.myPid()
        fun awaitStop(info: JSONObject) {
            ticket.writeText(info.put("pid", pid).put("phase", phase).toString())
            report("ORIGIN_STOP $phase $pid jobs=${jobs().size} drafts=${drafts().size}")
            java.util.concurrent.CountDownLatch(1).await(60, java.util.concurrent.TimeUnit.SECONDS)
            error("expected force-stop")
        }
        if (phase == "queued") {
            check(!ticket.exists())
            setupOrigins()
            val first = capture("谁负责回滚？")
            review(first)
            val copy = capture("回滚预案是否就绪？", first.getString("meeting"), 4000L)
            val next = capture("谁来确认回滚预案？").put("opId", UUID.randomUUID().toString())
            assertTrue(approve(next))
            assertEquals(listOf("observed", "queued"), states())
            awaitStop(obj("db" to name, "first" to first, "copy" to copy, "next" to next))
        }
        val info = JSONObject(ticket.readText())
        assertNotEquals(info.getInt("pid"), pid)
        assertEquals(if (phase == "draft") "queued" else "draft", info.getString("phase"))
        val file = info.getString("db")
        check(file.matches(Regex("delivery-[a-f0-9-]{36}[.]db")))
        val original = db
        db = Library(app, file)
        try {
            db.transaction { db.migrateMemoryData() }
            val next = info.getJSONObject("next")
            val copy = info.getJSONObject("copy")
            assertFalse(db.queueStudy(next))
            assertFalse(approve(copy))
            assertEquals(2, jobs().size)
            if (phase == "draft") {
                assertEquals(listOf("observed", "queued"), states())
                consume(next, true)
                val id = drafts().single()
                assertNotNull(db.skillDraft(id))
                awaitStop(info.put("draft", id))
            }
            val id = info.getString("draft")
            assertEquals(listOf("observed", "observed"), states())
            assertEquals(listOf(id), drafts())
            assertNotNull(db.skillDraft(id))
            assertFalse(experiment { error("replay") }.step { true })
            revoke(info.getJSONObject("first"))
            assertNull(db.skillDraft(id))
            assertTrue(drafts().isEmpty())
            assertTrue(runCatching { accept(id) }.isFailure)
            assertTrue(runCatching { db.studyPreview(copy) }.isFailure)
            assertFalse(db.queueStudy(next))
            assertEquals(2, jobs().size)
            assertEquals(
                3L,
                db.rows("SELECT sum(request_count) FROM review_run") { it.getLong(0) }.single(),
            )
            assertEquals(0, db.studyBoard().getJSONArray("drafts").length())
            assertTrue(db.cards("realm<>''").isEmpty())
            report(
                "ORIGIN_REOPEN pid=$pid jobs=2 requests=3 replay=0 draftsBefore=1 persistedAfter=0 visibleAfter=0 approvals=0 copyAfter=denied"
            )
        } finally {
            db.close()
            db = original
        }
        check(app.deleteDatabase(file))
        check(ticket.delete())
    }
}

internal class NativeOriginTest : OriginFixture() {
    @Test
    fun reimportIsNotAnotherMeeting() {
        setupOrigins()
        val first = capture("谁负责回滚？")
        assertTrue(approve(first))
        val imported = capture("谁来确认回滚预案？", first.getString("meeting"), 320L)
        assertNotNull(origin(first))
        assertEquals(origin(first), origin(imported))
        restart()
        assertFalse(db.studyPreview(imported).has("peer"))
        assertFalse(approve(imported))
        assertEquals(1, jobs().size)
        assertFalse(approve(first))
        assertEquals(1, jobs().size)
        report("ORIGIN_REPLAY roots=1 jobs=1 additional=0")
    }

    @Test
    fun distinctDraftThenThirdAndRevocation() {
        setupOrigins()
        val first = capture("谁负责回滚？")
        review(first)
        assertTrue(drafts().isEmpty())
        val same = capture("谁来确认回滚预案？", first.getString("meeting"), 4000L)
        assertFalse(approve(same))
        assertTrue(drafts().isEmpty())
        val second = capture("谁来确认回滚预案？")
        assertNotEquals(origin(first), origin(second))
        review(second, true)
        val id = drafts().single()
        assertNotNull(db.skillDraft(id))
        val third = capture("回滚计划准备好了吗？")
        review(third)
        assertEquals(listOf(id), drafts())
        restart()
        assertNotNull(db.skillDraft(id))
        revoke(first)
        assertNull(db.skillDraft(id))
        assertTrue(runCatching { accept(id) }.isFailure)
        assertTrue(db.cards("realm<>''").isEmpty())
        report("ORIGIN_MATRIX single=0 same=0 independent=1 third=1 afterRevoke=0")
    }

    @Test
    fun skipInvalidOrSameFirstCandidateAndNeverReplaceSealedPeer() {
        setupOrigins()
        val earlier = capture("谁负责回滚？")
        val latest = capture("谁来确认回滚预案？")
        assertTrue(approve(earlier))
        assertTrue(approve(latest))
        val copy = capture("回滚计划准备好了吗？", latest.getString("meeting"))
        val independent = capture("回滚方案能确认吗？")
        fun peer(t: JSONObject) = db.studyPreview(t).getJSONObject("peer").getString("A")
        assertEquals("谁负责回滚？", peer(copy))
        assertEquals("谁来确认回滚预案？", peer(independent))
        val stale = db.studyPreview(independent).getString("ticket")
        revoke(latest)
        restart()
        assertEquals("谁负责回滚？", peer(independent))
        assertTrue(
            runCatching {
                    db.queueStudy(
                        independent.put("confirmed", true).put("reflect", true).put("ticket", stale)
                    )
                }
                .isFailure
        )
        assertTrue(approve(independent))
        val job = jobs().last()
        val p = db.studyPair(independent.getString("meeting"), independent.getLong("n"), 2L)!!
        revoke(earlier)
        restart()
        assertNull(db.boundPlan(job, p))
        var calls = 0
        repeat(4) {
            experiment {
                    calls++
                    answer("NONE")
                }
                .step { true }
        }
        assertEquals(0, calls)
        report(
            "ORIGIN_PEER skippedSame=1 skippedRevoked=1 staleTicket=denied stalePlan=denied sends=0"
        )
    }

    @Test
    fun revalidatePublishedProofAndRefuseMissingBinding() {
        setupOrigins()
        val first = capture("谁负责回滚？")
        val second = capture("谁来确认回滚预案？")
        review(first)
        review(second, true)
        accept(drafts().single())
        val card = db.cards("realm<>''").single()
        val index = HermesIndex(db, api)
        assertTrue(index.step { true })
        assertTrue(db.skillReady(card))
        val job = jobs().first()
        assertTrue(index.search(job, "回滚") { true }.length() > 0)
        checkNotNull(HermesOrigins.authority)
        val missing = record(pin = "")
        assertTrue(runCatching { db.studyPreview(missing) }.isFailure)
        assertTrue(db.validSkill(card))
        revoke(second)
        restart()
        assertFalse(db.validSkill(card))
        assertTrue(runCatching { indexForCurrentDb(job) }.isFailure)
        assertTrue(
            db.projectedObjects(card.realm, db.learningOptions()).none { it.kind == "skill" }
        )
        report(
            "ORIGIN_PUBLISHED confirmed=1 missingBinding=denied revokedSearch=denied revokedMethod=denied"
        )
    }

    private fun indexForCurrentDb(job: String) = HermesIndex(db, api).search(job, "回滚") { true }

    @Test
    fun changedCurrentSourceInvalidatesTheTicketAndBoundPlan() {
        setupOrigins()
        val turn = capture("谁负责回滚？")
        val doc = turn.getString("meeting")
        val pair = db.studyPair(doc, turn.getLong("n"), 2L)!!
        assertTrue(approve(turn))
        val job = jobs().single()
        assertNotNull(db.boundPlan(job, pair))
        db.transaction { db.revokeStudyTurn(doc, pair.sample.before) }
        restart()
        assertNull(db.boundPlan(job, pair))
        assertTrue(runCatching { db.queueStudy(turn) }.isFailure)
        assertFalse(experiment { error("stale send") }.step { true })
        assertTrue(db.rows("SELECT 1 FROM review_budget") { true }.isEmpty())
        report("ORIGIN_CURRENT priorRevoked=1 ticket=denied plan=denied sends=0")
    }

    @Test
    fun retainedVersionNeverBecomesNewLearningPermission() {
        setupOrigins()
        val one = capture("谁负责回滚？")
        val two = capture("谁来确认回滚预案？")
        review(one)
        review(two, true)
        accept(drafts().single())
        val card = db.cards("realm<>''").single()
        val version = MemoryVersion(card.id, card.revision)
        val job = jobs().first()
        fun published(): java.io.File {
            val index = HermesIndex(db, api)
            assertTrue(index.step { true })
            assertTrue(db.skillReady(card))
            val token =
                db.rows("SELECT locator FROM hermes_projection WHERE object_id=?", card.id) {
                        it.getText(0)
                    }
                    .single()
            return LearningFiles(app).locate(db.learningOptions().profile, card.realm, token).also {
                check(it.isDirectory)
            }
        }
        val original = published()
        options(keep = false, reflect = false, use = true)
        restart()
        val retained = published()
        assertFalse(original.exists())
        assertEquals(
            listOf("skill"),
            db.rows("SELECT kind FROM hermes_projection WHERE scope=?", card.realm) { it.getText(0) },
        )
        assertTrue(db.validSkill(card))
        assertNull(db.validProof(job, card.realm))
        assertNotNull(db.validProof(job, card.realm, approved = version))
        assertNull(
            db.validProof(job, card.realm, approved = version.copy(revision = version.revision + 1))
        )
        assertEquals(
            listOf("skill"),
            db.projectedObjects(card.realm, db.learningOptions()).map { it.kind },
        )
        assertTrue(runCatching { db.studyPreview(one) }.isFailure)
        options(keep = false, reflect = false, use = false)
        restart()
        assertFalse(db.skillReady(card))
        assertFalse(db.validSkill(card))
        options(use = true)
        restart()
        val reopened = published()
        assertFalse(retained.exists())
        assertTrue(db.validSkill(card))
        assertTrue(runCatching { db.studyPreview(one) }.isFailure)
        val fresh = capture("回滚计划准备好了吗？")
        val preview = db.studyPreview(fresh)
        assertFalse(preview.has("peer") || preview.has("method"))
        revoke(two)
        assertFalse(db.validSkill(card))
        assertNull(db.validProof(job, card.realm, approved = version))
        restart()
        assertFalse(db.skillReady(card))
        assertTrue(HermesIndex(db, api).step { true })
        assertFalse(reopened.exists())
        assertTrue(db.rows("SELECT 1 FROM hermes_projection WHERE scope=?", card.realm) { true }.isEmpty())
        report(
            "ORIGIN_RETAIN skill=1 session=0 wrongVersion=0 reused=0 useOff=0 reopened=1 withdrawn=0 oldDirs=0 projections=0"
        )
    }
}
