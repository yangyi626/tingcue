// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Compiled against the built-in origin tables. Resolution never creates a grant or capture. */
internal class HermesOriginBinding : HermesOriginAuthority {
    override fun resolve(
        db: Library,
        sample: DeliverySample,
        anchor: String,
        role: String,
        epoch: Long,
        approved: MemoryVersion?,
    ) =
        if (approved == null) db.resolveStudyOrigin(sample, anchor, role, epoch)
        else db.resolveApprovedOrigin(sample, anchor, role, epoch, approved)
}

/**
 * Call on the serialized writer inside the grant withdrawal transaction. Read the affected
 * scopes before A cascades the withdrawal to reimported copies. Rebuild from surviving
 * permissions only, even if the app stops between committing and draining the index.
 */
internal fun Library.revokeHermesTurn(doc: String, n: Long) {
    val scopes =
        rows(
            """SELECT DISTINCT r.scope FROM review_run r JOIN learning_job j ON j.id=r.job
            JOIN mc_study_capture c ON c.doc=j.doc
            WHERE c.doc=? OR c.original=?""",
            doc,
            doc,
        ) {
            it.getText(0)
        }
    revokeStudyTurn(doc, n)
    for (scope in scopes) {
        scheduleProjection(scope)
        for (id in rows("SELECT id FROM skill_draft WHERE scope=?", scope) { it.getText(0) }) {
            if (skillDraft(id) == null) exec("DELETE FROM skill_draft WHERE id=?", id)
        }
    }
}
