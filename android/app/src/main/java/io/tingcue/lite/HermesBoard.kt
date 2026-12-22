// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

internal fun Library.hermesStatePresent() =
    rows(
            """SELECT 1 WHERE
    EXISTS(SELECT 1 FROM hermes_settings WHERE keep=1 OR reflect=1 OR apply_methods=1) OR
    EXISTS(SELECT 1 FROM review_run) OR EXISTS(SELECT 1 FROM hermes_sync) OR
    EXISTS(SELECT 1 FROM experience WHERE realm<>'')"""
        ) {
            true
        }
        .isNotEmpty()

internal fun Library.pauseStudy() {
    // When paused mid-meeting exclude that entire meeting, including turns before the pause.
    exec("DELETE FROM hermes_session WHERE doc IN (SELECT id FROM meetings WHERE state='active')")
    for ((id, stage) in
        rows("SELECT job,stage FROM review_run WHERE stage IN ('queued','authorized','sending')") {
            it.getText(0) to it.getText(1)
        }) setReviewStage(id, if (stage == "sending") "unknown" else "cancelled", "PAUSED")
    exec("UPDATE hermes_settings SET revision=revision+1")
    experienceEpoch.incrementAndGet()
}

/** Opening an ordinary package over the lab is not permission to resume its queued reviews. */
internal fun Library.openStudy(lab: Boolean) =
    synchronized(this) {
        val present = hermesStatePresent()
        if (present && !lab)
            transaction {
                pauseStudy()
                exec("UPDATE hermes_settings SET reflect=0,apply_methods=0")
            }
        present
    }

private fun Library.draftSource(job: String) =
    rows(
            """SELECT doc,version,title,n,revision,signal,body,role,
    started,prior,prior_revision FROM current_observation WHERE id=?""",
            job,
        ) {
            obj(
                "doc" to it.getText(0),
                "version" to it.getLong(1),
                "title" to it.getText(2),
                "n" to it.getLong(3),
                "revision" to it.getLong(4),
                "signal" to it.getText(5),
                "response" to it.getText(6),
                "role" to it.getText(7),
                "started" to it.getLong(8),
                "prior" to it.getLong(9),
                "priorRevision" to it.getLong(10),
            )
        }
        .single()

private fun Library.skillDetails(c: MethodCard): JSONObject {
    val detail = describeCard(c)
    val last =
        rows(
                """SELECT coalesce(max(stamp),0) FROM experience_event WHERE item=?
        AND revision=? AND kind='SHOWN'""",
                c.id,
                c.revision.toString(),
            ) {
                it.getLong(0)
            }
            .single()
    val anchor =
        rows(
                """SELECT d.title FROM review_run r JOIN learning_job j ON j.id=r.job
        JOIN hermes_session h ON h.doc=j.doc JOIN docs d ON d.id=h.anchor
        WHERE r.scope=? LIMIT 1""",
                c.realm,
            ) {
                it.getText(0)
            }
            .singleOrNull()
    return detail
        .put("anchor", anchor)
        .put("choices", jsonList(c.goal.phrasings(c.scope.lang)))
        .put("lastUsed", last)
        .put("ready", skillReady(c))
        .put("expired", c.expires > 0 && c.expires <= System.currentTimeMillis())
}

internal fun Library.studyBoard() =
    synchronized(this) {
        check(rows("SELECT 1 FROM erase_job") { true }.isEmpty()) { "CLEANUP_PENDING" }
        val o = learningOptions()
        val usage =
            rows(
                    "SELECT tasks,requests,input_tokens,output_tokens,acknowledged,metered FROM review_budget WHERE day=?",
                    localDay(System.currentTimeMillis()),
                ) {
                    List(6) { i -> it.getLong(i) }
                }
                .singleOrNull() ?: List(6) { 0L }
        val pending =
            rows("SELECT id FROM skill_draft ORDER BY stamp DESC") { it.getText(0) }
                .mapNotNull { skillDraft(it) }
                .map { d ->
                    skillDetails(d.method)
                        .put("id", d.id)
                        .put("sources", jsonList(d.proofs.map { draftSource(it) }))
                        .put("before", d.previous?.action)
                        .put("owner", "agent")
                }
        val methods =
            cards("realm<>'' AND current=1").map { c ->
                skillDetails(c)
                    .put("owner", skillOwner(c))
                    .put(
                        "wrong",
                        rows(
                                """SELECT 1 FROM experience_event
            WHERE item=? AND revision=? AND kind='WRONG' LIMIT 1""",
                                c.id,
                                (c.revision - 1).toString(),
                            ) {
                                true
                            }
                            .isNotEmpty(),
                    )
            }
        val preferences =
            if (!o.keep) emptyList()
            else
                rows(
                    """SELECT p.uid,p.revision,p.text,h.uid IS NOT NULL FROM pref_metadata p
        LEFT JOIN hermes_preference h ON h.uid=p.uid AND h.revision=p.revision
        WHERE $GLOBAL_MEMORY ORDER BY p.rowid DESC"""
                ) {
                    if (!learningTextAllowed(it.getText(2))) return@rows null
                    obj(
                        "id" to it.getText(0),
                        "revision" to it.getLong(1),
                        "text" to it.getText(2),
                        "selected" to (it.getLong(3) == 1L),
                    )
                }
        val jobs =
            rows(
                """SELECT j.id,j.title,j.doc,j.version,j.n,j.revision,r.stage,r.reason,
        r.request_count,j.project,EXISTS(SELECT 1 FROM hermes_projection p WHERE p.kind='session'
        AND p.object_id=j.id AND p.consent=?),EXISTS(SELECT 1 FROM experience_evidence e WHERE e.job=j.id)
        FROM current_observation j JOIN review_run r ON r.job=j.id
        WHERE r.stage<>'ignored' AND j.consent=? ORDER BY j.n DESC""",
                o.epoch.toString(),
                o.epoch.toString(),
            ) {
                obj(
                    "id" to it.getText(0),
                    "title" to it.getText(1),
                    "doc" to it.getText(2),
                    "version" to it.getLong(3),
                    "n" to it.getLong(4),
                    "revision" to it.getLong(5),
                    "stage" to it.getText(6),
                    "reason" to it.getText(7),
                    "requests" to it.getLong(8),
                    "project" to it.getText(9),
                    "searchable" to (it.getLong(10) == 1L),
                    "linked" to (it.getLong(11) == 1L),
                )
            }
        val sync =
            rows(
                    "SELECT count(*),coalesce(sum(attempts>=2),0),coalesce(sum(op='erase'),0) FROM hermes_sync"
                ) {
                    obj(
                        "pending" to it.getLong(0),
                        "failed" to it.getLong(1),
                        "erase" to it.getLong(2),
                    )
                }
                .single()
        obj(
            "schemaVersion" to 1,
            "options" to o.json(),
            "paused" to !canStudy(),
            "remainingTasks" to (DAILY_TASKS - usage[0]),
            "remainingCalls" to (DAILY_CALLS - usage[1]),
            "tokens" to (usage[2] + usage[3]),
            "usage" to
                obj(
                    "input" to usage[2],
                    "output" to usage[3],
                    "uncertain" to (usage[1] - usage[4]),
                    "noMeter" to (usage[4] - usage[5]),
                    "metered" to usage[5],
                ),
            "drafts" to jsonList(pending),
            "methods" to jsonList(methods),
            "sync" to sync,
            "jobs" to jsonList(jobs),
            "preferences" to jsonList(preferences.filterNotNull()),
        )
    }

internal fun Library.withdrawStudy(args: JSONObject, revokeTurns: Boolean = false) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                check(args.studyFlag("confirmed")) { "STALE" }
                if (revokeTurns) {
                    val (doc, prior, own) =
                        rows(
                                "SELECT doc,prior,n FROM learning_job WHERE id=? AND extractor=2",
                                args.getString("id"),
                            ) { Triple(it.getText(0), it.getLong(1), it.getLong(2)) }
                            .singleOrNull() ?: error("STALE")
                    revokeHermesTurn(doc, prior)
                    revokeHermesTurn(doc, own)
                }
                exec(
                    """DELETE FROM learning_job WHERE id=? AND revision=? AND stage=? AND extractor=2
                AND NOT EXISTS(SELECT 1 FROM experience_evidence e WHERE e.job=learning_job.id)""",
                    args.getString("id"),
                    args.getLong("expectedRevision").toString(),
                    args.getString("stage"),
                )
                check(rows("SELECT changes()") { it.getLong(0) }.single() == 1L) { "STALE" }
            }
        }
    }
