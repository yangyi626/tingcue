// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

internal fun Library.describeCard(c: MethodCard): JSONObject {
    val evidence =
        rows(
            """SELECT j.doc,j.version,j.title,j.n,j.revision,j.signal,j.body,j.role,j.started,
        j.prior,j.prior_revision FROM current_observation j JOIN experience_evidence e ON j.id=e.job
        WHERE e.item=? AND e.revision=? ORDER BY j.started DESC,j.n DESC""",
            c.id,
            c.revision.toString(),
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
    val history =
        cards("id=? AND current=0", c.id).map {
            obj(
                "revision" to it.revision,
                "method" to it.action,
                "status" to it.status,
                "judgment" to it.judgment,
                "boundary" to it.boundary,
            )
        }
    return obj(
        "id" to c.id,
        "revision" to c.revision,
        "project" to c.scope.project,
        "scene" to c.scope.scene,
        "lang" to c.scope.lang,
        "goal" to c.goal.name,
        "status" to c.status,
        "judgment" to c.judgment,
        "method" to c.action,
        "reasoning" to c.reasoning,
        "boundary" to c.boundary,
        "expires" to c.expires,
        "sources" to jsonList(evidence),
        "history" to jsonList(history),
        "events" to reviewEvents(c),
    )
}

internal fun Library.deliveryBoard() =
    synchronized(this) {
        val jobs =
            rows(
                """SELECT id,title,stage,project FROM current_observation j
        WHERE extractor=1 AND stage<>'ignored' AND NOT EXISTS(SELECT 1 FROM experience_evidence WHERE job=j.id)
        ORDER BY n DESC"""
            ) {
                obj(
                    "id" to it.getText(0),
                    "title" to it.getText(1),
                    "stage" to it.getText(2),
                    "project" to it.getText(3),
                )
            }
        obj(
            "cards" to jsonList(cards("current=1 AND realm=''").map { describeCard(it) }),
            "jobs" to jsonList(jobs),
        )
    }

internal fun TingCue.experienceCall(method: String, args: JSONObject): Any {
    check(deliveryLab) { "UNSUPPORTED" }
    val consent = if (styleOptIn) styleConsent else -1L
    return when (method) {
        "experience.preview",
        "experience.queue" -> {
            check(keys.configured()) { "noKey" }
            check(styleWindow()() && !contextFence.blocked && !erasing) { "BUSY" }
            if (method == "experience.preview") library.deliveryPreview(args, consent)
            else library.queueDelivery(args, consent).also { if (it) main.post { resumeStyles() } }
        }
        "experience.review" -> {
            library.reviewDelivery(args, consent)
            library.deliveryBoard()
        }
        "experience.cancel" ->
            synchronized(library) {
                check(args.getBoolean("confirmed")) { "STALE" }
                library.exec(
                    """DELETE FROM learning_job WHERE id=? AND extractor=1 AND stage=?
                AND NOT EXISTS(SELECT 1 FROM experience_evidence WHERE job=learning_job.id)""",
                    args.getString("id"),
                    args.getString("stage"),
                )
                check(library.rows("SELECT changes()") { it.getLong(0) }.single() == 1L) { "STALE" }
                library.deliveryBoard()
            }
        "experience.trail" ->
            library.decisionTrail(args.getString("project"), args.getString("query"))
        "experience.choices" -> library.outcomeChoices(args)
        "experience.feedback" -> library.personalFeedback(args)
        "experience.list" -> library.deliveryBoard()
        else -> error("invalid")
    }
}
