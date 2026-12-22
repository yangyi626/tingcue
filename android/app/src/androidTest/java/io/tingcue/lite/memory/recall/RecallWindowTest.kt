// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class RecallWindowTest {
    private val scope = ProjectScope("p", "星河", MemoryScene.DISCUSSION, MemoryLanguage.ZH,
        "owner", MemoryUse.LIVE, "d")
    private val old = MemoryExcerpt(MemoryVersion("f", 1),
        EvidenceRef("root", "d", 1, 100, text = TextRange(1, 0, 7)), "上线日为周五。")
    private val new = MemoryExcerpt(MemoryVersion("f", 2),
        old.source.copy(sourceVersion = 2), "上线日为周一。")
    private val window = RecallWindow()
    private val allow = MemoryPolicy { _, _, _ , _ -> MemoryDecision.Allow }
    private val deny = MemoryPolicy { _, _, _ , _ -> MemoryDecision.Deny(MemoryError.REVOKED) }

    private fun row(e: MemoryExcerpt, status: FactStatus = FactStatus.ACTIVE) =
        FactRevision(e.fact.id, e.fact.revision, "p", FactKind.DATE, "星河", "上线日",
            e.sentence.substring(4, 6), null, false, false, null, 9000, status, listOf(e.source))

    private fun prepare(
        epoch: Long = 1, e: MemoryExcerpt = old, facts: List<FactRevision> = listOf(row(e)),
        policy: MemoryPolicy = allow, target: ProjectScope = scope,
    ) = RecallIndex.prepare(target, epoch, 100, 10000, facts, listOf(e), policy) { ref ->
        listOf(old, new).firstOrNull { it.source == ref }?.sentence
    }

    private fun start() : RecallTurn {
        val slot = window.reset(scope, 1)
        assertTrue(window.publish(slot, prepare(), 101))
        return checkNotNull(window.begin(1000, 101))
    }

    @Test fun sevenEntrancesRejectReplacedAndDisabledMaterial() {
        for (status in listOf(FactStatus.SUPERSEDED, FactStatus.DISABLED, FactStatus.REVOKED)) {
            val turn = start()
            val before = turn.index.snapshot
            val slot = window.reset(scope, 2)
            val history = row(old, status)
            val changed = status == FactStatus.SUPERSEDED
            val next = if (changed) prepare(2, new, listOf(history, row(new)))
                else prepare(2, facts = listOf(history))
            assertTrue(window.publish(slot, next, 102))
            val current = window.begin(1100, 103)
            assertTrue(turn.index.pinned(103).isEmpty())
            assertTrue(turn.index.recent(103).isEmpty())
            assertTrue(turn.index.preparation(103).isEmpty())
            assertTrue(turn.index.select(before, "上线日", 1, 103).isEmpty())
            assertFalse(turn.index.quote(old, 103))
            val expected = if (changed) listOf(new) else emptyList()
            assertEquals(expected, next.pinned(103))
            assertEquals(expected, next.select(next.snapshot, "上线日", 2, 103))
            assertEquals(expected, next.recent(103))
            assertEquals(expected, next.preparation(103))
            assertFalse(next.quote(old, 103))
            assertEquals(changed, next.quote(new, 103))
            assertFalse(turn.canSubmit(103, 1100))
            assertFalse(turn.claimPlayback(103, 1100))
            assertFalse(turn.current(103))
            assertTrue(next.select(before, "上线日", 2, 103).isEmpty())
            assertEquals(changed, current?.current(103) == true)
            assertTrue(history.visibleForReview(scope.copy(use = MemoryUse.HISTORY), 2, 103, allow))
            assertFalse(history.visibleForReview(scope.copy(use = MemoryUse.HISTORY), 2, 103, deny))
            assertFalse(history.visibleForReview(scope, 2, 103, allow))
            println("$status pin/search/recent/preparation=$expected oldQuote/submit/play=false history=true")
        }
    }

    @Test fun failClosedOnConflictUnmappedRangesAndInvalidGrants() {
        val conflict = prepare(facts = listOf(row(old), row(new).copy(factId = "another")))
        assertEquals(MemoryError.CONFLICT, conflict.reason)
        assertTrue(conflict.recent(101).isEmpty())
        assertEquals(MemoryError.CONFLICT, prepare(facts = listOf(row(old, FactStatus.CONFLICT))).reason)
        val overlap = row(new, FactStatus.REVOKED).copy(evidence = listOf(old.source.copy(text = TextRange(1, 4, 1))))
        val blocked = listOf(
            prepare(facts = listOf(row(old), overlap)), prepare(policy = deny),
            prepare(facts = listOf(row(old).copy(projectId = "other"))),
            prepare(facts = listOf(row(old).copy(tentative = true))),
            prepare(facts = listOf(row(old).copy(validFromMs = 101))),
            prepare(facts = listOf(row(old).copy(validUntilMs = 100))),
            prepare(e = old.copy(sentence = "上线日为周五。并附旧承诺。")),
            prepare(e = old.copy(source = new.source), facts = listOf(row(old))),
            prepare(target = scope.copy(projectId = "bad id")),
        )
        for (index in blocked) assertTrue(index.preparation(101).isEmpty())
        val ok = prepare()
        assertTrue(ok.select(ok.snapshot, "上线日", 2, 101).isEmpty())
        assertTrue(ok.select(ok.snapshot, "上线日", 1, 9000).isEmpty())
        assertTrue(ok.select(ok.snapshot, "预算", 1, 101).isEmpty())
    }

    @Test fun delayedGenerationSynthesisQueueAndArchiveCannotCrossRevocation() {
        for (stage in listOf("generation", "synthesis", "queued", "playing", "archive")) {
            val turn = start()
            assertTrue(turn.canSubmit(102, 1001))
            if (stage == "playing") assertTrue(turn.claimPlayback(102, 1001))
            val waiting = CountDownLatch(1)
            val resume = CountDownLatch(1)
            var accepted = true
            val callback = thread {
                waiting.countDown()
                resume.await()
                accepted = when (stage) {
                    "generation", "synthesis" -> turn.canSubmit(103, 1002)
                    "queued" -> turn.claimPlayback(103, 1002)
                    else -> turn.current(103)
                }
            }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            window.stop()
            resume.countDown()
            callback.join(2000)
            assertFalse(callback.isAlive)
            assertFalse(stage, accepted)
            println("revoked at $stage accepted=$accepted")
        }
    }

    @Test fun writeFenceSurvivesDelayedPublishCommitRollbackAndRestart() {
        var notified = 0
        val live = RecallWindow { notified++ }
        assertNull(live.begin(1000, 100))
        val first = live.reset(scope, 1)
        assertTrue(live.publish(first, prepare(), 100))
        val oldTurn = checkNotNull(live.begin(1000, 100))
        val pause = checkNotNull(live.pause())
        assertEquals(1, notified)
        assertFalse(oldTurn.current(101))
        assertNull(live.resume(pause, null))
        assertNull(live.resume(pause, 0))
        assertFalse(live.publish(first, prepare(), 101))
        assertNull(live.begin(1001, 101))
        val rolledBack = checkNotNull(live.resume(pause, 1))
        assertFalse(live.publish(first, prepare(), 101))
        assertTrue(live.publish(rolledBack, prepare(), 101))
        assertFalse(oldTurn.current(101))
        assertNotNull(live.begin(1002, 102))
        val committing = checkNotNull(live.pause())
        val committed = checkNotNull(live.resume(committing, 2))
        assertNull(live.resume(committing, 3))
        assertFalse(live.publish(committed, prepare(), 102))
        assertTrue(live.publish(committed, prepare(2, new), 102))
        val playing = checkNotNull(live.begin(1003, 103))
        assertTrue(playing.claimPlayback(103, 1003))
        val stale = checkNotNull(live.pause())
        live.stop()
        assertNull(live.resume(stale, 3))
        assertFalse(playing.current(104))
        assertEquals(4, notified)
        assertNull(RecallWindow().begin(1004, 104))
    }

    @Test fun approvedDraftReusesItsVerifiedSentenceButCannotResurrectAnotherFact() {
        val approved = old.copy(fact = MemoryVersion("f", 2))
        val draft = row(old, FactStatus.DRAFT)
        val head = row(approved).copy(predecessor = old.fact)
        val promoted = prepare(e = approved, facts = listOf(head, draft))
        assertEquals(listOf(approved), promoted.preparation(101))
        assertFalse(promoted.quote(old, 101))
        // A higher, inactive head must also block an older ACTIVE snapshot on a different span.
        val disabled = row(new, FactStatus.DISABLED)
        assertTrue(prepare(facts = listOf(disabled, row(old))).recent(101).isEmpty())
        val retired = row(old, FactStatus.SUPERSEDED).copy(factId = "other")
        for (blocked in listOf(
            retired,
            retired.copy(evidence = listOf(old.source.copy(docId = "md-copy"))),
            retired.copy(evidence = listOf(old.source.copy(text = TextRange(1, 6, 5)))),
            retired.copy(evidence = listOf(old.source.copy(text = null, turn = MemoryVersion("t", 1)))),
            draft.copy(factId = "different"),
        )) {
            assertTrue(prepare(e = approved, facts = listOf(draft, head, blocked)).recent(101).isEmpty())
        }
        val copied = new.copy(sentence = old.sentence)
        val repeated = RecallIndex.prepare(scope, 1, 100, 1000,
            listOf(retired, row(copied)), listOf(copied), allow) { old.sentence }
        assertTrue(repeated.preparation(101).isEmpty())
        val adjacent = retired.copy(evidence = listOf(old.source.copy(text = TextRange(1, 7, 4))))
        assertEquals(listOf(approved),
            prepare(e = approved, facts = listOf(adjacent, draft, head)).recent(101))
        assertTrue(prepare(e = approved, facts = listOf(draft, head, head.copy(status = FactStatus.REVOKED)))
            .preparation(101).isEmpty())
    }

    @Test fun neverReadDeniedOrRevokedTextEvenForHistoricalComparison() {
        val reads = mutableListOf<EvidenceRef>()
        fun lookup(prior: FactRevision, policy: MemoryPolicy, head: FactRevision = row(new)): RecallIndex {
            reads.clear()
            return RecallIndex.prepare(scope, 2, 100, 1000, listOf(prior, head), listOf(new), policy) {
                reads.add(it)
                if (it == new.source) new.sentence else old.sentence
            }
        }
        val prior = row(old, FactStatus.SUPERSEDED)
        val oldOnly = MemoryPolicy { _, ref, _, _ ->
            if (ref == old.source) MemoryDecision.Allow else MemoryDecision.Deny(MemoryError.DENIED)
        }
        val newOnly = MemoryPolicy { _, ref, _, _ ->
            if (ref == new.source) MemoryDecision.Allow else MemoryDecision.Deny(MemoryError.DENIED)
        }
        for (policy in listOf(oldOnly, newOnly, deny)) {
            assertTrue(lookup(prior, policy).recent(101).isEmpty())
            assertTrue(reads.toString(), reads.isEmpty())
        }
        for (status in listOf(FactStatus.REVOKED, FactStatus.REJECTED, FactStatus.DISABLED)) {
            assertTrue(lookup(prior.copy(status = status), allow).recent(101).isEmpty())
            assertTrue(reads.isEmpty())
        }
        assertTrue(lookup(prior, allow, row(new).copy(projectId = "other")).recent(101).isEmpty())
        assertTrue(reads.isEmpty())
        assertEquals(listOf(new), lookup(prior.copy(projectId = "other"), allow).recent(101))
        assertEquals(listOf(new.source), reads)
    }

    @Test fun mergedActiveHeadKeepsOriginalEvidenceWithoutOpeningOldRevision() {
        val merged = old.copy(fact = MemoryVersion("f", 2))
        val added = old.source.copy(docId = "extra", rootId = "independent")
        val head = row(merged).copy(predecessor = old.fact, evidence = listOf(old.source, added))
        val result = prepare(e = merged, facts = listOf(row(old), head))
        assertEquals(listOf(merged), result.recent(101))
        assertFalse(result.quote(old, 101))
        val changed = head.copy(value = "周三")
        assertTrue(prepare(e = merged, facts = listOf(row(old), changed)).recent(101).isEmpty())
    }

    @Test fun oneWinnerAcrossFreshCachedAndPendingSynthesis() {
        val turn = start()
        val release = CountDownLatch(1)
        val won = java.util.concurrent.atomic.AtomicInteger()
        val jobs = List(3) {
            thread {
                release.await()
                if (turn.claimPlayback(103, 2000)) won.incrementAndGet()
            }
        }
        release.countDown()
        jobs.forEach { it.join(2000) }
        assertEquals(1, won.get())
    }

    @Test fun budgetSkipsWholeSentenceAndDeduplicatesRoots() {
        val items = (0..5).map { n ->
            val sentence = "🚀".repeat(if (n == 0) 1201 else 400)
            MemoryExcerpt(MemoryVersion("f$n", 1),
                old.source.copy(rootId = "r${n / 2}", docId = "d$n", text = TextRange(1, 0, sentence.length)),
                sentence)
        }
        val facts = items.map { row(it).copy(subject = it.fact.id, value = it.sentence) }
        val index = RecallIndex.prepare(scope, 1, 100, 1000, facts, items, allow) { ref ->
            items.single { it.source == ref }.sentence
        }
        assertEquals(listOf(items[1], items[2], items[4]), index.preparation(101))
    }

    @Test fun publisherRacesWriter() {
        repeat(100) {
            val ticket = window.reset(scope, 1)
            val index = prepare()
            val release = CountDownLatch(1)
            val publisher = thread {
                release.await()
                window.publish(ticket, index, 101)
            }
            release.countDown()
            val p = checkNotNull(window.pause())
            publisher.join(2000)
            assertFalse(publisher.isAlive)
            assertNull(window.begin(1000, 101))
            assertFalse(window.publish(ticket, index, 101))
            assertNotNull(window.resume(p, 2))
            assertNull(window.begin(1001, 101))
        }
    }

    @Test fun stalePublicationSwitchTurnAndDeadline() {
        val stale = window.reset(scope, 1)
        val other = window.reset(scope.copy(projectId = "q"), 1)
        assertFalse(window.publish(stale, prepare(), 101))
        assertFalse(window.publish(other, prepare(), 101))
        assertNull(window.begin(1000, 101))
        val first = start()
        val second = checkNotNull(window.begin(1100, 102))
        assertFalse(first.current(102))
        assertFalse(second.claimPlayback(102, 1099))
        assertTrue(second.claimPlayback(102, 3100))
        assertFalse(second.claimPlayback(102, 3100))
        assertTrue(second.current(103))
        assertFalse(second.current(9000))
        val late = checkNotNull(window.begin(2000, 102))
        assertFalse(late.canSubmit(102, 4001))
        assertFalse(late.claimPlayback(102, 4001))
        window.reset(scope.copy(language = MemoryLanguage.EN), 1)
        assertFalse(late.current(103))
    }
}
