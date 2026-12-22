// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

/** Complete, unordered histories shaped like the store's append-only review transactions. */
class RecallHistoryTest {
    private val scope = ProjectScope("p", "项目", MemoryScene.BRIEFING, MemoryLanguage.ZH, "owner", MemoryUse.LIVE)
    private val text = "上线日为周五。"
    private val original = EvidenceRef("meeting", "record", 1, 10, text = TextRange(1, 0, text.length))
    private val duplicate = original.copy(docId = "export")
    private val extra = original.copy(rootId = "another", docId = "independent")
    private val draft = FactRevision("first", 1, "p", FactKind.DATE, "产品", "上线日", "周五", null,
        false, false, null, null, FactStatus.DRAFT, listOf(original))
    private val live = draft.copy(revision = 2, status = FactStatus.ACTIVE)
    private val old = MemoryVersion(live.factId, live.revision)
    private val skipped = draft.copy(factId = "copy", status = FactStatus.SUPERSEDED,
        evidence = listOf(duplicate), predecessor = old)
    private val retired = live.copy(revision = 3, status = FactStatus.SUPERSEDED)
    private val proposal = draft.copy(factId = "second", evidence = listOf(extra), predecessor = old)
    private val merged = proposal.copy(revision = 2, status = FactStatus.ACTIVE,
        evidence = listOf(extra, original))

    private fun excerpt(head: FactRevision, ref: EvidenceRef = original) =
        MemoryExcerpt(MemoryVersion(head.factId, head.revision), ref, text)

    private fun prepare(
        rows: List<FactRevision>, vararg items: MemoryExcerpt, deny: EvidenceRef? = null,
        read: (EvidenceRef) -> String? = { text },
    ) = RecallIndex.prepare(scope, 5, 100, 1000, rows, items.toList(),
        MemoryPolicy { _, ref, _, _ ->
            if (ref == deny) MemoryDecision.Deny(MemoryError.REVOKED) else MemoryDecision.Allow
        }, read)

    @Test fun conflictNeedsAnActiveHeadForTheSameReviewedEvidence() {
        val conflict = live.copy(status = FactStatus.CONFLICT)
        val resolved = live.copy(revision = 3)
        val history = listOf(resolved, draft, conflict)
        val item = excerpt(resolved)
        val before = prepare(listOf(draft, conflict), excerpt(conflict))
        assertEquals(MemoryError.CONFLICT, before.reason)
        assertTrue(before.recent(101).isEmpty())
        val after = prepare(history, excerpt(conflict), item)
        assertEquals(listOf(item), after.preparation(101))
        assertFalse(after.quote(excerpt(conflict), 101))
        assertTrue(prepare(history + conflict.copy(factId = "other"), item).recent(101).isEmpty())
        assertTrue(prepare(history + resolved.copy(revision = 4, status = FactStatus.REVOKED),
            item).recent(101).isEmpty())
    }

    @Test fun skippedSiblingDoesNotInvalidateOriginalOrBecomeAnIndependentSource() {
        val rows = listOf(skipped, live, draft)
        val item = excerpt(live)
        val md = excerpt(skipped, duplicate)
        val reads = mutableListOf<EvidenceRef>()
        val result = prepare(rows, md, item, excerpt(live, duplicate)) {
            reads.add(it)
            text
        }
        assertEquals(listOf(item), result.recent(101))
        assertEquals(listOf(original), reads)
        assertFalse(result.quote(md, 101))
        for (bad in listOf(
            skipped.copy(predecessor = null),
            skipped.copy(predecessor = MemoryVersion("first", 1)),
            skipped.copy(revision = 2),
            skipped.copy(status = FactStatus.REVOKED),
            skipped.copy(value = "周一"),
            skipped.copy(evidence = listOf(original)),
        )) assertTrue(prepare(listOf(live, draft, bad), item).recent(101).isEmpty())
    }

    @Test fun exactMergeCarriesOriginalOnlyUnderNewHead() {
        val history = listOf(proposal, retired, live, merged, draft)
        val keep = excerpt(merged)
        val added = excerpt(merged, extra)
        assertEquals(listOf(keep), prepare(history, keep).preparation(101))
        assertEquals(listOf(added), prepare(history, added).preparation(101))
        val result = prepare(history, excerpt(live), keep, added)
        assertEquals(listOf(keep), result.select(result.snapshot, "交付日期", 5, 101))
        assertFalse(result.quote(excerpt(live), 101))
        assertTrue(prepare(history, keep, deny = original) {
            error("read without permission")
        }.recent(101).isEmpty())
        assertTrue(prepare(history, keep) { "上线日为周一。" }.recent(101).isEmpty())
        assertTrue(prepare(history, keep) { null }.recent(101).isEmpty())
        for (bad in listOf(
            merged.copy(value = "周一"),
            merged.copy(predecessor = null),
            merged.copy(predecessor = MemoryVersion("first", 1)),
            merged.copy(evidence = listOf(original)),
            merged.copy(evidence = listOf(duplicate, original)),
            merged.copy(negated = true),
        )) assertTrue(prepare(history - merged + bad, keep).recent(101).isEmpty())
        for (bad in listOf(FactStatus.DISABLED, FactStatus.REVOKED, FactStatus.REJECTED)) {
            assertTrue(prepare(history - retired + retired.copy(status = bad), keep).recent(101).isEmpty())
        }
        assertTrue(prepare(history - live, keep).recent(101).isEmpty())
        assertTrue(prepare(history - live + live.copy(validUntilMs = 100), keep).recent(101).isEmpty())
        assertTrue(prepare(history - retired + retired.copy(revision = 4), keep).recent(101).isEmpty())
        assertTrue(prepare(history - retired + retired.copy(projectId = "other"), keep).recent(101).isEmpty())
        assertTrue(prepare(history - retired + retired.copy(evidence = listOf(extra)), keep).recent(101).isEmpty())
        assertEquals(listOf(keep), prepare(history + skipped, keep).preparation(101))
        assertTrue(prepare(history + skipped.copy(predecessor = null), keep).recent(101).isEmpty())
    }
}
