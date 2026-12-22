// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Native-only callbacks. No fallback identity, implicit grant, or unvalidated extraction. */
internal class MemoryAuthority(
    val principalId: String,
    val allows: (ProjectScope, EvidenceRef, Long) -> Boolean,
    val reviewScope: (String) -> ProjectScope?,
    val grounded: (FactRevision, List<String>) -> Boolean,
    val correction: (FactRevision, List<String>) -> Boolean,
) {
    init {
        require(principalId.isNotBlank())
    }
}

private val opaque = Regex("[A-Za-z0-9_-]{1,96}")

private fun EvidenceRef.window(): LongRange? {
    val time = eventTimeMs ?: return null
    return when (precision) {
        TimePrecision.UNKNOWN -> null
        TimePrecision.MILLISECOND -> time..time
        TimePrecision.MINUTE -> {
            val start = Math.multiplyExact(Math.floorDiv(time, 60000L), 60000L)
            start..Math.addExact(start, 59999L)
        }
        TimePrecision.DAY -> {
            val zone = ZoneId.of(timeZone ?: return null)
            val date = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
            date.atStartOfDay(zone).toInstant().toEpochMilli() until
                date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        }
    }
}

internal fun FactRevision.latest(): LongRange? {
    val spans = evidence.map { it.window() ?: return null }
    return spans.maxOf { it.first }..spans.maxOf { it.last }
}

// Compare civil dates, not UTC date truncations or the spelling of a relative expression.
// A bare weekday before the meeting day could refer to either week.
private fun FactRevision.calendarDate(): LocalDate? {
    runCatching { LocalDate.parse(value) }
        .getOrNull()
        ?.let {
            return it
        }
    val match = Regex("(下|本)?周([一二三四五六日天])").matchEntire(value) ?: return null
    val weekday = ("一二三四五六日天".indexOf(match.groupValues[2]) + 1).coerceAtMost(7)
    return evidence
        .map {
            val date =
                Instant.ofEpochMilli(it.eventTimeMs ?: return null)
                    .atZone(ZoneId.of(it.timeZone ?: return null))
                    .toLocalDate()
            val shift = weekday - date.dayOfWeek.value
            if (match.groupValues[1].isEmpty() && shift < 0) return null
            date.plusDays(shift.toLong() + if (match.groupValues[1] == "下") 7L else 0L)
        }
        .distinct()
        .singleOrNull()
}

// A withdrawn correction is a high-water mark even after its evidence is erased.
internal fun Library.holdKey(f: FactRevision): String {
    val alias =
        rows("SELECT 1 FROM mc_alias WHERE project=? AND alias=?", f.projectId, f.subject.trim()) {
                true
            }
            .isNotEmpty()
    return learningKey(
        f.kind.name,
        if (alias) "project" else "subject",
        if (alias) "" else f.subject.trim(),
        f.predicate.trim(),
    )
}

internal fun Library.hold(f: FactRevision) {
    exec(
        """INSERT INTO mc_hold VALUES(?,?,?) ON CONFLICT(project,item) DO UPDATE SET through=max(through,excluded.through)""",
        f.projectId,
        holdKey(f),
        (f.latest()?.last ?: Long.MAX_VALUE).toString(),
    )
}

private fun Library.held(f: FactRevision): Boolean {
    val through =
        rows("SELECT through FROM mc_hold WHERE project=? AND item=?", f.projectId, holdKey(f)) {
                it.getLong(0)
            }
            .singleOrNull() ?: return false
    return f.evidence.any { (it.window()?.first ?: Long.MIN_VALUE) <= through }
}

private fun classify(f: FactRevision, old: FactRevision?, correction: Boolean): DraftOutcome {
    if (old == null) return DraftOutcome.CREATED
    if (
        old.status == FactStatus.CONFLICT ||
            f.validFromMs != old.validFromMs ||
            f.validUntilMs != old.validUntilMs
    )
        return DraftOutcome.CONFLICT
    val sameValue =
        if (f.kind == FactKind.DATE) {
            val date = f.calendarDate() ?: return DraftOutcome.CONFLICT
            date == old.calendarDate()
        } else f.value == old.value
    val same = sameValue && f.unit == old.unit && f.negated == old.negated
    if (same)
        return if (f.evidence.all { e -> old.evidence.any { it.rootId == e.rootId } })
            DraftOutcome.SKIPPED
        else DraftOutcome.MERGED
    val before = old.latest() ?: return DraftOutcome.CONFLICT
    val next = f.latest() ?: return DraftOutcome.CONFLICT
    return when {
        next.last < before.first -> DraftOutcome.SKIPPED
        next.first > before.last && correction -> DraftOutcome.REPLACEMENT
        else -> DraftOutcome.CONFLICT
    }
}

private fun digest(f: FactRevision, scope: ProjectScope): String {
    val fields =
        listOf(
            "draft",
            scope.scene.name,
            scope.language.name,
            scope.role,
            scope.pinnedDocId.orEmpty(),
            f.projectId,
            f.factId,
            f.kind.name,
            f.subject,
            f.predicate,
            f.value,
            f.unit.orEmpty(),
            f.negated.toString(),
            f.validFromMs.toString(),
            f.validUntilMs.toString(),
        )
    return learningKey(
        *(fields +
                f.evidence.map {
                    learningKey(
                        it.docId,
                        it.rootId,
                        it.sourceVersion.toString(),
                        it.text.toString(),
                        it.importedAtMs.toString(),
                        it.eventTimeMs.toString(),
                        it.precision.name,
                        it.timeZone.orEmpty(),
                        it.digest.orEmpty(),
                    )
                })
            .toTypedArray()
    )
}

/**
 * Policy checks and resolution are for background snapshot construction, never the audio thread.
 */
internal class SqlMemoryStore(
    private val gate: MemoryEpochs,
    private val authority: MemoryAuthority,
    private val clock: () -> Long = System::currentTimeMillis,
) : MemoryStore, MemoryPolicy {
    private val db = gate.db
    private val principal = authority.principalId

    override fun currentEpoch(projectId: String) = gate.currentEpoch(projectId)

    private fun quote(scope: ProjectScope, e: EvidenceRef, now: Long): String? {
        if (scope.pinnedDocId != null && scope.pinnedDocId != e.docId) return null
        if (!authority.allows(scope, e, now)) return null
        val (ref, q) =
            db.memoryQuote(
                scope.projectId,
                e.docId,
                e.text ?: return null,
                scope.use == MemoryUse.HISTORY,
            ) ?: return null
        return q.takeIf { ref == e }
    }

    private fun quotes(scope: ProjectScope, f: FactRevision, now: Long): List<String>? {
        if (scope.projectId != f.projectId) return null
        return f.evidence.map { quote(scope, it, now) ?: return null }
    }

    private fun validEpoch(scope: ProjectScope, epoch: Long) =
        epoch > 0 &&
            epoch == currentEpoch(scope.projectId) &&
            epoch == db.memoryEpoch(scope.projectId)

    override fun check(
        scope: ProjectScope,
        source: EvidenceRef,
        epoch: Long,
        nowMs: Long,
    ): MemoryDecision =
        synchronized(db) {
            try {
                when {
                    !validEpoch(scope, epoch) -> MemoryDecision.Deny(MemoryError.STALE)
                    quote(scope, source, nowMs) == null -> MemoryDecision.Deny(MemoryError.DENIED)
                    scope.use == MemoryUse.LIVE &&
                        db.rows(
                                """SELECT id,revision FROM mc_proof WHERE doc=? AND version=?""",
                                source.docId,
                                source.sourceVersion.toString(),
                            ) {
                                MemoryVersion(it.getText(0), it.getLong(1))
                            }
                            .none {
                                resolve(scope, it, epoch, nowMs)?.evidence?.contains(source) == true
                            } -> MemoryDecision.Deny(MemoryError.DENIED)
                    else -> MemoryDecision.Allow
                }
            } catch (_: Exception) {
                MemoryDecision.Deny(MemoryError.DENIED)
            }
        }

    override fun resolve(
        scope: ProjectScope,
        fact: MemoryVersion,
        epoch: Long,
        nowMs: Long,
    ): FactRevision? =
        synchronized(db) {
            try {
                if (!validEpoch(scope, epoch)) return null
                if (db.forgotten(fact.id)) return null
                val row = db.factRow(fact.id, fact.revision) ?: return null
                val f = row.fact
                quotes(scope, f, nowMs) ?: return null
                if (scope.use == MemoryUse.HISTORY) return f
                if (
                    !row.head ||
                        f.status != FactStatus.ACTIVE ||
                        (f.validFromMs != null && nowMs < f.validFromMs) ||
                        (f.validUntilMs != null && nowMs >= f.validUntilMs)
                )
                    return null
                f.takeIf { db.overlap(f).singleOrNull()?.version == fact }
            } catch (_: Exception) {
                null
            }
        }

    override fun propose(
        scope: ProjectScope,
        draft: FactRevision,
        requestId: String,
        epoch: Long,
    ): DraftResult {
        val f = draft.copy(evidence = draft.evidence.toList())
        fun fail(e: MemoryError) = DraftResult.Failed(e)
        if (scope.projectId != f.projectId) return fail(MemoryError.WRONG_SCOPE)
        if (scope.use != MemoryUse.EXTRACT) return fail(MemoryError.DENIED)
        if (
            !listOf(f.factId, f.projectId, requestId).all(opaque::matches) ||
                f.status != FactStatus.DRAFT ||
                f.revision != 1L ||
                f.predecessor != null ||
                f.tentative ||
                f.unit?.isBlank() == true ||
                f.evidence.any {
                    (it.eventTimeMs ?: 0L) !in
                        -MemoryContract.MAX_INTEGER..MemoryContract.MAX_INTEGER
                } ||
                f.evidence.distinct().size != f.evidence.size
        )
            return fail(MemoryError.INVALID)
        if (
            f.kind == FactKind.DATE &&
                runCatching { LocalDate.parse(f.value) }.isFailure &&
                f.evidence.any { it.timeZone == null || it.eventTimeMs == null }
        )
            return fail(MemoryError.UNCERTAIN)
        return gate.write {
            val now = clock()
            val q = quotes(scope, f, now) ?: return@write fail(MemoryError.DENIED)
            if (!authority.grounded(f, q)) return@write fail(MemoryError.INVALID)
            if (db.forgotten(f.factId)) return@write fail(MemoryError.REVOKED)
            val payload = digest(f, scope)
            val saved = db.receipt(principal, requestId)
            if (saved != null)
                return@write if (saved.payload != payload) fail(MemoryError.ID_REUSED)
                else
                    DraftResult.Stored(
                        MemoryVersion(saved.id, saved.revision!!),
                        DraftOutcome.valueOf(saved.result!!),
                    )
            if (epoch < 1 || epoch != db.memoryEpoch(scope.projectId))
                return@write fail(MemoryError.STALE)
            if (db.factRow(f.factId) != null) return@write fail(MemoryError.ID_REUSED)
            if (db.held(f)) return@write fail(MemoryError.UNCERTAIN)
            val prior = db.overlap(f)
            if (prior.size > 1) return@write fail(MemoryError.CONFLICT)
            val old = prior.singleOrNull()
            if (old?.status == FactStatus.CONFLICT) return@write fail(MemoryError.CONFLICT)
            if (old != null && quotes(scope, old, now) == null)
                return@write fail(MemoryError.DENIED)
            if (f.kind == FactKind.DATE && f.calendarDate() == null && old == null)
                return@write fail(MemoryError.UNCERTAIN)
            val outcome = classify(f, old, authority.correction(f, q))
            val status =
                if (outcome == DraftOutcome.SKIPPED) FactStatus.SUPERSEDED else FactStatus.DRAFT
            db.appendFact(f.copy(status = status, predecessor = old?.version), outcome)
            db.record(principal, requestId, StoredReceipt(payload, f.factId, 1, outcome.name, null))
            DraftResult.Stored(f.version, outcome)
        }
    }

    /** Background only. Project each side separately after HISTORY checks, candidate first. */
    fun reviewSides(
        scope: ProjectScope,
        target: MemoryVersion,
        epoch: Long,
        nowMs: Long,
    ): List<FactRevision> =
        synchronized(db) {
            if (scope.use != MemoryUse.HISTORY) return emptyList()
            val candidate = resolve(scope, target, epoch, nowMs) ?: return emptyList()
            val before = candidate.predecessor ?: return listOf(candidate)
            val prior = resolve(scope, before, epoch, nowMs) ?: return emptyList()
            listOf(candidate, prior)
        }

    private fun conflictChoice(
        f: FactRevision,
        scope: ProjectScope,
        now: Long,
        confirm: Boolean,
    ): MemoryError? {
        val before = f.predecessor ?: return MemoryError.STALE
        val old = db.factRow(before.id) ?: return MemoryError.STALE
        if (
            old.fact.version != MemoryVersion(before.id, before.revision + 1) ||
                old.fact.status != FactStatus.SUPERSEDED ||
                db.overlap(f).singleOrNull()?.version != f.version
        )
            return MemoryError.STALE
        val original = scope.copy(use = MemoryUse.EXTRACT)
        if (quotes(scope, old.fact, now) == null || quotes(original, old.fact, now) == null)
            return MemoryError.DENIED
        val q = quotes(original, f, now) ?: return MemoryError.DENIED
        if (!confirm) return null
        if (!authority.grounded(f, q) || db.held(f)) return MemoryError.DENIED
        if (
            f.validFromMs != old.fact.validFromMs ||
                f.validUntilMs != old.fact.validUntilMs ||
                (f.kind == FactKind.DATE && (f.calendarDate() == null || f.latest() == null))
        )
            return MemoryError.UNCERTAIN
        return null
    }

    private fun decide(
        request: MemoryReview,
        row: FactRow,
        scope: ProjectScope,
        now: Long,
    ): ReviewResult {
        val f = row.fact
        val stale = ReviewResult.Failed(MemoryError.STALE)
        var evidence = f.evidence
        val status =
            if (
                f.status == FactStatus.CONFLICT &&
                    request.action in setOf(ReviewAction.CONFIRM, ReviewAction.REJECT)
            ) {
                val confirm = request.action == ReviewAction.CONFIRM
                conflictChoice(f, scope, now, confirm)?.let {
                    return ReviewResult.Failed(it)
                }
                if (confirm) FactStatus.ACTIVE else FactStatus.REJECTED
            } else
                when (request.action) {
                    ReviewAction.CONFIRM -> {
                        if (f.status != FactStatus.DRAFT) return stale
                        val original = scope.copy(use = MemoryUse.EXTRACT)
                        val q =
                            quotes(original, f, now)
                                ?: return ReviewResult.Failed(MemoryError.DENIED)
                        if (!authority.grounded(f, q))
                            return ReviewResult.Failed(MemoryError.INVALID)
                        if (db.held(f)) return stale
                        val prior = db.overlap(f)
                        val old = prior.singleOrNull()
                        if (
                            prior.size > 1 ||
                                old?.version != f.predecessor ||
                                classify(f, old, authority.correction(f, q)) != row.outcome
                        )
                            return stale
                        if (old != null) {
                            if (
                                quotes(original, old, now) == null ||
                                    quotes(scope, old, now) == null
                            )
                                return ReviewResult.Failed(MemoryError.DENIED)
                            if (row.outcome == DraftOutcome.MERGED)
                                evidence = (evidence + old.evidence).distinct()
                            db.appendFact(
                                old.copy(
                                    revision = old.revision + 1,
                                    status = FactStatus.SUPERSEDED,
                                ),
                                row.outcome,
                            )
                        }
                        if (row.outcome == DraftOutcome.CONFLICT) FactStatus.CONFLICT
                        else FactStatus.ACTIVE
                    }
                    ReviewAction.REJECT ->
                        if (f.status == FactStatus.DRAFT) FactStatus.REJECTED else return stale
                    ReviewAction.DISABLE ->
                        if (f.status in setOf(FactStatus.ACTIVE, FactStatus.CONFLICT))
                            FactStatus.DISABLED
                        else return stale
                    ReviewAction.REVOKE ->
                        if (f.status != FactStatus.REVOKED) FactStatus.REVOKED else return stale
                }
        if (
            status == FactStatus.REVOKED ||
                status == FactStatus.DISABLED ||
                (status == FactStatus.REJECTED && f.status == FactStatus.CONFLICT)
        )
            db.hold(f)
        val next = f.copy(revision = f.revision + 1, status = status, evidence = evidence)
        db.appendFact(next, row.outcome)
        db.exec("UPDATE mc_project SET epoch=epoch+1 WHERE id=?", f.projectId)
        return ReviewResult.Applied(next.revision, status)
    }

    override fun apply(request: MemoryReview): ReviewResult =
        gate.write {
            val denied = ReviewResult.Failed(MemoryError.DENIED)
            val scope = authority.reviewScope(request.projectId) ?: return@write denied
            if (scope.projectId != request.projectId || scope.use != MemoryUse.HISTORY)
                return@write denied
            if (
                !listOf(request.requestId, request.projectId, request.factId)
                    .all(opaque::matches) ||
                    request.expectedRevision !in 1..MemoryContract.MAX_INTEGER
            )
                return@write ReviewResult.Failed(MemoryError.INVALID)
            val now = clock()
            if (db.forgotten(request.factId)) return@write denied
            val row = db.factRow(request.factId)
            if (row != null) {
                if (quotes(scope, row.fact, now) == null) return@write denied
                if (row.fact.status == FactStatus.REVOKED && request.action != ReviewAction.REVOKE)
                    return@write denied
                if (
                    request.action == ReviewAction.CONFIRM &&
                        quotes(scope.copy(use = MemoryUse.EXTRACT), row.fact, now) == null
                )
                    return@write denied
            }
            val payload =
                learningKey(
                    "review",
                    request.projectId,
                    request.factId,
                    request.expectedRevision.toString(),
                    request.action.name,
                )
            val saved = db.receipt(principal, request.requestId)
            if (saved != null && saved.payload != payload)
                return@write ReviewResult.Failed(MemoryError.ID_REUSED)
            val previous =
                saved?.let {
                    ReviewReceipt(
                        request,
                        it.error?.let { e -> ReviewResult.Failed(e) }
                            ?: ReviewResult.Applied(it.revision!!, FactStatus.valueOf(it.result!!)),
                    )
                }
            val result =
                reviewOnce(request, previous, row?.fact?.revision) { decide(it, row!!, scope, now) }
            if (saved == null && result != denied) {
                val ok = result as? ReviewResult.Applied
                db.record(
                    principal,
                    request.requestId,
                    StoredReceipt(
                        payload,
                        request.factId,
                        ok?.revision,
                        ok?.status?.name,
                        (result as? ReviewResult.Failed)?.error,
                    ),
                )
            }
            result
        }
}
