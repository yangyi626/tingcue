// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real extractor, SQLite store, read gates and prepared PCM cache. No model or audio device. */
class LiveMemoryIntegrationTest {
    private fun id() = UUID.randomUUID().toString()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "live-${id()}.db"
    private val db = Library(context, name)
    private val gate = db.epochs
    private lateinit var scope: ProjectScope
    private val store = SqlMemoryStore(gate, MemoryAuthority(
        id(),
        { s, _, _ -> s.role == "owner" && s.projectId == scope.projectId },
        { p -> scope.copy(use = MemoryUse.HISTORY).takeIf { it.projectId == p } },
        { fact, quotes -> quotes.all { fact.value in it } },
        { _, quotes -> quotes.all { "改到" in it } },
    ))
    private val question = "星河项目什么时候上线？"
    private val old = "星河项目决定周五上线。"
    private val replacement = "星河项目上线日改到下周一。"
    private val voice = PreparedVoice()

    @Before
    fun setup() {
        val project = gate.write { db.newMemoryProject("星河") }
        scope = ProjectScope(project, "星河", MemoryScene.DISCUSSION, MemoryLanguage.ZH,
            "owner", MemoryUse.EXTRACT)
        db.live.configure(store, scope.copy(use = MemoryUse.LIVE), Long.MAX_VALUE)
        db.live.onChange = { voice.clear() }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private fun insert(line: String, date: Long, origin: String = id()): FactRevision {
        val doc = id()
        val ref = gate.write {
            db.insertDocument(doc, "sample", "note", listOf(line))
            db.bindMemorySource(doc, scope.projectId, listOf(line), origin, date,
                TimePrecision.MINUTE, "Asia/Shanghai")
            db.memoryEvidence(scope.projectId, doc, TextRange(1, 0, line.length))!!
        }
        val fact = GroundedFactExtractor { _, e -> line.takeIf { e == ref } }
            .drafts(scope, ref, line).single()
        val receipt = store.propose(scope, fact, id(), gate.currentEpoch(scope.projectId))
        assertTrue(receipt.toString(), receipt is DraftResult.Stored)
        if ((receipt as DraftResult.Stored).outcome != DraftOutcome.SKIPPED) {
            val result = store.apply(MemoryReview(id(), scope.projectId, fact.factId, 1, ReviewAction.CONFIRM))
            assertTrue(result.toString(), result is ReviewResult.Applied)
        }
        return fact
    }

    private fun index(pin: String = ""): RecallIndex {
        val frame = db.live.frame
        val prepared = requireNotNull(db.live.prepare(frame, pin))
        assertTrue(db.live.publish(frame, prepared))
        return prepared
    }

    private fun turn() = LiveTurn(db.live.frame, SystemClock.elapsedRealtime())

    @Test
    fun sevenGatesRejectWithdrawnEvidenceAndPendingAudio() {
        val a = insert(old, 1797814800000)
        val pin = a.evidence.single().docId
        val prepared = index(pin)
        val excerpt = prepared.snapshot.evidence.single()
        val quote = db.pinnedQuotes(pin, "zh").single()
        assertEquals(old, db.search(question, "", pin).single().text)
        assertEquals(old, db.recent().single().text)
        assertEquals(old, prepared.preparation(System.currentTimeMillis()).single().sentence)
        assertEquals(old, quote.line.answer)
        assertEquals(1, voice.warmQuotes(voice.reserveQuote()!!, listOf(quote.ticket), listOf(quote)) {
            _, _ -> ByteArray(4800) { 1 }
        })
        val ticket = turn()
        val hits = ticket.search(question)
        assertEquals(old, hits.single().text)
        val offered = voice.eligible(hits, question)
        assertNotNull(voice.match(old, offered))

        val b = insert(replacement, 1797901200000)
        val now = System.currentTimeMillis()
        assertTrue(db.pinnedQuotes(pin, "zh").isEmpty())
        assertTrue(db.search(question, "", pin).isEmpty())
        assertEquals(replacement, db.recent().single().text)
        assertTrue(prepared.preparation(now).isEmpty())
        assertFalse(prepared.quote(excerpt, now))
        assertFalse(ticket.claim())
        assertNull(voice.match(old, offered))
        assertTrue(offered.single().withdrawn)
        index()
        val updated = turn()
        assertEquals(replacement, updated.search(question).single().text)
        assertTrue(updated.search("更正为周三").isEmpty())
        assertTrue(updated.claim())
        assertFalse(updated.claim())
        val revoked = store.apply(MemoryReview(id(), scope.projectId, b.factId, 2, ReviewAction.REVOKE))
        assertTrue(revoked.toString(), revoked is ReviewResult.Applied)
        assertFalse(updated.current())
        assertTrue(db.recent().isEmpty())
        assertTrue(db.search(question, "").isEmpty())
        assertTrue(db.pinnedQuotes(pin, "zh").isEmpty())
        assertTrue(index().snapshot.evidence.isEmpty())
    }

    @Test
    fun sixArrivalOrdersDoNotReactivateAnEarlierSource() {
        for (order in listOf("012", "021", "102", "120", "201", "210")) {
            val project = gate.write { db.newMemoryProject("星河") }
            scope = scope.copy(projectId = project)
            db.live.configure(store, scope.copy(use = MemoryUse.LIVE), Long.MAX_VALUE)
            val root = id()
            for (key in order) {
                if (key == '1') insert(replacement, 1797901200000)
                else insert(old, 1797814800000, root)
            }
            assertEquals(order, 2, db.independentRoots(project))
            assertEquals(order, listOf(replacement), db.search(question, "").map { it.text })
        }
    }

    @Test
    fun absentOrWithdrawnProjectFactRequiresVerification() {
        val missing = LiveTurn(db.live.frame, SystemClock.elapsedRealtime(), index())
        assertNotNull(missing.clarification(question, "zh"))
        assertNull(missing.clarification("你好。", "zh"))
        val row = insert(old, 1797814800000)
        val active = LiveTurn(db.live.frame, SystemClock.elapsedRealtime(), index())
        val refs = active.search(question)
        assertEquals(old, refs.single().text)
        val evidence = cueEvidence(question, "discussion", "", "", "", refs, 0, PersonalContext())
        val citation = requireNotNull(Citation.select(evidence.input, refs, old, old, "zh", 0))
        assertNull(active.clarification(question, "zh", citation, refs, old))
        assertNotNull(active.clarification(question, "zh", citation, refs, replacement))
        assertNotNull(active.clarification(question, "zh", null, refs, old))
        assertNotNull(active.clarification(question, "zh", citation, emptyList(), old))
        val stale = citation.copy(source = citation.source.copy(updated = citation.source.updated + 1))
        assertNotNull(active.clarification(question, "zh", stale, listOf(stale.source), old))
        assertNotNull(active.clarification("Who is in charge?", "en"))
        assertTrue(store.apply(MemoryReview(id(), scope.projectId, row.factId, 2, ReviewAction.REVOKE))
            is ReviewResult.Applied)
        assertFalse(active.claim())
        val removed = LiveTurn(db.live.frame, SystemClock.elapsedRealtime(), index())
        assertTrue(removed.search(question).isEmpty())
        assertNotNull(removed.clarification(question, "zh"))
    }

    @Test
    fun conflictHasNoCurrentReferenceOrDefinitiveDate() {
        insert(old, 1797814800000)
        insert(replacement, 1797814800000)
        val conflict = index()
        assertEquals(MemoryError.CONFLICT, conflict.reason)
        assertTrue(db.search(question, "").isEmpty())
        val live = LiveTurn(db.live.frame, SystemClock.elapsedRealtime(), conflict)
        assertEquals("我先核对项目记录，再确认。", live.clarification(question, "zh"))
        assertNull(live.clarification("先改到明天下午", "zh"))
        assertNull(live.clarification("你好。", "zh"))
    }

    @Test
    fun rollbackAndPermissionChangesRequireFreshTickets() {
        insert(old, 1797814800000)
        val first = index()
        val unpublished = db.live.prepare(db.live.frame, "")!!
        val stale = turn()
        assertEquals(old, stale.search(question).single().text)
        val epoch = gate.currentEpoch(scope.projectId)
        assertTrue(runCatching {
            gate.write {
                assertFalse(stale.current())
                db.renameMemoryProject(scope.projectId, "北辰")
                error("interrupt")
            }
        }.isFailure)
        assertEquals(epoch, gate.currentEpoch(scope.projectId))
        assertFalse(first.valid(System.currentTimeMillis()))
        assertFalse(unpublished.valid(System.currentTimeMillis()))
        assertFalse(db.live.publish(db.live.frame, unpublished))
        assertFalse(stale.claim())
        index()
        val after = turn()
        assertEquals(old, after.search(question).single().text)
        db.live.configure(null, null, 0L)
        assertFalse(after.current())
        assertTrue(db.recent().isEmpty())
        assertTrue(db.search(question, "").isEmpty())
    }
}
