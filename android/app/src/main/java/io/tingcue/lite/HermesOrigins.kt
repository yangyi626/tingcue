// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

internal interface HermesOriginAuthority {
    fun resolve(
        db: Library,
        sample: DeliverySample,
        anchor: String,
        role: String,
        epoch: Long,
        approved: MemoryVersion?,
    ): Pair<EvidenceRef, EvidenceRef>?
}

// Use the app implementation in every build. Grant and experiment checks stay independent.
internal object HermesOrigins {
    val authority: HermesOriginAuthority = HermesOriginBinding()
}

internal fun Library.authorizedRoot(
    s: DeliverySample,
    anchor: String,
    role: String,
    epoch: Long,
    approved: MemoryVersion?,
): String? {
    val authority = HermesOrigins.authority
    val (prior, own) =
        try {
            authority.resolve(this, s, anchor, role, epoch, approved) ?: return null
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

// review_input cascades away with its peer. Keep each exchange's own approval in its
// review_run digest so removing a peer cannot erase an independent permission. Old,
// unbound digests fail closed. No source identifiers leave the native store.
internal fun StudyPair.rootKey() = learningKey("study-root", realm, root)

internal fun StudyPair.binding() = rootKey() + ":" + ticket() + ":"

internal fun Library.boundSource(job: String, pair: StudyPair) =
    rows("SELECT digest FROM review_run WHERE job=?", job) { it.getText(0) }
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
