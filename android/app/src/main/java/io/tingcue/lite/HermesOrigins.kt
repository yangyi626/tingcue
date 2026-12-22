// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Trusted native startup binding. Never derive a root from a document, text or UI argument. */
internal object HermesOrigins {
    @Volatile
    var resolve:
        (Library.(DeliverySample, String, String, Long) -> Pair<EvidenceRef, EvidenceRef>?)? =
        null
}

internal fun Library.authorizedRoot(
    s: DeliverySample,
    anchor: String,
    role: String,
    epoch: Long,
): String? {
    val resolve = HermesOrigins.resolve ?: return null
    val (prior, own) =
        try {
            resolve(s, anchor, role, epoch) ?: return null
        } catch (_: Exception) {
            return null
        }
    fun valid(ref: EvidenceRef, n: Long, revision: Long, text: String) =
        ref.docId == s.doc &&
            ref.sourceVersion == s.version &&
            ref.turn == MemoryVersion(n.toString(), revision) &&
            ref.digest == learningKey(text)
    if (
        !valid(prior, s.before, s.beforeRevision, s.signal) ||
            !valid(own, s.turn, s.revision, s.response) ||
            prior.rootId != own.rootId
    )
        return null
    return own.rootId
}

// Both the immutable subject and the exact preview plan fit in the existing opaque seal.
// Legacy approvals without a trusted root never match. No schema migration or root export.
internal fun StudyPair.rootKey() = learningKey("study-root", realm, root)

internal fun StudyPair.binding() = rootKey() + ":" + ticket() + ":"

internal fun Library.boundSource(job: String, pair: StudyPair) =
    rows("SELECT seal FROM review_input WHERE job=?", job) { it.getText(0) }
        .singleOrNull()
        ?.startsWith(pair.binding()) == true

internal fun Library.boundSource(
    job: String,
    doc: String,
    n: Long,
    revision: Long,
    realm: String,
): Boolean {
    val pair = studyPair(doc, n, revision) ?: return false
    return pair.realm == realm && boundSource(job, pair)
}
