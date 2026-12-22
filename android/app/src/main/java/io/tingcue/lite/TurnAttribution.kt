// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject

internal fun Library.createAttributionTables() {
    exec(
        """CREATE TABLE IF NOT EXISTS turn_attribution(
        n INTEGER PRIMARY KEY REFERENCES turns(n) ON DELETE CASCADE,
        identity TEXT NOT NULL,origin TEXT NOT NULL,revision INTEGER NOT NULL,quality TEXT NOT NULL)"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS meeting_context(
        meeting TEXT PRIMARY KEY REFERENCES meetings(id) ON DELETE CASCADE,scene TEXT NOT NULL,zone TEXT NOT NULL)"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS commitment(
        n INTEGER PRIMARY KEY REFERENCES turns(n) ON DELETE CASCADE,
        task TEXT UNIQUE REFERENCES followups(id) ON DELETE CASCADE)"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS pref_metadata(
        text TEXT PRIMARY KEY REFERENCES prefs(text) ON DELETE CASCADE,
        uid TEXT UNIQUE NOT NULL, doc TEXT,source_turn INTEGER, revision INTEGER NOT NULL,active INTEGER NOT NULL)"""
    )
    exec("CREATE INDEX IF NOT EXISTS pref_doc ON pref_metadata(doc)")
    exec(
        "INSERT OR IGNORE INTO pref_metadata SELECT text,lower(hex(randomblob(16))),NULL,NULL,1,1 FROM prefs"
    )
    exec(
        """CREATE TABLE IF NOT EXISTS learning_event(
        id INTEGER PRIMARY KEY, stamp INTEGER NOT NULL,action TEXT NOT NULL, source TEXT, item TEXT)"""
    )
    exec(
        "CREATE TABLE IF NOT EXISTS analyzed_turn(n INTEGER PRIMARY KEY REFERENCES turns(n) ON DELETE CASCADE,revision INTEGER NOT NULL)"
    )
    // Preserve only the exact still-attributed sources on upgrades from the first profile build.
    exec(
        """UPDATE meeting_style SET source_revision=coalesce((SELECT revision FROM turn_attribution
        WHERE n=meeting_style.source_turn AND identity='SELF' AND quality='clear'),0)
        WHERE source_revision=0 AND source_turn IS NOT NULL"""
    )
    // Existing unconfirmed jobs have no verified speaker. Never replay them after upgrade.
    exec(
        """DELETE FROM style_candidates WHERE doc IN (SELECT meeting FROM meeting_style m
        WHERE NOT EXISTS(SELECT 1 FROM turn_attribution a WHERE a.n=m.source_turn AND a.identity='SELF'))"""
    )
    exec(
        """UPDATE meeting_style SET claimed=1 WHERE version IS NOT NULL AND NOT EXISTS(
        SELECT 1 FROM turn_attribution a WHERE a.n=meeting_style.source_turn AND a.identity='SELF')"""
    )
}

internal fun Library.event(action: String, doc: String = "", item: String = "") {
    exec(
        "INSERT INTO learning_event(stamp,action,source,item) VALUES(?,?,?,?)",
        System.currentTimeMillis().toString(),
        action,
        doc,
        item,
    )
}

/** Keep a potentially stale summary available to its author for review, never for recall. */
internal fun Library.suspendSummary(meeting: String) {
    exec(
        "UPDATE docs SET enabled=0,updated=max(updated+1,?) WHERE id=?",
        System.currentTimeMillis().toString(),
        meeting,
    )
    exec("DELETE FROM followups WHERE status='draft' AND meeting=?", meeting)
}

internal fun Library.invalidatePersonalSource(meeting: String, keepCommitments: Boolean = false) {
    retireExperiences(meeting)
    invalidateMemories(meeting)
    removeStyleSource(meeting)
    exec("DELETE FROM style_candidates WHERE doc=?", meeting)
    exec("DELETE FROM meeting_style WHERE meeting=?", meeting)
    if (!keepCommitments)
        exec(
            "DELETE FROM followups WHERE status='draft' AND meeting=? AND id IN (SELECT task FROM commitment)",
            meeting,
        )
}

internal fun Library.speakers(meeting: String) =
    jsonList(
        readRows(
            """SELECT t.n,t.body,coalesce(a.identity,'UNKNOWN'),coalesce(a.revision,0),coalesce(a.origin,'legacy'),
       coalesce(t.start_sample,-1), coalesce(a.quality,'uncertain'),
       EXISTS(SELECT 1 FROM turns h WHERE h.meeting=t.meeting AND h.role='coach' AND h.n<t.n),
       EXISTS(SELECT 1 FROM recording_gaps g WHERE g.meeting=t.meeting)
       FROM turns t LEFT JOIN turn_attribution a ON a.n=t.n WHERE t.meeting=? AND t.role='room' ORDER BY t.n""",
            meeting,
        ) {
            obj(
                "n" to it.getLong(0),
                "text" to it.getText(1),
                "identity" to it.getText(2),
                "revision" to it.getLong(3),
                "origin" to it.getText(4),
                "start" to it.getLong(5),
                "clear" to (it.getText(6)=="clear"),
                "assisted" to (it.getLong(7)==1L),
                "gap" to (it.getLong(8)==1L),
            )
        }
    )

internal fun Library.roomLine(
    id: String,
    text: String,
    range: LongRange? = null,
    identity: Identity = Identity.UNKNOWN,
    clear: Boolean = true,
): Long =
    synchronized(this) {
        transaction {
            val row = line(id, "room", text, range)
            exec(
                "INSERT INTO turn_attribution VALUES(?,?,?,1,?)",
                row.toString(),
                if (clear) identity.name else "UNKNOWN",
                if (!clear || identity == Identity.UNKNOWN) "unassigned" else "matcher",
                if (clear) "clear" else "uncertain",
            )
            row
        }
    }

internal fun Library.correctSpeaker(args: JSONObject): Boolean =
    synchronized(this) {
        val meeting = args.getString("meeting")
        val n = args.getLong("n").toString()
        val op = UUID.fromString(args.getString("opId")).toString()
        val identity = Identity.valueOf(args.getString("identity"))
        sourceTransaction {
            if (rows("SELECT 1 FROM personal_operation WHERE id=?", op) { true }.isNotEmpty())
                return@sourceTransaction true
            val old =
                rows(
                        """SELECT coalesce(a.revision,0) FROM turns t JOIN meetings m ON m.id=t.meeting
            LEFT JOIN turn_attribution a ON a.n=t.n
            WHERE t.meeting=? AND t.n=? AND t.role='room' AND m.state<>'active'""",
                        meeting,
                        n,
                    ) {
                        it.getLong(0)
                    }
                    .singleOrNull() ?: error("SOURCE_GONE")
            check(args.getLong("expectedRevision") == old) { "STALE" }
            val text = args.optString("text").trim()
            val textChanged =
                args.has("text") &&
                    rows("SELECT body FROM turns WHERE n=?", n) { it.getText(0) }.single() != text
            if (textChanged) {
                suspendSummary(meeting)
                require(text.length in 1..4000) { "LIMIT" }
                exec("UPDATE turns SET body=? WHERE n=?", text, n)
            }
            exec("DELETE FROM hermes_feedback WHERE turn IN (SELECT turn FROM hermes_cue WHERE question=?)", n)
            invalidatePersonalSource(meeting, keepCommitments = true)
            exec(
                """INSERT INTO turn_attribution VALUES(?,?,'manual',?,'uncertain')
              ON CONFLICT(n) DO UPDATE SET identity=excluded.identity,origin='manual',revision=excluded.revision""",
                n,
                identity.name,
                (old + 1).toString(),
            )
            exec("INSERT INTO personal_operation VALUES(?,?)", op, (old + 1).toString())
            event("corrected", meeting)
            commitmentDrafts(meeting, args.getLong("n"), textChanged)
            true
        }
    }

/** Manual analysis requires a current, explicitly corrected source. Never sweep old room audio. */
internal fun Library.queueConfirmedTurn(
    meeting: String,
    n: Long,
    revision: Long,
    consent: Long,
): Boolean =
    synchronized(this) {
        transaction {
            val source =
                rows(
                        """SELECT d.updated,coalesce(nullif(c.scene,''),'discussion') FROM turns t
         JOIN docs d ON d.id=t.meeting JOIN meetings m ON m.id=d.id
         JOIN turn_attribution a ON t.n=a.n LEFT JOIN meeting_context c ON c.meeting=m.id
         WHERE d.id=? AND d.enabled=1 AND t.n=? AND t.role='room' AND m.state='archived'
          AND a.origin='manual' AND a.identity='SELF' AND a.revision=? AND a.quality='clear'
          AND NOT EXISTS(SELECT 1 FROM personal_consent WHERE feature='paused' AND enabled=1)
          AND NOT EXISTS(SELECT 1 FROM analyzed_turn j WHERE j.n=t.n AND j.revision=a.revision)""",
                        meeting,
                        n.toString(),
                        revision.toString(),
                    ) {
                        it.getLong(0) to it.getText(1)
                    }
                    .singleOrNull() ?: return@transaction false
            val style = styleSource(meeting) == n
            val decision = considerDecision(meeting, consent, n)
            if (!style && !decision) return@transaction false
            exec(
                "INSERT OR REPLACE INTO analyzed_turn VALUES(?,?)",
                n.toString(),
                revision.toString(),
            )
            if (style)
                exec(
                    "INSERT OR REPLACE INTO meeting_style(meeting,scene,consent,source_turn,version,source_revision) VALUES(?,?,?,?,?,?)",
                    meeting,
                    source.second,
                    consent.toString(),
                    n.toString(),
                    source.first.toString(),
                    revision.toString(),
                )
            event("queued", meeting)
            true
        }
    }

/**
 * Resolve live candidates on demand. The log contains identifiers, never a second copy of a quote.
 */
internal fun Library.history(before: Long, consent: Long = -1L) =
    jsonList(
        readRows(
            """SELECT e.id,e.stamp,e.action,coalesce(d.title,''),
            coalesce(c.suggestion,pm.body,CASE WHEN p.active=1 THEN p.text END,''),
            CASE WHEN c.doc IS NOT NULL THEN 'style' WHEN pm.status='pending' THEN 'memory' ELSE '' END,
            coalesce(s.scene,pm.scene,''),coalesce(m.lang,pm.lang,''),coalesce(t.body,'')
            FROM learning_event e LEFT JOIN docs d ON d.id=e.source
            LEFT JOIN pref_metadata p ON p.uid=e.item
            LEFT JOIN personal_memory pm ON pm.id=e.item AND pm.status<>'invalid'
                AND (e.action<>'candidate' OR (pm.status='pending' AND EXISTS(
                    SELECT 1 FROM memory_source ms JOIN decision_signal ds ON ds.doc=ms.doc AND ds.n=ms.n
                    WHERE ms.item=pm.id AND ds.consent=?)))
            LEFT JOIN meeting_style s ON s.meeting=e.source AND s.consent=? AND s.version=d.updated AND d.enabled=1
                AND e.action='candidate' AND e.item=('style:'||s.source_turn||':'||s.source_revision)
            LEFT JOIN style_candidates c ON c.doc=s.meeting AND c.consent=s.consent
            LEFT JOIN meetings m ON m.id=c.doc
            LEFT JOIN turns t ON t.n=s.source_turn AND t.meeting=m.id
            WHERE e.id<? ORDER BY e.id DESC LIMIT 31""",
            consent.toString(),
            consent.toString(),
            before.toString(),
        ) {
            obj(
                "id" to it.getLong(0),
                "stamp" to it.getLong(1),
                "action" to it.getText(2),
                "title" to it.getText(3),
                "text" to it.getText(4),
                "review" to it.getText(5),
                "scene" to it.getText(6),
                "lang" to it.getText(7),
                "sample" to styleExample(it.getText(8)).orEmpty(),
            )
        }
    )

internal fun Library.learningSummary(consent: Long) =
    readRows(
            """SELECT
        (SELECT count(*) FROM (SELECT 1 FROM reviewable_style WHERE consent=? GROUP BY project,scene,lang,suggestion)),
        (SELECT count(*) FROM personal_memory WHERE status='pending' AND EXISTS(
            SELECT 1 FROM memory_source ms JOIN decision_signal ds ON ds.doc=ms.doc AND ds.n=ms.n
            WHERE ms.item=personal_memory.id AND ds.consent=?)),
        (SELECT count(*) FROM meeting_style s JOIN docs d ON s.meeting=d.id
            WHERE s.consent=? AND s.version=d.updated AND d.enabled=1 AND s.claimed=0)""",
            consent.toString(),
            consent.toString(),
            consent.toString(),
        ) {
            obj("style" to it.getLong(0), "memory" to it.getLong(1), "queued" to it.getLong(2))
        }
        .single()

/** Keep notes, accepted tasks and manual rules. No history may silently acquire identity again. */
internal fun Library.eraseSpeakerHistory() =
    synchronized(this) {
        sourceTransaction {
            eraseExperiences()
            exec(
                "DELETE FROM followups WHERE status='draft' AND id IN (SELECT task FROM commitment)"
            )
            exec("DELETE FROM commitment")
            exec(
                "DELETE FROM prefs WHERE text IN (SELECT text FROM pref_metadata WHERE doc IS NOT NULL)"
            )
            exec("DELETE FROM personal_memory WHERE origin='derived'")
            for (table in
                listOf(
                    "style_candidates",
                    "meeting_style",
                    "analyzed_turn",
                    "decision_signal",
                    "turn_attribution",
                    "learning_event",
                )) {
                exec("DELETE FROM " + table)
            }
            exec("DELETE FROM tip_source WHERE kind='style' OR kind='memory'")
        }
    }

internal fun Library.controlPreference(args: JSONObject) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                val uid = args.getString("uid")
                val row =
                    rows(
                            "SELECT revision,active,coalesce(doc,'') FROM pref_metadata WHERE uid=?",
                            uid,
                        ) {
                            Triple(it.getLong(0), it.getLong(1) == 1L, it.getText(2))
                        }
                        .singleOrNull() ?: error("STALE")
                check(row.first == args.getLong("expectedRevision")) { "STALE" }
                val action = args.getString("action")
                when (action) {
                    "pause" -> {
                        check(row.second)
                        exec(
                            "UPDATE pref_metadata SET active=0,revision=revision+1 WHERE uid=?",
                            uid,
                        )
                    }
                    "resume",
                    "detach" -> {
                        check(!row.second)
                        if (action == "detach") {
                            check(row.third.isNotBlank() && args.getBoolean("confirmed"))
                            exec("DELETE FROM pref_evidence WHERE uid=?", uid)
                            exec(
                                "UPDATE pref_metadata SET doc=NULL,source_turn=NULL WHERE uid=?",
                                uid,
                            )
                        } else
                            check(row.third.isEmpty() || styleEvidence(uid).isNotEmpty()) {
                                "SOURCE_GONE"
                            }
                        val rule =
                            rows(
                                    """SELECT p.text,coalesce(s.scene,''),coalesce(s.lang,'') FROM pref_metadata p LEFT JOIN pref_scope s ON s.text=p.text WHERE p.uid=?""",
                                    uid,
                                ) {
                                    obj(
                                        "uid" to uid,
                                        "text" to it.getText(0),
                                        "scene" to it.getText(1),
                                        "lang" to it.getText(2),
                                    )
                                }
                                .single()
                        check(styleConflicts(rule).isEmpty()) { "CONFLICT" }
                        exec(
                            "UPDATE pref_metadata SET active=1,revision=revision+1 WHERE uid=?",
                            uid,
                        )
                    }
                    else -> error("invalid")
                }
                event(if (action == "pause") "paused" else "resumed", item = uid)
            }
        }
        preferenceDetails()
    }
