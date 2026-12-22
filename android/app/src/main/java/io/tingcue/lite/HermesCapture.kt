// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Run on the persistence queue. A gap before the first checkpoint must survive later samples. */
internal fun Library.markStudyInterrupted(doc: String) =
    exec(
        """INSERT INTO meeting_usage(meeting,samples,interrupted)
        SELECT id,0,1 FROM meetings WHERE id=?
        ON CONFLICT(meeting) DO UPDATE SET interrupted=1""",
        doc,
    )

internal fun Library.preserveStudyQuality(doc: String) {
    if (rows("SELECT 1 FROM recording_gaps WHERE meeting=? LIMIT 1", doc) { true }.isNotEmpty())
        markStudyInterrupted(doc)
}

// A failed optional capture cannot cost the user their recording. If the database itself
// rolled back (e.g. SQLITE_FULL), ROLLBACK TO fails and propagates to the outer transaction.
private inline fun Library.optionalStudy(operation: () -> Unit): Boolean {
    exec("SAVEPOINT study_capture")
    return try {
        operation()
        exec("RELEASE study_capture")
        true
    } catch (_: Exception) {
        exec("ROLLBACK TO study_capture")
        exec("RELEASE study_capture")
        false
    }
}

/** Only called for a new, native discussion with a known project and selected anchor. */
internal fun Library.startNativeStudy(doc: String, pin: String, projectId: String?) {
    if (projectId == null || pin.isBlank()) return
    if (
        rows(
                """SELECT 1 FROM hermes_session h JOIN mc_source a ON a.doc=h.anchor
                JOIN mc_grant g ON g.doc=a.doc AND g.project=a.project AND g.version=a.version
                JOIN mc_profile p ON p.selected=g.project AND p.enabled=1
                WHERE h.doc=? AND h.anchor=? AND a.project=? AND a.blocked=0""",
                doc,
                pin,
                projectId,
            ) { true }
            .singleOrNull() != true
    ) return
    optionalStudy { beginStudyCapture(doc, pin) }
}

/** Called within saveArchive. Never sign an old meeting, an import or a different project. */
internal fun Library.finishNativeStudy(doc: String, pages: List<String>, projectId: String?): Boolean {
    if (projectId == null) return false
    if (
        rows(
                "SELECT 1 FROM mc_study_capture WHERE doc=? AND original=doc AND project=?",
                doc,
                projectId,
            ) { true }
            .singleOrNull() != true
    ) return false
    if (optionalStudy { bindStudyArchive(doc, pages) }) return true
    exec("DELETE FROM mc_study_capture WHERE doc=?", doc)
    return false
}

/** Consent and both exact revisions are committed with the job, or none of them are. */
internal fun Library.approveOriginalExchange(pair: StudyPair) {
    val sample = pair.sample
    grantStudyTurn(sample.doc, sample.before, sample.beforeRevision, Identity.OTHER)
    grantStudyTurn(sample.doc, sample.turn, sample.revision, Identity.SELF)
    check(studyPair(sample.doc, sample.turn, sample.revision) == pair) { "STALE" }
}

/** Install with the native project tables. Invalidating one source must also retire its
 * derived disk projection. Keep the accounting ledger even across process death. */
internal fun Library.installNativeStudyCleanup() {
    exec(
        """CREATE TRIGGER mc_study_optout AFTER UPDATE OF enabled ON mc_profile
        WHEN old.enabled=1 AND new.enabled=0 BEGIN
        DELETE FROM mc_study_capture WHERE doc IN (SELECT meeting FROM mc_session);
        END"""
    )
    exec(
        """CREATE TRIGGER mc_study_cleanup BEFORE DELETE ON mc_study_capture BEGIN
        INSERT OR REPLACE INTO hermes_sync(scope,token,op)
            SELECT DISTINCT r.scope,lower(hex(randomblob(16))),'refresh'
            FROM review_run r JOIN learning_job j ON j.id=r.job WHERE j.doc=old.doc;
        DELETE FROM hermes_projection WHERE scope IN (
            SELECT r.scope FROM review_run r JOIN learning_job j ON j.id=r.job WHERE j.doc=old.doc);
        DELETE FROM skill_draft WHERE id IN (
            SELECT p.draft FROM skill_proof p JOIN learning_job j ON j.id=p.job WHERE j.doc=old.doc);
        END"""
    )
}
