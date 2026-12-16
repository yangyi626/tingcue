// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Only keys and revisions are persisted. The original words are resolved at read time. */
internal fun Library.createStyleSources() {
    exec(
        """CREATE TABLE IF NOT EXISTS pref_evidence(
        uid TEXT REFERENCES pref_metadata(uid) ON DELETE CASCADE,
        doc TEXT REFERENCES docs(id) ON DELETE CASCADE, version INTEGER NOT NULL,
        n INTEGER REFERENCES turns(n) ON DELETE CASCADE, revision INTEGER NOT NULL,
        PRIMARY KEY(uid,doc))"""
    )
    exec("CREATE INDEX IF NOT EXISTS pref_origin ON pref_evidence(doc)")
    exec(
        """CREATE VIEW IF NOT EXISTS current_pref_source AS
        SELECT e.*,d.title,t.body,d.project FROM pref_evidence e
        JOIN docs d ON d.id=e.doc AND d.updated=e.version AND d.enabled=1
        JOIN turns t ON t.n=e.n AND t.meeting=e.doc AND t.role='room'
        JOIN turn_attribution a ON a.n=e.n AND a.revision=e.revision AND a.identity='SELF' AND a.quality='clear'"""
    )
    // Backfill only active rules with verified provenance. Never revive a discarded link.
    exec(
        """INSERT OR IGNORE INTO pref_evidence
        SELECT p.uid,p.doc,d.updated,p.source_turn,a.revision FROM pref_metadata p
        JOIN docs d ON d.id=p.doc AND d.enabled=1 JOIN turns t ON t.meeting=p.doc AND t.n=p.source_turn AND t.role='room'
        JOIN turn_attribution a ON a.n=t.n AND a.identity='SELF' AND a.quality='clear'
        WHERE p.active=1 AND NOT EXISTS(SELECT 1 FROM pref_evidence WHERE uid=p.uid)"""
    )
    exec(
        """CREATE VIEW IF NOT EXISTS reviewable_style AS
        SELECT c.doc,c.suggestion,c.consent,s.scene,m.lang,s.source_turn AS n,s.source_revision AS revision,
        d.title,d.updated AS version,d.project,t.body,a.origin
        FROM style_candidates c JOIN docs d ON d.id=c.doc AND d.enabled=1
        JOIN meeting_style s ON s.meeting=c.doc AND s.version=d.updated AND s.consent=c.consent
        JOIN meetings m ON m.id=c.doc AND m.state='archived'
        JOIN turns t ON t.n=s.source_turn AND t.meeting=m.id AND t.role='room'
        JOIN turn_attribution a ON a.n=t.n AND a.identity='SELF' AND a.quality='clear' AND a.revision=s.source_revision"""
    )
}

internal data class StyleSource(
    val doc: String,
    val version: String,
    val n: String,
    val revision: String,
    val title: String,
    val sample: String,
) {
    fun describe() = obj("title" to title, "sample" to sample, "doc" to doc)
}

internal data class StyleGroup(
    val text: String,
    val scene: String,
    val lang: String,
    val project: String,
    val origin: String,
    val sources: List<StyleSource>,
    val consent: Long,
) {
    val id
        get() = sources.first().doc

    // Bind a confirmation to exactly the items the person reviewed, including after a correction.
    val key by lazy {
        val bytes =
            jsonList(
                    listOf(text, scene, lang, project, consent.toString()) +
                        sources.flatMap { listOf(it.doc, it.version, it.n, it.revision) }
                )
                .toString()
                .toByteArray()
        android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(bytes),
            android.util.Base64.NO_WRAP,
        )
    }

    fun describe() =
        obj(
            "id" to id,
            "title" to sources.first().title,
            "text" to text,
            "scene" to scene,
            "lang" to lang,
            "project" to project,
            "sample" to sources.first().sample,
            "origin" to origin,
            "reviewKey" to key,
            "sources" to jsonList(sources.map { it.describe() }),
        )
}

internal fun Library.styleGroups(consent: Long): List<StyleGroup> =
    rows(
            """SELECT doc,version,n,revision,title,body,suggestion,scene,lang,project,origin
        FROM reviewable_style WHERE consent=? ORDER BY version DESC,doc""",
            consent.toString(),
        ) { row ->
            List(11) { row.getText(it) }
        }
        .groupBy { it.subList(6, 10) }
        .map { (scope, rows) ->
            StyleGroup(
                scope[0],
                scope[1],
                scope[2],
                scope[3],
                if (rows.all { it[10] == "manual" }) "manual" else "matcher",
                rows.map {
                    StyleSource(it[0], it[1], it[2], it[3], it[4], styleExample(it[5]).orEmpty())
                },
                consent,
            )
        }

internal fun Library.reviewableStyles(consent: Long) =
    synchronized(this) { jsonList(styleGroups(consent).map { it.describe() }) }

internal fun Library.reviewedGroup(args: JSONObject, consent: Long): StyleGroup {
    val id = args.getString("candidate")
    return styleGroups(consent).singleOrNull {
        it.id == id && it.key == args.optString("reviewKey")
    } ?: error("STALE")
}

internal fun Library.styleEvidence(uid: String) =
    rows(
        "SELECT doc,version,n,revision,title,body FROM current_pref_source WHERE uid=? ORDER BY version DESC,doc",
        uid,
    ) {
        StyleSource(
            it.getText(0),
            it.getText(1),
            it.getText(2),
            it.getText(3),
            it.getText(4),
            styleExample(it.getText(5)).orEmpty(),
        )
    }

internal fun Library.linkStyle(uid: String, source: StyleSource) {
    exec(
        "INSERT OR IGNORE INTO pref_evidence VALUES(?,?,?,?,?)",
        uid,
        source.doc,
        source.version,
        source.n,
        source.revision,
    )
}

internal fun Library.removeStyleSource(doc: String) {
    val affected =
        rows(
            """SELECT uid FROM pref_metadata WHERE doc=? OR uid IN
        (SELECT uid FROM pref_evidence WHERE doc=?)""",
            doc,
            doc,
        ) {
            it.getText(0)
        }
    if (affected.isEmpty()) return
    exec("DELETE FROM pref_evidence WHERE doc=?", doc)
    for (uid in affected) {
        val next = styleEvidence(uid).firstOrNull()
        if (next == null)
            exec("UPDATE pref_metadata SET active=0,revision=revision+1 WHERE uid=?", uid)
        else
            exec(
                "UPDATE pref_metadata SET doc=?,source_turn=?,revision=revision+1 WHERE uid=?",
                next.doc,
                next.n,
                uid,
            )
    }
}

internal fun Library.styleOperation(args: JSONObject, action: () -> Unit) {
    val op = UUID.fromString(args.getString("opId")).toString()
    if (rows("SELECT 1 FROM personal_operation WHERE id=?", op) { true }.isNotEmpty()) return
    action()
    exec(
        "INSERT INTO personal_operation VALUES(?,?)",
        op,
        (args.optLong("expectedRevision", 0) + 1).toString(),
    )
}

internal fun Library.ignoreStyle(args: JSONObject, consent: Long) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                for (source in reviewedGroup(args, consent).sources) dismissCandidate(source.doc)
            }
        }
        reviewableStyles(consent)
    }

internal data class StyleConflict(val uid: String, val revision: Long, val text: String) {
    fun describe() = obj("uid" to uid, "revision" to revision, "text" to text)
}

internal fun Library.styleConflicts(args: JSONObject): List<StyleConflict> =
    synchronized(this) {
        val text = args.optString("text").trim()
        if (text.isEmpty()) return@synchronized emptyList()
        val project =
            rows(
                    """SELECT project FROM docs WHERE id=? OR id=(SELECT doc FROM pref_metadata WHERE uid=?)""",
                    args.optString("candidate"),
                    args.optString("uid"),
                ) {
                    it.getText(0)
                }
                .firstOrNull()
                .orEmpty()
        rows(
                """SELECT p.uid,p.revision,p.text FROM pref_metadata p LEFT JOIN pref_scope s ON s.text=p.text
        LEFT JOIN docs d ON d.id=p.doc WHERE p.active=1 AND p.uid<>? AND coalesce(s.scene,'')=?
        AND coalesce(s.lang,'')=? AND coalesce(d.project,'')=? ORDER BY p.uid""",
                args.optString("uid"),
                args.optString("scene"),
                args.optString("lang"),
                project,
            ) {
                StyleConflict(it.getText(0), it.getLong(1), it.getText(2))
            }
            .filter { StyleEvidence.conflicts(it.text, text) }
    }

internal fun Library.checkStyleReplacement(args: JSONObject) {
    val expected = args.optJSONArray("replace") ?: JSONArray()
    val conflicts = styleConflicts(args)
    if (conflicts.isNotEmpty() && expected.length() == 0) error("CONFLICT")
    check(
        expected.length() == conflicts.size &&
            conflicts.withIndex().all { (i, c) ->
                val row = expected.getJSONObject(i)
                row.optString("uid") == c.uid && row.optLong("revision") == c.revision
            }
    ) {
        "STALE"
    }
    for (conflict in conflicts) {
        exec("UPDATE pref_metadata SET active=0,revision=revision+1 WHERE uid=?", conflict.uid)
        event("paused", item = conflict.uid)
    }
}

// New evidence can support an already approved rule in exactly the same scope.
// Do not bind an independent manual rule or reactivate an invalidated one.
internal fun Library.supportStyle(task: StyleTask, suggestion: String): Boolean {
    val uid =
        rows(
                """SELECT p.uid FROM pref_metadata p JOIN pref_scope r ON r.text=p.text
        JOIN current_pref_source prior ON prior.uid=p.uid
        JOIN docs d ON d.id=? AND d.project=prior.project
        JOIN meeting_style s ON s.meeting=d.id AND s.scene=r.scene
        WHERE p.text=? AND r.lang=? LIMIT 1""",
                task.id,
                suggestion,
                task.lang,
            ) {
                it.getText(0)
            }
            .firstOrNull() ?: return false
    exec(
        "INSERT OR IGNORE INTO pref_evidence VALUES(?,?,?,?,?)",
        uid,
        task.id,
        task.version.toString(),
        task.turn.toString(),
        task.revision.toString(),
    )
    if (rows("SELECT changes()") { it.getLong(0) }.single() == 1L) {
        exec("UPDATE pref_metadata SET revision=revision+1 WHERE uid=?", uid)
        event("supported", task.id, uid)
    }
    return true
}
