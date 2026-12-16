// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

internal enum class MethodEvent {
    SHOWN,
    PLAYED,
    ADOPTED,
    USEFUL,
    KNOWN,
    WRONG,
    DISTURBING,
    POSSIBLE_GAP,
    RESOLVED,
    UNRESOLVED,
}

private val results = setOf(MethodEvent.RESOLVED, MethodEvent.UNRESOLVED)
private val feedback =
    setOf(
        MethodEvent.ADOPTED,
        MethodEvent.USEFUL,
        MethodEvent.KNOWN,
        MethodEvent.WRONG,
        MethodEvent.DISTURBING,
    )

/** Only later manually checked statements can substantiate a result. No text is copied. */
private fun Library.resultCards(doc: String, n: Long, revision: Long) =
    cards(
            """current=1 AND realm='' AND status='active'
    AND (expires=0 OR expires>?) AND EXISTS(
       SELECT 1 FROM turns t JOIN turn_attribution a ON a.n=t.n AND a.origin='manual'
       AND a.quality='clear' AND a.identity='SELF' AND a.revision=?
       JOIN docs d ON d.id=t.meeting AND d.enabled=1 AND d.project=experience.project
       JOIN meetings m ON m.id=d.id AND m.state='archived' AND m.lang=experience.lang
       JOIN meeting_context c ON c.meeting=d.id AND c.scene=experience.scene
       WHERE t.role='room' AND t.n=? AND d.id=? AND m.started>experience.stamp)""",
            System.currentTimeMillis().toString(),
            revision.toString(),
            n.toString(),
            doc,
        )
        .filter { validEvidence(it) }

internal fun Library.outcomeChoices(args: JSONObject) =
    synchronized(this) {
        check(!allowed("paused")) { "BUSY" }
        val doc = args.getString("meeting")
        jsonList(
            resultCards(doc, args.getLong("n"), args.getLong("revision")).map { c ->
                obj(
                    "id" to c.id,
                    "revision" to c.revision,
                    "method" to c.action,
                    "version" to
                        rows("SELECT updated FROM docs WHERE id=?", doc) { it.getLong(0) }.single(),
                )
            }
        )
    }

internal fun Library.recordMethodEvent(
    id: String,
    revision: Long,
    round: Long,
    kind: MethodEvent,
    enabled: Boolean = false,
    evidence: MethodSource? = null,
) =
    synchronized(this) {
        if (
            !enabled ||
                allowed("paused") ||
                round < 0 ||
                rows("SELECT 1 FROM erase_job") { true }.isNotEmpty()
        )
            return@synchronized false
        transaction {
            val card =
                cards(
                        "current=1 AND realm='' AND status='active' AND id=? AND revision=?",
                        id,
                        revision.toString(),
                    )
                    .singleOrNull() ?: return@transaction false
            if (
                !validEvidence(card) ||
                    (card.expires != 0L && card.expires <= System.currentTimeMillis())
            )
                return@transaction false
            val proofRequired = kind in results || kind == MethodEvent.POSSIBLE_GAP
            if (proofRequired && evidence == null) return@transaction false
            if (evidence != null) {
                if (
                    rows(
                            """SELECT 1 FROM docs d JOIN meetings m ON d.id=m.id
                JOIN meeting_context c ON c.meeting=m.id JOIN turns t ON t.meeting=m.id
                JOIN turn_attribution a ON a.n=t.n
                WHERE d.id=? AND d.enabled=1 AND d.updated=? AND d.project=? AND m.lang=? AND c.scene=?
                AND m.state='archived' AND t.n=? AND a.revision=? AND t.role='room' AND a.quality='clear'""",
                            evidence.doc,
                            evidence.version.toString(),
                            card.scope.project,
                            card.scope.lang,
                            card.scope.scene,
                            evidence.turn.toString(),
                            evidence.revision.toString(),
                        ) {
                            true
                        }
                        .isEmpty()
                )
                    return@transaction false
                if (
                    kind in results &&
                        card !in resultCards(evidence.doc, evidence.turn, evidence.revision)
                )
                    return@transaction false
            }
            val key = arrayOf(id, revision.toString(), round.toString())
            if (kind in results)
                exec(
                    "DELETE FROM experience_event WHERE item=? AND revision=? AND round=? AND kind IN ('RESOLVED','UNRESOLVED')",
                    *key,
                )
            exec(
                """INSERT OR IGNORE INTO experience_event VALUES(?,?,?,?,?,nullif(?,''))""",
                *key,
                kind.name,
                System.currentTimeMillis().toString(),
                evidence?.turn?.toString().orEmpty(),
            )
            true
        }
    }

internal fun Library.reviewEvents(c: MethodCard) =
    jsonList(
        rows(
            """SELECT e.kind,e.revision,e.round,t.n,d.id,d.updated,d.title,t.body,a.revision,a.identity
       FROM experience_event e LEFT JOIN turns t ON t.n=e.source
       LEFT JOIN docs d ON d.id=t.meeting AND d.enabled=1 AND d.project=?
       LEFT JOIN turn_attribution a ON a.n=t.n
       WHERE e.item=? AND (e.source IS NULL OR d.id IS NOT NULL) ORDER BY e.stamp DESC,e.rowid DESC""",
            c.scope.project,
            c.id,
        ) {
            val event =
                obj("kind" to it.getText(0), "revision" to it.getLong(1), "round" to it.getLong(2))
            if (!it.isNull(3))
                event.put(
                    "source",
                    obj(
                        "doc" to it.getText(4),
                        "version" to it.getLong(5),
                        "title" to it.getText(6),
                        "n" to it.getLong(3),
                        "response" to it.getText(7),
                        "revision" to it.getLong(8),
                        "identity" to it.getText(9),
                    ),
                )
            event
        }
    )

internal fun Library.personalFeedback(args: JSONObject) =
    synchronized(this) {
        val id = args.getString("id")
        val rev = args.getLong("expectedRevision")
        val kind = MethodEvent.valueOf(args.getString("kind"))
        val source =
            if (kind in results) {
                check(args.getBoolean("confirmed"))
                MethodSource(
                    args.getString("meeting"),
                    args.getLong("version"),
                    args.getLong("n"),
                    args.getLong("revision"),
                )
            } else {
                require(kind in feedback)
                null
            }
        val round = source?.turn ?: 0L
        if (args.optBoolean("undo")) {
            exec(
                "DELETE FROM experience_event WHERE item=? AND revision=? AND round=? AND kind=?",
                id,
                rev.toString(),
                round.toString(),
                kind.name,
            )
        } else check(recordMethodEvent(id, rev, round, kind, true, source)) { "STALE" }
        deliveryBoard()
    }

/**
 * Explicit local query, never an enrollment scan. Scope and exact quote survive a source jump. Last
 * edited is not necessarily the effective date. Keep the wording, including negation.
 */
internal fun Library.decisionTrail(project: String, query: String): org.json.JSONArray {
    require(
        project.isNotBlank() && project.length <= 120 && query.isNotBlank() && query.length <= 80
    )
    return jsonList(
        readRows(
            """SELECT id,updated,title,body,
        (SELECT count(*) FROM doc_history h WHERE h.doc=d.id) FROM docs d
        WHERE project=? AND enabled=1 AND instr(lower(body),lower(?))>0
        ORDER BY updated DESC,id LIMIT 50""",
            project,
            query,
        ) {
            val body = it.getText(3)
            val index = body.lastIndexOf(query, ignoreCase = true)
            val start = (index - 70).coerceAtLeast(0)
            val quote =
                body.substring(start, (index + query.length + 100).coerceAtMost(body.length))
            obj(
                "doc" to it.getText(0),
                "version" to it.getLong(1),
                "title" to it.getText(2),
                "offset" to start,
                "quote" to quote,
                "changes" to it.getLong(4),
            )
        }
    )
}
