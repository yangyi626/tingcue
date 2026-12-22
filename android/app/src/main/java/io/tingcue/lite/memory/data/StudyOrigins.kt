// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID

/** No enrollment or consent backfill. Only a new native capture can start a lineage. */
internal fun Library.createStudyOrigins() {
    exec(
        """CREATE TABLE IF NOT EXISTS mc_study_capture(
        doc TEXT PRIMARY KEY REFERENCES hermes_session(doc) ON DELETE CASCADE,
        project TEXT NOT NULL REFERENCES mc_project(id),anchor TEXT NOT NULL,anchor_version INTEGER NOT NULL,
        profile TEXT NOT NULL,role_key TEXT NOT NULL,epoch INTEGER NOT NULL,scene TEXT NOT NULL,lang TEXT NOT NULL,
        original TEXT NOT NULL,seed TEXT NOT NULL,event INTEGER NOT NULL,zone TEXT NOT NULL)"""
    )
    exec("CREATE INDEX IF NOT EXISTS mc_study_anchor ON mc_study_capture(anchor)")
    exec("CREATE INDEX IF NOT EXISTS mc_study_original ON mc_study_capture(original)")
    exec(
        """CREATE TABLE IF NOT EXISTS mc_study_turn(
        n INTEGER PRIMARY KEY REFERENCES turn_attribution(n) ON DELETE CASCADE,
        doc TEXT NOT NULL REFERENCES mc_study_capture(doc) ON DELETE CASCADE,
        start INTEGER NOT NULL,end INTEGER NOT NULL,revision INTEGER,version INTEGER,identity TEXT,digest TEXT)"""
    )
    exec("CREATE INDEX IF NOT EXISTS mc_study_doc ON mc_study_turn(doc)")
    // A split cannot prove which new turn an original withdrawal applies to.
    // Retain other original turns, but stop subsequent derivations in this lineage.
    exec(
        """CREATE TABLE IF NOT EXISTS mc_study_stop(
        doc TEXT PRIMARY KEY REFERENCES mc_study_capture(doc) ON DELETE CASCADE)"""
    )
    for ((name, change, condition) in
        listOf(
            Triple("revoke", "DELETE", "old.revision IS NOT NULL"),
            Triple(
                "relabel",
                "UPDATE OF revision",
                "old.revision IS NOT NULL AND new.revision IS NULL",
            ),
        )) {
        exec(
            """CREATE TRIGGER IF NOT EXISTS mc_study_$name BEFORE $change ON mc_study_turn
            WHEN $condition BEGIN
            INSERT OR IGNORE INTO mc_study_stop SELECT doc FROM mc_study_capture
                WHERE doc=old.doc AND original=doc;
            DELETE FROM mc_study_capture WHERE original=old.doc AND doc<>old.doc
                AND project=(SELECT project FROM mc_study_capture WHERE doc=old.doc);
            END"""
        )
    }
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_lost_original AFTER DELETE ON mc_study_capture
        WHEN old.doc=old.original BEGIN
        DELETE FROM mc_study_capture WHERE original=old.doc AND project=old.project
            AND seed=old.seed AND doc<>old.doc;
        END"""
    )
    // Manual relabeling may not manufacture an initially clear, timed observation.
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_initial AFTER INSERT ON turn_attribution
        WHEN new.revision=1 AND new.origin IN ('matcher','unassigned') AND new.quality='clear' BEGIN
        INSERT INTO mc_study_turn(n,doc,start,end)
        SELECT t.n,t.meeting,t.start_sample,t.end_sample FROM turns t
        JOIN mc_study_capture c ON c.doc=t.meeting JOIN meetings m ON m.id=c.doc
        WHERE t.n=new.n AND m.state='active' AND t.role='room' AND t.start_sample>=0
        AND t.end_sample>t.start_sample; END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_grant_epoch AFTER UPDATE OF revision ON mc_study_turn
        WHEN new.revision IS NOT old.revision BEGIN
        UPDATE mc_project SET epoch=epoch+1 WHERE id=(SELECT project FROM mc_study_capture WHERE doc=new.doc); END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_turn_epoch BEFORE DELETE ON mc_study_turn
        WHEN old.revision IS NOT NULL BEGIN
        UPDATE mc_project SET epoch=epoch+1 WHERE id=(SELECT project FROM mc_study_capture WHERE doc=old.doc); END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_capture_epoch BEFORE DELETE ON mc_study_capture BEGIN
        UPDATE mc_project SET epoch=epoch+1 WHERE id=old.project; END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_speaker AFTER UPDATE ON turn_attribution BEGIN
        UPDATE mc_study_turn SET revision=NULL,version=NULL,identity=NULL,digest=NULL WHERE n=old.n;
        DELETE FROM mc_study_turn WHERE n=old.n AND new.quality<>'clear'; END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_edit AFTER UPDATE ON turns BEGIN
        DELETE FROM mc_study_turn WHERE n=old.n; END"""
    )
    for ((name, change) in
        listOf("removed" to "DELETE", "invalid" to "UPDATE OF version,blocked")) {
        exec(
            """CREATE TRIGGER IF NOT EXISTS mc_study_$name BEFORE $change ON mc_source
            WHEN old.project IS NOT NULL BEGIN
            DELETE FROM mc_study_capture WHERE anchor=old.doc OR doc=old.doc OR original=old.doc; END"""
        )
    }
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_session BEFORE UPDATE ON hermes_session BEGIN
        DELETE FROM mc_study_capture WHERE doc=old.doc; END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_study_gap AFTER INSERT ON recording_gaps BEGIN
        DELETE FROM mc_study_capture WHERE doc=new.meeting OR original=new.meeting; END"""
    )
    for (change in listOf("INSERT", "UPDATE")) {
        exec(
            """CREATE TRIGGER IF NOT EXISTS mc_study_interrupted_$change AFTER $change ON meeting_usage
            WHEN new.interrupted<>0 BEGIN
            DELETE FROM mc_study_capture WHERE doc=new.meeting OR original=new.meeting; END"""
        )
    }
}

private const val SESSION =
    """ FROM hermes_session h
    JOIN hermes_settings o ON o.id=1 """

private const val ANCHOR =
    """
    JOIN meetings m ON m.id=h.doc JOIN meeting_context ctx ON ctx.meeting=m.id
    JOIN docs pin ON pin.id=h.anchor AND pin.enabled=1
    JOIN mc_source a ON a.doc=pin.id AND a.blocked=0 AND a.version=pin.updated
    JOIN mc_project p ON p.id=a.project AND p.ungrouped=0 AND p.label=pin.project """

private const val ENROLLED = SESSION + " AND o.keep=1 AND o.epoch=h.epoch " + ANCHOR

private const val CAPTURE =
    """
    JOIN mc_study_capture c ON c.doc=h.doc AND c.anchor=h.anchor AND c.anchor_version=pin.updated
        AND c.project=p.id AND c.role_key=h.role_key AND c.profile=o.profile AND c.epoch=h.epoch
        AND c.scene=ctx.scene AND c.lang=m.lang
    JOIN mc_study_capture parent ON parent.doc=c.original AND parent.doc=parent.original
        AND parent.seed=c.seed AND parent.project=c.project AND parent.anchor=c.anchor
        AND parent.profile=c.profile AND parent.epoch=c.epoch AND parent.role_key=c.role_key
        AND parent.scene=c.scene AND parent.lang=c.lang
        AND (c.doc=c.original OR NOT EXISTS(SELECT 1 FROM mc_study_stop WHERE doc=parent.doc))
    JOIN docs d ON d.id=c.doc AND d.enabled=1 AND d.kind='meeting' AND d.project=pin.project
    JOIN meeting_usage u ON u.meeting=m.id AND u.interrupted=0 AND u.samples>0 """

private const val BOUND = ENROLLED + CAPTURE

private const val VERIFIED_SOURCE =
    """
    JOIN mc_source s ON s.doc=c.doc AND s.project=c.project AND s.version=d.updated
        AND s.blocked=0 AND s.reason='verified'
    JOIN mc_root r ON r.id=s.root AND r.origin IS NOT NULL
    WHERE m.state='archived' AND NOT EXISTS(SELECT 1 FROM recording_gaps WHERE meeting=c.doc)
        AND NOT EXISTS(SELECT 1 FROM mc_block WHERE project=c.project AND root=s.root) """

private const val ARCHIVED = BOUND + VERIFIED_SOURCE

// The second path can only be entered after checking the exact active method and its jobs.
// In both cases CAPTURE requires the original profile, consent epoch, anchor, and role.
private enum class OriginUse(val binding: String) {
    LEARN(BOUND),
    APPROVED_METHOD(SESSION + " AND o.apply_methods=1 " + ANCHOR + CAPTURE),
}

/** Called by the trusted recorder before its first turn. Imports must supply a verified parent. */
internal fun Library.beginStudyCapture(doc: String, anchor: String, originalDoc: String? = null) {
    check(canStudy())
    val source =
        if (originalDoc == null) null
        else
            rows(
                    "SELECT c.original,c.seed,c.event,c.zone,c.project,s.root,c.role_key,c.scene,c.lang " +
                        ARCHIVED +
                        " AND c.doc=? AND c.anchor=? AND NOT EXISTS(SELECT 1 FROM mc_study_stop WHERE doc=c.original)",
                    originalDoc,
                    anchor,
                ) { r ->
                    List(9) { r.getText(it) }
                }
                .single()
    if (source != null) check(learningKey("origin", source[1]) == source[5])
    val seed = source?.get(1) ?: UUID.randomUUID().toString()
    exec(
        """INSERT INTO mc_study_capture
        SELECT h.doc,p.id,pin.id,pin.updated,o.profile,h.role_key,h.epoch,ctx.scene,m.lang,
        ?,?,coalesce(NULLIF(?,''),m.started),coalesce(NULLIF(?,''),ctx.zone) """ +
            ENROLLED +
            """
        WHERE h.doc=? AND h.anchor=? AND m.state='active' AND m.started>0 AND m.project=pin.project
        AND NOT EXISTS(SELECT 1 FROM turns WHERE meeting=h.doc)
        AND NOT EXISTS(SELECT 1 FROM recording_gaps WHERE meeting=h.doc)
        AND (?='' OR (p.id=? AND h.role_key=? AND ctx.scene=? AND m.lang=?))""",
        source?.get(0) ?: doc,
        seed,
        source?.get(2).orEmpty(),
        source?.get(3).orEmpty(),
        doc,
        anchor,
        source?.get(4).orEmpty(),
        source?.get(4).orEmpty(),
        source?.get(6).orEmpty(),
        source?.get(7).orEmpty(),
        source?.get(8).orEmpty(),
    )
    check(rows("SELECT changes()") { it.getLong(0) }.single() == 1L)
}

/** Must run after archiving the exact pages. Never trust an ID from the imported text. */
internal fun Library.bindStudyArchive(doc: String, pages: List<String>) {
    check(canStudy())
    val data =
        rows(
                "SELECT c.project,c.seed,c.event,c.zone " +
                    BOUND +
                    " WHERE c.doc=? AND m.state='archived'",
                doc,
            ) { r ->
                List(4) { r.getText(it) }
            }
            .single()
    bindMemorySource(
        doc,
        data[0],
        pages,
        data[1],
        data[2].toLong(),
        TimePrecision.MILLISECOND,
        data[3],
    )
}

private data class StudyLine(
    val ref: EvidenceRef,
    val identity: Identity,
    val start: Long,
    val end: Long,
    val text: String,
)

private fun Library.studyLine(
    doc: String,
    n: Long,
    revision: Long,
    granted: Boolean,
    use: OriginUse,
): StudyLine? {
    if (revision !in 2..MemoryContract.MAX_INTEGER) return null
    return rows(
            """SELECT s.root,s.version,s.imported,s.event,s.zone,t.body,g.start,g.end,b.identity,c.seed,
        g.digest,g.version,g.revision,g.identity
        """ +
                use.binding +
                """
        JOIN mc_source s ON s.doc=c.doc AND s.project=c.project AND s.version=d.updated AND s.blocked=0 AND s.reason='verified'
        JOIN mc_root r ON r.id=s.root AND r.origin IS NOT NULL
        JOIN mc_study_turn g ON g.doc=c.doc JOIN turns t ON t.n=g.n AND t.meeting=c.doc AND t.role='room'
        JOIN turn_attribution b ON b.n=t.n AND b.origin='manual' AND b.quality='clear'
        WHERE c.doc=? AND t.n=? AND b.revision=? AND m.state='archived'
        AND g.start=t.start_sample AND g.end=t.end_sample AND g.end<=u.samples
        AND NOT EXISTS(SELECT 1 FROM recording_gaps WHERE meeting=c.doc)
        AND NOT EXISTS(SELECT 1 FROM mc_block WHERE project=c.project AND root=s.root)
        AND NOT EXISTS(SELECT 1 FROM turns WHERE meeting=c.doc AND role='coach' AND n<t.n)""",
            doc,
            n.toString(),
            revision.toString(),
        ) { row ->
            val text = row.getText(5)
            val digest = learningKey(text)
            if (row.getText(0) != learningKey("origin", row.getText(9))) return@rows null
            if (
                granted &&
                    (row.isNull(10) ||
                        digest != row.getText(10) ||
                        row.getLong(11) != row.getLong(1) ||
                        revision != row.getLong(12) ||
                        row.getText(13) != row.getText(8))
            )
                return@rows null
            val ref =
                EvidenceRef(
                    row.getText(0),
                    doc,
                    row.getLong(1),
                    row.getLong(2),
                    turn = MemoryVersion(n.toString(), revision),
                    eventTimeMs = row.getLong(3),
                    precision = TimePrecision.MILLISECOND,
                    timeZone = row.getText(4),
                    digest = digest,
                )
            StudyLine(ref, Identity.valueOf(row.getText(8)), row.getLong(6), row.getLong(7), text)
        }
        .singleOrNull()
}

/** Explicit LEARN authorization only, scoped to the current native profile and session. */
internal fun Library.grantStudyTurn(doc: String, n: Long, revision: Long, identity: Identity) {
    check(canStudy() && identity != Identity.UNKNOWN)
    val line = checkNotNull(studyLine(doc, n, revision, false, OriginUse.LEARN))
    check(line.identity == identity)
    exec(
        "UPDATE mc_study_turn SET revision=?,version=?,identity=?,digest=? WHERE doc=? AND n=?",
        revision.toString(),
        line.ref.sourceVersion.toString(),
        identity.name,
        line.ref.digest!!,
        doc,
        n.toString(),
    )
}

internal fun Library.revokeStudyTurn(doc: String, n: Long) {
    exec("DELETE FROM mc_study_turn WHERE doc=? AND n=?", doc, n.toString())
}

/** Re-read both approved turns on the serialized writer. Never open a nested transaction. */
internal fun Library.resolveStudyOrigin(
    sample: DeliverySample,
    anchor: String,
    roleKey: String,
    epoch: Long,
): Pair<EvidenceRef, EvidenceRef>? =
    synchronized(this) {
        try {
            if (!canStudy()) return null
            checkedExchange(sample, anchor, roleKey, epoch, OriginUse.LEARN)
        } catch (_: Exception) {
            null
        }
    }

/** Read-only pre-consent check for the local review sheet. No permission to learn, send
 * or recall. A removed turn has no row and can never be reconstructed from transcript text. */
internal fun Library.originalReviewRoot(
    sample: DeliverySample,
    anchor: String,
    roleKey: String,
    epoch: Long,
): String? {
    if (!canStudy()) return null
    val original =
        rows(
                """SELECT 1 FROM mc_study_capture c JOIN mc_study_turn g ON g.doc=c.doc
                WHERE c.doc=? AND c.original=c.doc AND g.n IN (?,?) AND g.revision IS NULL
                GROUP BY c.doc HAVING count(*)=2""",
                sample.doc,
                sample.before.toString(),
                sample.turn.toString(),
            ) { true }
            .singleOrNull()
    if (original != true) return null
    return checkedExchange(sample, anchor, roleKey, epoch, OriginUse.LEARN, granted = false)
        ?.first?.rootId
}

private fun Library.checkedExchange(
    sample: DeliverySample,
    anchor: String,
    roleKey: String,
    epoch: Long,
    use: OriginUse,
    granted: Boolean = true,
): Pair<EvidenceRef, EvidenceRef>? {
    if (sample != deliverySample(sample.doc, sample.turn, sample.revision)) return null
    if (
        rows(
                "SELECT 1 " +
                    use.binding +
                    VERIFIED_SOURCE +
                    " AND c.doc=? AND c.anchor=? AND c.role_key=? AND c.epoch=?",
                sample.doc,
                anchor,
                roleKey,
                epoch.toString(),
            ) {
                true
            }
            .singleOrNull() != true
    )
        return null
    val before =
        studyLine(sample.doc, sample.before, sample.beforeRevision, granted, use) ?: return null
    val self = studyLine(sample.doc, sample.turn, sample.revision, granted, use) ?: return null
    if (
        before.identity != Identity.OTHER ||
            self.identity != Identity.SELF ||
            before.end > self.start ||
            before.text != sample.signal ||
            self.text != sample.response ||
            before.ref.sourceVersion != sample.version ||
            self.ref.sourceVersion != sample.version ||
            before.ref.rootId != self.ref.rootId
    )
        return null
    return before.ref to self.ref
}

/**
 * Only for checking an already approved method. Does not authorize learning, projection of a
 * session, or general LIVE access. The epoch is the original meeting enrollment, not today's
 * learning setting. Check both exchanges even when the caller only requests one.
 */
internal fun Library.resolveApprovedOrigin(
    sample: DeliverySample,
    anchor: String,
    roleKey: String,
    epoch: Long,
    method: MemoryVersion,
): Pair<EvidenceRef, EvidenceRef>? =
    synchronized(this) {
        try {
            if (!canStudy() || !learningOptions().use) return null
            val card =
                cards(
                        "id=? AND revision=? AND current=1 AND realm<>''",
                        method.id,
                        method.revision.toString(),
                    )
                    .singleOrNull() ?: return null
            if (
                !card.activeNow() ||
                    card.consent != epoch ||
                    card.scope != sample.scope ||
                    card.goal != sample.check ||
                    card.realm != card.scope.learningRealm(anchor, roleKey, card.goal) ||
                    card.action !in card.goal.phrasings(card.scope.lang) ||
                    card.boundary != deliveryBoundary(card.scope.lang) ||
                    hasCounter(card.realm) ||
                    !validEvidence(card)
            )
                return null

            // Use the underlying evidence relations directly. validSkill/validProof call this
            // resolver from the Hermes adapter and must not be entered recursively.
            val proofs =
                rows(
                    """SELECT j.doc,j.version,j.prior,j.prior_revision,j.signal,j.n,j.revision,j.body,j.fingerprint
            FROM experience_evidence e
            JOIN skill_revision k ON k.item=e.item AND k.revision=e.revision
            JOIN current_observation j ON j.id=e.job
            JOIN review_run r ON r.job=j.id AND r.stage='observed'
            WHERE e.item=? AND e.revision=? AND k.digest=? AND k.owner IN ('agent','user')
            AND (SELECT count(*) FROM experience_evidence all_proofs
                 WHERE all_proofs.item=e.item AND all_proofs.revision=e.revision)=2
            AND r.scope=? AND j.consent=? AND j.stage='observed' AND j.extractor=2 AND j.role='support'""",
                    method.id,
                    method.revision.toString(),
                    skillHash(card.skillText()),
                    card.realm,
                    epoch.toString(),
                ) {
                    DeliverySample(
                        card.scope,
                        it.getText(0),
                        it.getLong(1),
                        it.getLong(2),
                        it.getLong(3),
                        it.getText(4),
                        it.getLong(5),
                        it.getLong(6),
                        it.getText(7),
                        card.goal,
                        false,
                    ) to it.getText(8)
                }
            if (proofs.size != 2 || proofs.none { it.first == sample }) return null
            val roots = mutableSetOf<String>()
            var result: Pair<EvidenceRef, EvidenceRef>? = null
            for ((proof, fingerprint) in proofs) {
                if (
                    proof.fingerprint() != fingerprint ||
                        !studyTextEligible(proof.signal, proof.response, proof.check, false)
                )
                    return null
                val pair =
                    checkedExchange(proof, anchor, roleKey, epoch, OriginUse.APPROVED_METHOD)
                        ?: return null
                if (!roots.add(pair.first.rootId)) return null
                if (proof == sample) result = pair
            }
            result
        } catch (_: Exception) {
            null
        }
    }
