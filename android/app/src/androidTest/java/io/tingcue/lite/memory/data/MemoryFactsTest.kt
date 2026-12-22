// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import org.junit.*
import org.junit.Assert.*

class MemoryFactsTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "facts-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)
    private var gate = MemoryEpochs(db) { _, _ -> }
    private var forbidden: String? = null
    private var allowed = true
    private var extract = true
    private var subject = "local"
    private lateinit var store: SqlMemoryStore
    private lateinit var scope: ProjectScope
    private val live
        get() = scope.copy(use = MemoryUse.LIVE)

    private val epoch
        get() = store.currentEpoch(scope.projectId)

    private fun id() = UUID.randomUUID().toString()

    private val early = Instant.parse("2026-12-21T09:00:00+08:00").toEpochMilli()
    private val late = Instant.parse("2026-12-21T18:00:00-08:00").toEpochMilli()
    private val friday = "2026-12-25"
    private val monday = "2026-12-28"

    private fun connect() {
        gate = MemoryEpochs(db) { _, _ -> }
        assertTrue(gate.refresh())
        store =
            SqlMemoryStore(
                gate,
                MemoryAuthority(
                    subject,
                    { s, source, _ ->
                        source.docId != forbidden &&
                            allowed &&
                            s.role == "owner" &&
                            (extract || s.use != MemoryUse.EXTRACT)
                    },
                    { p -> scope.copy(projectId = p, use = MemoryUse.HISTORY).takeIf { allowed } },
                    { f, q -> q.all { it.contains(f.value) } },
                    { _, q -> q.all { it.startsWith("改至") || it.contains("改到") } },
                ),
            )
    }

    @Before
    fun setup() {
        db.transaction { db.migrateMemoryData() }
        project()
        connect()
    }

    private fun project() {
        val p = gate.write { db.newMemoryProject("星河") }
        scope =
            ProjectScope(
                p,
                "星河",
                MemoryScene.DISCUSSION,
                MemoryLanguage.ZH,
                "owner",
                MemoryUse.EXTRACT,
            )
    }

    private fun reopen() {
        db.close()
        db = Library(ctx, name)
        connect()
    }

    @After
    fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun draft(
        value: String,
        time: Long?,
        key: String = id(),
        change: Boolean = false,
        md: Boolean = false,
        zone: String? = if (change) "America/Los_Angeles" else "Asia/Shanghai",
    ): FactRevision {
        val text = (if (change) "改至" else "定于") + value
        val body = (if (md) "## " else "") + text
        val doc = id()
        val ref =
            gate.write {
                db.insertDocument(doc, "sample", "note", listOf(body))
                db.bindMemorySource(
                    doc,
                    scope.projectId,
                    listOf(body),
                    key,
                    time,
                    if (time == null) TimePrecision.UNKNOWN else TimePrecision.MILLISECOND,
                    zone,
                )
                db.memoryEvidence(
                    scope.projectId,
                    doc,
                    TextRange(1, body.indexOf(text), text.length),
                )!!
            }
        return FactRevision(
            id(),
            1,
            scope.projectId,
            FactKind.DATE,
            "星河",
            "上线",
            value,
            null,
            false,
            false,
            null,
            null,
            FactStatus.DRAFT,
            listOf(ref),
        )
    }

    private fun propose(f: FactRevision, r: String = id()) = store.propose(scope, f, r, epoch)

    private fun request(f: FactRevision) =
        MemoryReview(id(), scope.projectId, f.factId, 1, ReviewAction.CONFIRM)

    private fun read(
        f: FactRevision,
        revision: Long = 2,
        s: ProjectScope = live,
        now: Long = late,
    ) = store.resolve(s, MemoryVersion(f.factId, revision), epoch, now)

    private fun confirm(f: FactRevision): DraftOutcome {
        val result = propose(f) as DraftResult.Stored
        if (result.outcome != DraftOutcome.SKIPPED)
            assertTrue(store.apply(request(f)) is ReviewResult.Applied)
        return result.outcome
    }

    @Test
    fun sixOrders() {
        for (order in listOf("012", "021", "102", "120", "201", "210")) {
            project()
            val originals = id()
            val facts =
                listOf(
                    draft(friday, early, originals),
                    draft(monday, late, change = true),
                    draft(friday, early, originals, md = true),
                )
            for (i in order) {
                val outcome = confirm(facts[i.digitToInt()])
                val values = facts.mapNotNull { read(it)?.value }
                Log.i("MemoryA", "$order $i $outcome $values")
                assertEquals(
                    listOf(
                        if (order.takeWhile { it != i }.contains('1') || i == '1') monday
                        else friday
                    ),
                    values,
                )
            }
            assertEquals(
                3,
                db.rows("SELECT DISTINCT id FROM mc_fact WHERE project=?", scope.projectId) {
                        it.getText(0)
                    }
                    .size,
            )
        }
    }

    @Test
    fun ambiguousAndBounded() {
        for (time in listOf(null, early, late)) {
            project()
            val a = draft(friday, early)
            val b = draft(monday, time, change = time != late)
            confirm(a)
            assertEquals(DraftOutcome.CONFLICT, confirm(b))
            assertNull(read(a))
            assertNull(read(b))
        }
        project()
        val a = draft(friday, early).copy(validUntilMs = late)
        val b = draft(monday, late).copy(validFromMs = late)
        confirm(a)
        assertEquals(DraftOutcome.CREATED, confirm(b))
        assertNull(read(a))
        assertNull(read(b, now = late - 1))
        assertNotNull(read(b))
        assertTrue(propose(draft("下周一", null)) is DraftResult.Failed)
    }

    @Test
    fun denyForgeryAndCycles() {
        val a = draft(friday, early)
        val ref = a.evidence.single()
        for (other in
            listOf(
                a.copy(status = FactStatus.ACTIVE),
                a.copy(projectId = id()),
                a.copy(value = monday),
                a.copy(tentative = true),
                a.copy(predecessor = MemoryVersion(id(), 1)),
                a.copy(evidence = listOf(ref.copy(digest = "other"))),
                a.copy(evidence = listOf(ref.copy(eventTimeMs = late))),
                a.copy(evidence = listOf(ref.copy(rootId = id()))),
                a.copy(evidence = listOf(ref.copy(sourceVersion = 42))),
            )) {
            assertTrue(propose(other) is DraftResult.Failed)
        }
        confirm(a)
        val b = draft(monday, late, change = true)
        confirm(b)
        assertTrue(propose(a.copy(predecessor = MemoryVersion(b.factId, 2))) is DraftResult.Failed)
        assertEquals(MemoryVersion(a.factId, 2), read(b)!!.predecessor)
        assertNull(read(b, s = live.copy(role = "guest")))
        assertNull(read(b, s = live.copy(projectId = id())))
    }

    @Test
    fun fiveOutcomesReplayAndRace() {
        for (expected in DraftOutcome.entries) {
            project()
            val root = id()
            val a = draft(friday, early, root)
            if (expected != DraftOutcome.CREATED) confirm(a)
            val b =
                when (expected) {
                    DraftOutcome.SKIPPED -> draft(friday, early, root)
                    DraftOutcome.CONFLICT -> draft(monday, null)
                    DraftOutcome.REPLACEMENT -> draft(monday, late, change = true)
                    else -> draft(friday, early)
                }
            val r = id()
            val result = propose(b, r) as DraftResult.Stored
            assertEquals(expected, result.outcome)
            assertEquals(result, propose(b, r))
            assertEquals(
                DraftResult.Failed(MemoryError.ID_REUSED),
                propose(b.copy(factId = id()), r),
            )
            val commands = listOf(request(b), request(b))
            val pool = Executors.newFixedThreadPool(2)
            val reviews =
                try {
                    commands.map { pool.submit<ReviewResult> { store.apply(it) } }.map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            val count = if (expected == DraftOutcome.SKIPPED) 0 else 1
            assertEquals(count, reviews.count { it is ReviewResult.Applied })
            assertEquals(2 - count, reviews.count { it == ReviewResult.Failed(MemoryError.STALE) })
            reopen()
            assertEquals(reviews, commands.map { store.apply(it) })
            assertEquals(result, propose(b, r))
            assertEquals(
                ReviewResult.Failed(MemoryError.ID_REUSED),
                store.apply(commands.first().copy(action = ReviewAction.REJECT)),
            )
            val revisions =
                db.rows(
                    "SELECT revision,status FROM mc_fact WHERE id=? ORDER BY revision",
                    b.factId,
                ) {
                    it.getLong(0) to it.getText(1)
                }
            Log.i("MemoryA", "$expected ${commands.map{it.requestId}} $reviews $revisions")
            assertEquals(1 + count, revisions.size)
            if (expected == DraftOutcome.MERGED) assertEquals(2, read(b)!!.evidence.size)
            allowed = false
            assertEquals(ReviewResult.Failed(MemoryError.DENIED), store.apply(commands.first()))
            allowed = true
        }
    }

    private fun extracted(changed: Boolean, root: String, subject: String = "星河"): FactRevision {
        val line = if (changed) "🔭记录。星河项目上线日改到下周一。" else "🔭记录。星河项目决定周五上线。"
        val pages = listOf("封面", line.replace("星河", subject))
        val doc = id()
        val ref =
            gate.write {
                db.insertDocument(doc, "sample", "note", pages)
                db.bindMemorySource(
                    doc,
                    scope.projectId,
                    pages,
                    root,
                    if (changed) 1797901200000 else 1797814800000,
                    TimePrecision.MINUTE,
                    "Asia/Shanghai",
                )
                db.memoryEvidence(scope.projectId, doc, TextRange(2, 5, if (changed) 13 else 11))!!
            }
        return FactRevision(
            id(),
            1,
            scope.projectId,
            FactKind.DATE,
            subject,
            "上线日期",
            if (changed) "下周一" else "周五",
            null,
            false,
            false,
            null,
            null,
            FactStatus.DRAFT,
            listOf(ref),
        )
    }

    @Test
    fun extractorFieldReplay() {
        for (order in listOf("012", "021", "102", "120", "201", "210")) {
            project()
            val root = id()
            val facts =
                listOf(extracted(false, root), extracted(true, id()), extracted(false, root))
            for (i in order) {
                val outcome = confirm(facts[i.digitToInt()])
                val values = facts.mapNotNull { read(it)?.value }
                Log.i("MemoryA", "B $order $i $outcome $values")
                assertEquals(
                    listOf(if (order.indexOf('1') <= order.indexOf(i)) "下周一" else "周五"),
                    values,
                )
            }
            assertEquals(2, db.independentRoots(scope.projectId))
        }
    }

    @Test
    fun renameAndHomonym() {
        val a = extracted(false, id())
        confirm(a)
        val other = scope
        project()
        val b = extracted(false, id())
        confirm(b)
        gate.write { db.renameMemoryProject(scope.projectId, "北辰") }
        scope = scope.copy(displayName = "北辰")
        val c = extracted(true, id(), "北辰")
        assertEquals(DraftOutcome.REPLACEMENT, confirm(c))
        assertNull(read(a))
        assertNull(read(b))
        assertEquals("下周一", read(c)?.value)
        scope = other
        assertEquals("周五", read(a)?.value)
        assertNull(read(c))
    }

    @Test
    fun failureBetweenRevisionAndReceiptAndAuthorization() {
        val f = extracted(false, id())
        val e = f.evidence.single()
        assertTrue(
            propose(f.copy(evidence = listOf(e.copy(turn = MemoryVersion("turn", 1)))))
                is DraftResult.Failed
        )
        assertEquals(MemoryDecision.Allow, store.check(scope, e, epoch, late))
        assertTrue(store.check(live, e, epoch, late) is MemoryDecision.Deny)
        propose(f)
        val cmd = request(f)
        val before = epoch
        db.exec(
            "CREATE TRIGGER fail_receipt BEFORE INSERT ON mc_receipt BEGIN SELECT RAISE(ABORT,'synthetic'); END"
        )
        assertTrue(runCatching { store.apply(cmd) }.isFailure)
        assertEquals(before, epoch)
        assertNull(read(f))
        assertNull(db.receipt(subject, cmd.requestId))
        db.exec("DROP TRIGGER fail_receipt")
        assertTrue(store.apply(cmd) is ReviewResult.Applied)
        assertEquals(MemoryDecision.Allow, store.check(live, e, epoch, late))
        assertTrue(store.check(live, e, before, late) is MemoryDecision.Deny)
        extract = false
        assertEquals(ReviewResult.Failed(MemoryError.DENIED), store.apply(cmd))
        extract = true
        subject = "another"
        connect()
        assertEquals(ReviewResult.Failed(MemoryError.STALE), store.apply(cmd))
        val stale = extracted(true, id())
        val winning = extracted(true, id())
        propose(stale)
        confirm(winning)
        assertEquals(ReviewResult.Failed(MemoryError.STALE), store.apply(request(stale)))
        val refreshed = stale.copy(factId = id())
        assertEquals(DraftOutcome.MERGED, (propose(refreshed) as DraftResult.Stored).outcome)
        assertTrue(store.check(live, e, epoch, late) is MemoryDecision.Deny)
    }

    @Test
    fun relativeDatesUseLocalCalendar() {
        val week = 7 * 86400000L
        val cases =
            listOf(
                Triple(early + week, "Asia/Shanghai", DraftOutcome.CONFLICT),
                Triple(early + 9 * 3600000L, "America/Los_Angeles", DraftOutcome.MERGED),
                Triple(early, "America/Los_Angeles", DraftOutcome.CONFLICT),
                Triple(early, "Asia/Tokyo", DraftOutcome.MERGED),
            )
        for ((time, zone, outcome) in cases) {
            project()
            val a = draft("周五", early)
            val b = draft("周五", time, zone = zone)
            confirm(a)
            val actual = confirm(b)
            Log.i("MemoryA", "calendar $time $zone $actual")
            assertEquals(outcome, actual)
            if (actual == DraftOutcome.CONFLICT) {
                assertNull(read(a))
                assertNull(read(b))
            }
        }
        assertEquals(
            DraftResult.Failed(MemoryError.UNCERTAIN),
            propose(draft("周五", early, zone = null)),
        )
    }

    @Test
    fun retiredCorrectionPreventsOldReimport() {
        val key = id()
        val a = extracted(false, key)
        val b = extracted(true, id())
        confirm(a)
        confirm(b)
        val revoke = request(b).copy(action = ReviewAction.REVOKE, expectedRevision = 2)
        val revoked = store.apply(revoke)
        assertTrue(revoked is ReviewResult.Applied)
        reopen()
        assertEquals(revoked, store.apply(revoke))
        val copy = extracted(false, key)
        assertEquals(DraftResult.Failed(MemoryError.UNCERTAIN), propose(copy))
        assertNull(read(a))
        assertNull(read(b))
        assertNull(read(copy))
    }

    @Test
    fun explicitConflictReview() {
        for (action in listOf(ReviewAction.CONFIRM, ReviewAction.REJECT, ReviewAction.REVOKE)) {
            project()
            val a = draft(friday, early)
            val b = draft(monday, early)
            confirm(a)
            assertEquals(DraftOutcome.CONFLICT, confirm(b))
            val cmd = request(b).copy(expectedRevision = 2, action = action)
            val history = scope.copy(use = MemoryUse.HISTORY)
            assertEquals(
                listOf(monday, friday),
                store.reviewSides(history, MemoryVersion(b.factId, 2), epoch, late).map { it.value },
            )
            forbidden = a.evidence.single().docId
            assertTrue(
                store.reviewSides(history, MemoryVersion(b.factId, 2), epoch, late).isEmpty()
            )
            if (action != ReviewAction.REVOKE)
                assertEquals(ReviewResult.Failed(MemoryError.DENIED), store.apply(cmd))
            forbidden = null
            val applied = store.apply(cmd)
            assertTrue(applied is ReviewResult.Applied)
            assertEquals(applied, store.apply(cmd))
            assertNull(read(a))
            if (action == ReviewAction.CONFIRM) assertEquals(monday, read(b, 3)?.value)
            else {
                assertNull(read(b, 3))
                val c = draft("2026-12-29", late, change = true)
                confirm(c)
                assertNotNull(read(c))
            }
        }
        project()
        val a = draft(friday, early)
        val b = draft("周五", early, zone = "America/Los_Angeles")
        confirm(a)
        assertEquals(DraftOutcome.CONFLICT, confirm(b))
        assertEquals(
            ReviewResult.Failed(MemoryError.UNCERTAIN),
            store.apply(request(b).copy(expectedRevision = 2)),
        )
        assertNull(read(b, 3))
        assertNull(read(a))
    }

    @Test
    fun sourceInvalidationAndCleanup() {
        for (action in listOf("correct", "disable", "revoke", "delete", "move")) {
            project()
            val oldKey = id()
            val a = extracted(false, oldKey)
            val key = id()
            val b = extracted(true, key)
            confirm(a)
            confirm(b)
            val ref = b.evidence.single()
            val doc = ref.docId
            val before = epoch
            assertNotNull(read(b))
            when (action) {
                "correct" ->
                    gate.aroundCommit { db.revise(doc, ref.sourceVersion, "星河", true, "更正原文") }
                "disable" -> gate.write { db.blockMemorySource(scope.projectId, doc, false) }
                "revoke" -> gate.write { db.blockMemorySource(scope.projectId, doc, true) }
                "delete" -> gate.aroundCommit { db.delete(doc) }
                "move" ->
                    gate.write {
                        db.bindMemorySource(
                            doc,
                            db.ungroupedMemoryProject(),
                            listOf("封面", "🔭记录。星河项目上线日改到下周一。"),
                        )
                    }
            }
            assertTrue(epoch > before)
            assertNull(read(a))
            assertNull(read(b))
            assertTrue(store.check(live, ref, epoch, late) is MemoryDecision.Deny)
            if (action == "disable") assertNotNull(read(b, s = scope.copy(use = MemoryUse.HISTORY)))
            if (action == "correct") gate.write { db.blockMemorySource(scope.projectId, doc, true) }
            val saved = epoch
            reopen()
            assertEquals(saved, epoch)
            assertNull(read(a))
            assertNull(read(b))
            assertFalse(gate.cleanMemory { _, _ -> false })
            assertTrue(gate.cleanMemory { _, _ -> true })
            assertTrue(gate.cleanMemory { _, _ -> error("must not rebuild twice") })
            val left =
                db.rows("SELECT count(*) FROM mc_proof WHERE doc=?", doc) { it.getLong(0) }.single()
            assertEquals(if (action == "disable") 2L else 0L, left)
            assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
            assertEquals(
                DraftResult.Failed(MemoryError.UNCERTAIN),
                propose(extracted(false, oldKey)),
            )
            Log.i("MemoryA", "$action $before -> $saved proofs=$left active=0")
        }
    }

    @Test
    fun revokeAcrossCopiesAndRebuildRace() {
        val key = id()
        val a = extracted(false, key)
        val b = extracted(false, key)
        confirm(a)
        confirm(b)
        val p = scope.projectId
        gate.write { db.blockMemorySource(p, a.evidence.single().docId, true) }
        assertTrue(store.check(scope, b.evidence.single(), epoch, late) is MemoryDecision.Deny)
        assertNull(read(a))
        assertFalse(
            gate.cleanMemory { _, _ ->
                gate.write { db.renameMemoryProject(p, "北辰") }
                true
            }
        )
        assertTrue(gate.cleanMemory { _, _ -> true })
        assertEquals(0L, db.rows("SELECT count(*) FROM mc_proof") { it.getLong(0) }.single())
        assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
    }

    @Test
    fun identicalBindingIsANoopAndOnlyProvenRootsCount() {
        val key = id()
        val a = extracted(false, key)
        confirm(a)
        val ref = a.evidence.single()
        val p = scope.projectId
        val before = epoch
        gate.write {
            db.bindMemorySource(
                ref.docId,
                p,
                listOf("封面", "🔭记录。星河项目决定周五上线。"),
                key,
                ref.eventTimeMs,
                ref.precision,
                ref.timeZone,
            )
        }
        assertEquals(before, epoch)
        assertNotNull(read(a))
        val unknown =
            gate.write {
                db.insertDocument("unknown", "title", "note", listOf("周五"))
                db.bindMemorySource("unknown", p, listOf("周五"))
                db.memoryEvidence(p, "unknown", TextRange(1, 0, 2))!!
            }
        assertEquals(1, db.independentRoots(p, listOf(ref, ref, unknown)))
        assertEquals(0, db.independentRoots(p, listOf(unknown, ref.copy(digest = "invalid"))))
        gate.write { db.blockMemorySource(p, ref.docId, true) }
        assertEquals(0, db.independentRoots(p, listOf(ref)))
        val duplicate =
            gate.write {
                db.insertDocument("dup", "title", "note", listOf("周五"))
                db.bindMemorySource("dup", p, listOf("周五"), key)
                db.memoryEvidence(p, "dup", TextRange(1, 0, 2))
            }
        assertNull(duplicate)
    }
}
