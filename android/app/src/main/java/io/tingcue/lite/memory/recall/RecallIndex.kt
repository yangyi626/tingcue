// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.concurrent.atomic.AtomicBoolean

private val recallId = Regex("[A-Za-z0-9_-]{1,96}")

/** Review only. Neither the resulting card nor the historical text belongs in live search. */
internal fun FactRevision.visibleForReview(
    scope: ProjectScope, epoch: Long, nowMs: Long, policy: MemoryPolicy,
) = scope.use == MemoryUse.HISTORY && scope.projectId == projectId &&
    recallId.matches(projectId) && recallId.matches(factId) && scope.role.isNotBlank() &&
    evidence.all { policy.check(scope, it, epoch, nowMs) == MemoryDecision.Allow }

private fun EvidenceRef.overlaps(other: EvidenceRef): Boolean {
    // Offsets cannot be compared across exports of one meeting. Fail closed on sibling copies.
    if (docId != other.docId) return rootId == other.rootId
    if (sourceVersion != other.sourceVersion) return true // compare verified sentences instead
    val a = text
    val b = other.text
    val x = audio
    val y = other.audio
    if (turn != null && turn.id == other.turn?.id) return true
    if (x != null && y != null && x.recordingId == y.recordingId &&
        x.startSample < y.endSample && y.startSample < x.endSample) return true
    if (a != null && b != null)
        return a.page == b.page && a.offset < b.offset + b.length && b.offset < a.offset + a.length
    return true // No reliable separation within this revision.
}

private fun FactRevision.sameValue(other: FactRevision) =
    projectId == other.projectId && kind == other.kind &&
        subject == other.subject && predicate == other.predicate &&
        value == other.value && unit == other.unit && negated == other.negated

private fun FactRevision.promotedTo(head: FactRevision) =
    factId == head.factId && revision < head.revision && sameValue(head) &&
        (status == FactStatus.DRAFT || status == FactStatus.ACTIVE || status == FactStatus.CONFLICT)

/** Proof for one exact candidate, built only from the trusted, complete project history. */
private class EvidenceContinuity(
    private val head: FactRevision,
    private val ref: EvidenceRef,
    private val chains: Map<String, List<FactRevision>>,
    nowMs: Long,
) {
    // A merge links to the old ACTIVE version, not its subsequent SUPERSEDED head.
    private val carried = head.predecessor?.let { link ->
        val chain = chains[link.id] ?: return@let null
        val prior = chain.singleOrNull { it.revision == link.revision } ?: return@let null
        val last = chain.maxBy { it.revision }
        prior.takeIf {
            prior.factId != head.factId && prior.status == FactStatus.ACTIVE && !prior.tentative &&
                prior.sameValue(head) && ref in prior.evidence &&
                (prior.validFromMs == null || prior.validFromMs <= nowMs) &&
                (prior.validUntilMs == null || nowMs < prior.validUntilMs) &&
                last.status == FactStatus.SUPERSEDED && last.revision == prior.revision + 1 &&
                last.sameValue(prior) && ref in last.evidence &&
                head.evidence.containsAll(prior.evidence) &&
                head.evidence.any { added -> prior.evidence.none { it.rootId == added.rootId } }
        }
    }

    fun preserves(prior: FactRevision, span: EvidenceRef): Boolean {
        if (span == ref) {
            if (prior.promotedTo(head)) return true
            val old = carried ?: return false
            return prior === old || prior.promotedTo(old) ||
                (prior.factId == old.factId && prior.revision == old.revision + 1 &&
                    prior.status == FactStatus.SUPERSEDED)
        }
        // SKIPPED is a terminal first revision of a different document. It grants no access
        // to the copy. Only ignore its overlap against the exact linked original.
        if (prior.status != FactStatus.SUPERSEDED || prior.revision != 1L ||
            chains[prior.factId]?.size != 1 || prior.evidence.size != 1 ||
            !prior.sameValue(head) || span.rootId != ref.rootId || span.docId == ref.docId) return false
        val link = prior.predecessor ?: return false
        return (link.id == head.factId && link.revision == head.revision) ||
            (carried != null && link.id == carried.factId && link.revision == carried.revision)
    }
}

/** Frozen in prepare's worker. No store, permission callback or lazy loading survives publication. */
internal class RecallIndex private constructor(
    val snapshot: MemorySnapshot,
    val reason: MemoryError?,
    private val builtAt: Long,
    private val tokens: Map<MemoryExcerpt, RecallTerms> = emptyMap(),
    private val lifetime: AtomicBoolean? = null,
) : SnapshotLookup {
    private val revoked = AtomicBoolean()

    fun revoke() = revoked.set(true)

    // Pre-meeting projections also expire on a write, even if never published to a turn.
    fun within(alive: AtomicBoolean): RecallIndex {
        check(lifetime == null && !revoked.get())
        return RecallIndex(snapshot, reason, builtAt, tokens, alive)
    }

    fun belongsTo(alive: AtomicBoolean) = lifetime === alive

    fun valid(nowMs: Long) = !revoked.get() && lifetime?.get() != false &&
        nowMs >= builtAt && nowMs < snapshot.expiresAtMs

    fun preparation(nowMs: Long) = if (valid(nowMs)) snapshot.evidence else emptyList()

    fun pinned(nowMs: Long) = preparation(nowMs).filter { it.source.docId == snapshot.scope.pinnedDocId }

    fun recent(nowMs: Long) = preparation(nowMs).sortedByDescending { it.source.eventTimeMs }

    fun quote(excerpt: MemoryExcerpt, nowMs: Long) = excerpt in preparation(nowMs)

    override fun select(
        snapshot: MemorySnapshot, query: String, epoch: Long, nowMs: Long,
    ): List<MemoryExcerpt> {
        val start = System.nanoTime()
        if (snapshot !== this.snapshot || epoch != snapshot.epoch || !valid(nowMs) ||
            suppressPrior(query)) return emptyList()
        val words = RecallTerms.query(query, snapshot.scope.displayName)
        return snapshot.evidence.map { it to tokens.getValue(it).score(words) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .map { it.first }
            // Independent sources for one reviewed revision can corroborate one another.
            // Different matching facts require clarification, never insertion-order selection.
            .takeIf { hits -> hits.isNotEmpty() && hits.all { it.fact == hits.first().fact } }
            ?.takeIf {
                valid(nowMs) && System.nanoTime() - start <= MemoryContract.SEMANTIC_MS * 1_000_000L
            }.orEmpty()
    }

    companion object {
        // A correction need not be sufficiently unambiguous to *answer* the new date. It can
        // still veto old evidence. Apply the same veto before previous/pinned/cache fallbacks.
        private val correction = Regex(
            """改到|改成|改为|改期|更正为|调整至|调整为|推迟到|延期至|提前到|取消|撤回|""" +
                """\b(?:moved to|rescheduled (?:for|to)|postponed to|changed to|cancelled|canceled|now due)\b""",
            RegexOption.IGNORE_CASE,
        )

        fun suppressPrior(query: String) =
            query.length > 2400 || query.isBlank() || correction.containsMatchIn(query)

        /**
         * Worker only. Supply the complete scoped revision slice (including conflicts and retired
         * spans), and ranked, grounded excerpts from the same transaction. readSentence must
         * resolve an exact, independently verified whole sentence or return null. Never pass
         * arbitrary chunk text, a model paraphrase, or the candidate itself as verification.
         */
        fun prepare(
            scope: ProjectScope, epoch: Long, nowMs: Long, expiresAtMs: Long,
            facts: List<FactRevision>, candidates: List<MemoryExcerpt>, policy: MemoryPolicy,
            readSentence: (EvidenceRef) -> String?,
        ): RecallIndex {
            require(scope.use == MemoryUse.LIVE)
            fun empty(reason: MemoryError) = RecallIndex(
                MemorySnapshot(scope, epoch, expiresAtMs, emptyList()), reason, nowMs,
            )
            if (!recallId.matches(scope.projectId) || scope.role.isBlank() || epoch < 0)
                return empty(MemoryError.WRONG_SCOPE)
            if (expiresAtMs <= nowMs) return empty(MemoryError.EXPIRED)
            val rows = facts.filter { it.projectId == scope.projectId }
            // Revisions are append-only. A disabled/expired head never falls back to a prior
            // active row, even when that older row still has its original historical status.
            val chains = rows.groupBy { it.factId }
            if (chains.values.any { chain -> chain.distinctBy { it.revision }.size != chain.size })
                return empty(MemoryError.CONFLICT)
            val heads = chains.values.map { chain -> chain.maxBy { it.revision } }
            val applicable = heads.filter {
                (it.validFromMs == null || it.validFromMs <= nowMs) &&
                    (it.validUntilMs == null || nowMs < it.validUntilMs)
            }
            val active = applicable.filter { it.status == FactStatus.ACTIVE && !it.tentative }
            // Even a non-selected competing row prevents a deterministic answer.
            if (applicable.any { it.status == FactStatus.CONFLICT } ||
                active.mapNotNull { it.predecessor }.any { previous ->
                    active.any { it.factId == previous.id && it.revision == previous.revision }
                } ||
                active.distinctBy { it.subject to it.predicate }.size != active.size)
                return empty(MemoryError.CONFLICT)

            val allowed = active.associateBy { MemoryVersion(it.factId, it.revision) }
            val excluded = rows.filterNot { it in active }
            val unreadable = rows.filter {
                it.status == FactStatus.REVOKED || it.status == FactStatus.DISABLED ||
                    it.status == FactStatus.REJECTED
            }.flatMap { it.evidence }.toSet()
            fun readable(ref: EvidenceRef) = ref !in unreadable &&
                policy.check(scope, ref, epoch, nowMs) == MemoryDecision.Allow
            var expiry = heads.mapNotNull { it.validFromMs }.filter { it > nowMs }
                .minOrNull()?.coerceAtMost(expiresAtMs) ?: expiresAtMs
            val kept = mutableListOf<MemoryExcerpt>()
            var remaining = MemoryContract.MAX_CODE_POINTS
            for (item in candidates) {
                val fact = allowed[item.fact] ?: continue
                val ref = item.source
                if (!recallId.matches(fact.factId) || ref !in fact.evidence || !readable(ref)) continue
                val continuity = EvidenceContinuity(fact, ref, chains, nowMs)
                if (excluded.any { prior ->
                        prior.evidence.any { span ->
                            if (ref.docId == span.docId && ref.sourceVersion != span.sourceVersion) {
                                // A corrected source can move the same retired sentence. Only
                                // permit a verified replacement if both full spans are available.
                                val retired = if (readable(span)) readSentence(span) else null
                                retired.isNullOrBlank() || item.sentence.contains(retired)
                            } else ref.overlaps(span) && !continuity.preserves(prior, span)
                        }
                    } ||
                    kept.any { it.fact == item.fact || it.source.rootId == ref.rootId }) continue
                val text = item.sentence
                if (text.isBlank() || text.length > remaining * 2 ||
                    (ref.text != null && ref.text.length != text.length) ||
                    readSentence(ref) != text) continue
                val count = text.codePointCount(0, text.length)
                if (count > remaining) continue
                kept.add(item)
                remaining -= count
                fact.validUntilMs?.let { expiry = minOf(expiry, it) }
                if (kept.size == MemoryContract.MAX_EVIDENCE) break
            }
            return RecallIndex(MemorySnapshot(scope, epoch, expiry, kept),
                if (kept.isEmpty()) MemoryError.MISSING else null, nowMs,
                kept.associateWith { RecallTerms.evidence(it.sentence, allowed.getValue(it.fact).kind) })
        }
    }
}
