// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/**
 * Wire v1 is independent of SQLite user_version. Only review identifiers cross into native code.
 */
internal object MemoryContract {
    const val VERSION = 1
    const val MAX_EVIDENCE = 3
    const val MAX_CODE_POINTS = 1200
    const val SEMANTIC_MS = 40
    const val MAX_INTEGER = 9007199254740991L

    // Expose no operation until persistence, policy and invalidation have all been connected.
    fun capabilities() = obj("schemaVersion" to VERSION, "operations" to jsonList(emptyList()))
}

internal enum class MemoryUse {
    SAVE,
    EXTRACT,
    LEARN,
    LIVE,
    HISTORY,
    EXPORT,
}

internal enum class MemoryScene {
    DISCUSSION,
    BRIEFING,
    SPEECH,
}

internal enum class MemoryLanguage {
    ZH,
    EN,
}

internal enum class FactKind {
    DATE,
    AMOUNT,
    OWNER,
    DECISION,
}

internal enum class FactStatus {
    DRAFT,
    ACTIVE,
    CONFLICT,
    SUPERSEDED,
    DISABLED,
    REJECTED,
    REVOKED,
    EXPIRED,
}

internal enum class TimePrecision {
    UNKNOWN,
    DAY,
    MINUTE,
    MILLISECOND,
}

internal enum class ViewKind {
    WIKI,
    EDGE,
    PROFILE,
    METHOD,
}

internal enum class JobState {
    QUEUED,
    SENT,
    UNCERTAIN,
    COMPLETED,
    CANCELLED,
}

internal enum class MemoryError {
    INVALID,
    UNSUPPORTED,
    STALE,
    ID_REUSED,
    DENIED,
    WRONG_SCOPE,
    MISSING,
    CONFLICT,
    REVOKED,
    EXPIRED,
    OVER_BUDGET,
    CANCELLED,
    UNCERTAIN,
}

internal data class ProjectScope(
    val projectId: String, // Opaque, including ungrouped. Never a wildcard or display label.
    val displayName: String,
    val scene: MemoryScene,
    val language: MemoryLanguage,
    val role: String,
    val use: MemoryUse,
    val pinnedDocId: String? = null,
) {
    init {
        require(projectId.isNotBlank())
    }
}

internal data class MemoryVersion(val id: String, val revision: Long) {
    init {
        require(id.isNotBlank() && revision in 1..MemoryContract.MAX_INTEGER)
    }
}

internal data class TextRange(val page: Int, val offset: Int, val length: Int) {
    init {
        require(page >= 1 && offset >= 0 && length in 1..(Int.MAX_VALUE - offset))
    }
}

internal data class AudioRange(
    val recordingId: String,
    val startSample: Long,
    val endSample: Long,
) {
    init {
        require(recordingId.isNotBlank() && startSample >= 0 && endSample > startSample)
    }
}

/** Page-local UTF-16; original 16 kHz samples. Both ranges half-open. Unknown time stays null. */
internal data class EvidenceRef(
    val rootId: String,
    val docId: String,
    val sourceVersion: Long,
    val importedAtMs: Long,
    val text: TextRange? = null,
    val audio: AudioRange? = null,
    val turn: MemoryVersion? = null,
    val eventTimeMs: Long? = null,
    val precision: TimePrecision = TimePrecision.UNKNOWN,
    val timeZone: String? = null,
    val digest: String? = null,
) {
    init {
        require(
            rootId.isNotBlank() &&
                docId.isNotBlank() &&
                sourceVersion in 1..MemoryContract.MAX_INTEGER
        )
        require(text != null || audio != null || turn != null)
        require((eventTimeMs == null) == (precision == TimePrecision.UNKNOWN))
    }
}

internal data class FactRevision(
    val factId: String,
    val revision: Long,
    val projectId: String,
    val kind: FactKind,
    val subject: String,
    val predicate: String,
    val value: String, // Exact string, including decimal digits.
    val unit: String?,
    val negated: Boolean,
    val tentative: Boolean,
    val validFromMs: Long?,
    val validUntilMs: Long?,
    val status: FactStatus,
    val evidence: List<EvidenceRef>,
    val predecessor: MemoryVersion? = null,
) {
    init {
        require(
            factId.isNotBlank() &&
                projectId.isNotBlank() &&
                revision in 1..MemoryContract.MAX_INTEGER
        )
        require(
            subject.isNotBlank() &&
                predicate.isNotBlank() &&
                value.isNotBlank() &&
                evidence.isNotEmpty()
        )
        require(validFromMs == null || validUntilMs == null || validFromMs < validUntilMs)
        require(predecessor == null || predecessor.id != factId || predecessor.revision < revision)
    }
}

internal data class DerivedView(
    val version: MemoryVersion,
    val kind: ViewKind,
    val projectId: String,
    val inputs: List<MemoryVersion>,
    val policyVersion: Long,
    val epoch: Long,
    val lockedSections: Set<String>,
)

internal data class MemoryJob(
    val idempotencyKey: String,
    val scope: ProjectScope,
    val inputs: List<MemoryVersion>,
    val maxRequests: Int,
    val sentRequests: Int,
    val state: JobState,
    val cancelReason: MemoryError?,
    val credentialEpoch: Long,
    val epoch: Long,
    val expiresAtMs: Long,
) {
    init {
        require(idempotencyKey.isNotBlank() && sentRequests in 0..maxRequests)
    }
}

internal data class MemoryExcerpt(
    val fact: MemoryVersion,
    val source: EvidenceRef,
    val sentence: String,
)

internal class MemorySnapshot(
    val scope: ProjectScope,
    val epoch: Long,
    val expiresAtMs: Long,
    excerpts: List<MemoryExcerpt>,
    val confirmedMethod: MemoryVersion? = null,
) {
    val evidence = java.util.Collections.unmodifiableList(excerpts.toList())

    init {
        require(scope.use == MemoryUse.LIVE && evidence.size <= MemoryContract.MAX_EVIDENCE)
        require(evidence.all { it.sentence.isNotBlank() })
        require(
            evidence.sumOf { it.sentence.codePointCount(0, it.sentence.length).toLong() } <=
                MemoryContract.MAX_CODE_POINTS
        )
    }
}

internal sealed interface MemoryDecision {
    data object Allow : MemoryDecision

    data class Deny(val reason: MemoryError) : MemoryDecision
}

internal fun interface MemoryPolicy {
    fun check(scope: ProjectScope, source: EvidenceRef, epoch: Long, nowMs: Long): MemoryDecision
}

// A owns the store and epoch. Apply must check authorization, receipt and revision atomically.
internal enum class DraftOutcome {
    CREATED,
    SKIPPED,
    MERGED,
    REPLACEMENT,
    CONFLICT,
}

internal sealed interface DraftResult {
    data class Stored(val target: MemoryVersion, val outcome: DraftOutcome) : DraftResult

    data class Failed(val error: MemoryError) : DraftResult
}

internal interface MemoryStore {
    // Internal, after validating provenance. Never accept a FactRevision from JavaScript.
    fun propose(
        scope: ProjectScope,
        draft: FactRevision,
        requestId: String,
        epoch: Long,
    ): DraftResult

    fun resolve(scope: ProjectScope, fact: MemoryVersion, epoch: Long, nowMs: Long): FactRevision?

    fun apply(request: MemoryReview): ReviewResult

    fun currentEpoch(projectId: String): Long
}

// B validates grounded drafts, C supplies an approved method, E maps the original audio.
// D reads only a bounded snapshot. Invalid, revoked or ambiguous inputs return no match.
internal fun interface FactExtractor {
    fun drafts(scope: ProjectScope, source: EvidenceRef, text: String): List<FactRevision>
}

internal fun interface MethodLookup {
    fun confirmed(scope: ProjectScope, epoch: Long, nowMs: Long): MemoryVersion?
}

internal fun interface AudioLocator {
    fun locate(source: EvidenceRef): AudioRange?
}

internal fun interface SnapshotLookup {
    fun select(
        snapshot: MemorySnapshot,
        query: String,
        epoch: Long,
        nowMs: Long,
    ): List<MemoryExcerpt>
}

/**
 * Project only after HISTORY access checks. Evidence is referenced by index, never raw audio or
 * paths.
 */
internal fun FactRevision.reviewCard() =
    obj(
        "schemaVersion" to MemoryContract.VERSION,
        "projectId" to projectId,
        "factId" to factId,
        "revision" to revision,
        "kind" to kind.name.lowercase(),
        "subject" to subject,
        "predicate" to predicate,
        "value" to value,
        "unit" to unit,
        "negated" to negated,
        "tentative" to tentative,
        "status" to status.name.lowercase(),
        "validFromMs" to validFromMs,
        "validUntilMs" to validUntilMs,
        "evidenceCount" to evidence.size,
    )

internal enum class ReviewAction {
    CONFIRM,
    REJECT,
    REVOKE,
    DISABLE,
}

internal data class MemoryReview(
    val requestId: String,
    val projectId: String,
    val factId: String,
    val expectedRevision: Long,
    val action: ReviewAction,
) {
    companion object {
        private val keys =
            setOf("schemaVersion", "requestId", "projectId", "factId", "expectedRevision", "action")
        private val id = Regex("[A-Za-z0-9_-]{1,96}")

        private fun integer(value: Any?) =
            when (value) {
                is Int -> value.toLong()
                is Long -> value
                else -> null
            }

        fun parse(input: JSONObject): MemoryReview? {
            if (
                input.keys().asSequence().toSet() != keys ||
                    integer(input.opt("schemaVersion")) != MemoryContract.VERSION.toLong()
            )
                return null
            fun identifier(key: String) = (input.opt(key) as? String)?.takeIf(id::matches)
            return MemoryReview(
                identifier("requestId") ?: return null,
                identifier("projectId") ?: return null,
                identifier("factId") ?: return null,
                integer(input.opt("expectedRevision"))?.takeIf {
                    it in 1..MemoryContract.MAX_INTEGER
                } ?: return null,
                ReviewAction.entries.find { it.name.lowercase() == input.opt("action") }
                    ?: return null,
            )
        }
    }
}

internal sealed interface ReviewResult {
    data class Applied(val revision: Long, val status: FactStatus) : ReviewResult {
        init {
            require(revision in 1..MemoryContract.MAX_INTEGER)
        }
    }

    data class Failed(val error: MemoryError) : ReviewResult

    fun json() =
        when (this) {
            is Applied ->
                obj(
                    "schemaVersion" to MemoryContract.VERSION,
                    "revision" to revision,
                    "status" to status.name.lowercase(),
                )
            is Failed -> obj("schemaVersion" to MemoryContract.VERSION, "error" to error.name)
        }
}

internal data class ReviewReceipt(val request: MemoryReview, val result: ReviewResult)

/** Run inside the store transaction after checking access. Lookup receipts by requestId. */
internal fun reviewOnce(
    request: MemoryReview,
    previous: ReviewReceipt?,
    currentRevision: Long?,
    applyAndRecord: (MemoryReview) -> ReviewResult,
): ReviewResult =
    when {
        previous != null ->
            if (previous.request == request) previous.result
            else ReviewResult.Failed(MemoryError.ID_REUSED)
        currentRevision == null -> ReviewResult.Failed(MemoryError.MISSING)
        currentRevision != request.expectedRevision -> ReviewResult.Failed(MemoryError.STALE)
        else -> applyAndRecord(request)
    }
