// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

private val evaluations =
    mapOf(
        "helpful" to MethodEvent.USEFUL,
        "repeated" to MethodEvent.KNOWN,
        "wrong" to MethodEvent.WRONG,
        "intrusive" to MethodEvent.DISTURBING,
    )

internal fun Library.createHermesFeedback() {
    exec(
        """CREATE TABLE IF NOT EXISTS hermes_cue(
        turn INTEGER PRIMARY KEY REFERENCES hermes_feedback(turn) ON DELETE CASCADE,
        question INTEGER NOT NULL REFERENCES turns(n) ON DELETE CASCADE,
        version INTEGER NOT NULL DEFAULT 0, rating TEXT NOT NULL DEFAULT '', ordinal INTEGER)"""
    )
    if ("ordinal" !in rows("PRAGMA table_info(hermes_cue)") { it.getText(1) })
        exec("ALTER TABLE hermes_cue ADD COLUMN ordinal INTEGER")
    // Keep the empty coach row as a boundary. Later speech may echo the deleted advice and
    // must never be reclassified as independent evidence. Room turns are the user's record.
    exec(
        """CREATE TRIGGER IF NOT EXISTS remove_method_advice AFTER DELETE ON hermes_cue BEGIN
        DELETE FROM tip_source WHERE turn=OLD.ordinal AND meeting IN
            (SELECT meeting FROM turns WHERE n=OLD.turn AND role='coach');
        DELETE FROM tip_quote WHERE answer_n=OLD.turn;
        UPDATE turns SET body='' WHERE n=OLD.turn AND role='coach';
        END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS unlink_hermes_feedback BEFORE DELETE ON hermes_feedback BEGIN
        DELETE FROM cue_feedback WHERE n=OLD.turn;
        DELETE FROM experience_event WHERE item=OLD.item AND revision=OLD.revision AND round=CAST(OLD.turn AS TEXT);
        END"""
    )
}

// The exact question and answer stay in turns. No copied text in analytics or ratings.
private fun Library.cueEvent(turn: Long, kind: MethodEvent) {
    exec(
        """INSERT OR IGNORE INTO experience_event(item,revision,round,kind,stamp,source)
        SELECT item,revision,CAST(turn AS TEXT),?,?,turn FROM hermes_feedback WHERE turn=?""",
        kind.name,
        System.currentTimeMillis().toString(),
        turn.toString(),
    )
}

/** Called within the cue's writer transaction, only for a validated method used by this answer. */
internal fun Library.linkSkillCue(
    turn: Long,
    question: Long,
    item: String,
    revision: Long,
    played: Boolean,
    ordinal: Int = 0,
): Boolean {
    exec(
        """INSERT OR IGNORE INTO hermes_feedback(turn,item,revision)
        SELECT t.n,e.id,e.revision FROM turns t JOIN turns q ON q.meeting=t.meeting AND q.role='room'
        JOIN experience e ON e.current=1 AND e.realm<>'' AND e.status='active'
        JOIN hermes_projection p ON p.object_id=e.id AND p.revision=e.revision AND p.scope=e.realm AND p.kind='skill'
        JOIN hermes_settings h ON h.apply_methods=1 AND p.profile=h.profile AND p.consent=h.epoch
        WHERE t.n=? AND t.role='coach' AND t.body=e.action AND q.n=? AND q.n<t.n AND e.id=? AND e.revision=?
        AND (e.expires=0 OR e.expires>?)
        AND NOT EXISTS(SELECT 1 FROM personal_consent WHERE feature='paused' AND enabled=1)
        AND NOT EXISTS(SELECT 1 FROM erase_job)""",
        turn.toString(),
        question.toString(),
        item,
        revision.toString(),
        System.currentTimeMillis().toString(),
    )
    if (rows("SELECT changes()") { it.getLong(0) }.single() != 1L) return false
    exec(
        "INSERT INTO hermes_cue(turn,question,ordinal) VALUES(?,?,?)",
        turn.toString(),
        question.toString(),
        ordinal.toString(),
    )
    cueEvent(turn, MethodEvent.SHOWN)
    if (played) cueEvent(turn, MethodEvent.PLAYED)
    return true
}

internal fun Library.markSkillPlayed(turn: Long) =
    synchronized(this) { cueEvent(turn, MethodEvent.PLAYED) }

internal fun Library.cueSkill(turn: Long) =
    rows(
            """SELECT f.item,f.revision,c.version,q.body,e.action,c.rating,
    EXISTS(SELECT 1 FROM experience_event u WHERE u.item=f.item AND u.revision=f.revision
        AND u.round=CAST(f.turn AS TEXT) AND u.kind='PLAYED')
    FROM hermes_feedback f JOIN hermes_cue c ON c.turn=f.turn
    JOIN experience e ON e.id=f.item AND e.revision=f.revision JOIN turns q ON q.n=c.question
    WHERE f.turn=?""",
            turn.toString(),
        ) {
            obj(
                "id" to it.getText(0),
                "revision" to it.getLong(1),
                "version" to it.getLong(2),
                "question" to it.getText(3),
                "method" to it.getText(4),
                "rating" to it.getText(5),
                "played" to (it.getLong(6) == 1L),
            )
        }
        .singleOrNull()

internal fun Library.rateSkillCue(args: JSONObject) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                val turn = args.getLong("turn")
                val n = turn.toString()
                val stamp = args.getLong("expectedRevision")
                val item = args.getString("id")
                val revision = args.getLong("revision")
                val rating = args.getString("rating")
                val adopted = args.getBoolean("adopted")
                require(rating == "" || rating in evaluations) { "invalid" }
                check(
                    rows(
                            """SELECT 1 FROM hermes_feedback f JOIN hermes_cue c ON c.turn=f.turn
                JOIN turns t ON t.n=f.turn AND t.role='coach'
                JOIN docs d ON d.id=t.meeting AND d.enabled=1
                JOIN meetings m ON m.id=d.id AND m.state='archived'
                WHERE t.n=? AND m.id=? AND f.item=? AND f.revision=? AND c.version=?
                AND NOT EXISTS(SELECT 1 FROM erase_job)""",
                            n,
                            args.getString("meeting"),
                            item,
                            revision.toString(),
                            stamp.toString(),
                        ) {
                            true
                        }
                        .isNotEmpty()
                ) {
                    "STALE"
                }
                exec("UPDATE hermes_cue SET rating=?,version=version+1 WHERE turn=?", rating, n)
                // Preserve the existing adoption field. The method-specific rating is richer than
                // the legacy three choices and is attached to this immutable revision only.
                if (!adopted && rating.isBlank()) exec("DELETE FROM cue_feedback WHERE n=?", n)
                else
                    exec(
                        "INSERT OR REPLACE INTO cue_feedback(n,rating,adopted) VALUES(?,'',?)",
                        n,
                        if (adopted) "1" else "0",
                    )
                exec(
                    """DELETE FROM experience_event WHERE item=? AND revision=? AND round=?
                AND kind IN ('ADOPTED','USEFUL','KNOWN','WRONG','DISTURBING')""",
                    item,
                    revision.toString(),
                    n,
                )
                if (adopted) cueEvent(turn, MethodEvent.ADOPTED)
                evaluations[rating]?.let { cueEvent(turn, it) }
                if (rating == "wrong") {
                    val c =
                        cards(
                                "id=? AND revision=? AND current=1 AND status='active' AND realm<>''",
                                item,
                                revision.toString(),
                            )
                            .singleOrNull()
                    if (c != null) {
                        exec("DELETE FROM skill_draft WHERE scope=?", c.realm)
                        saveSkill(
                            c.copy(revision = c.revision + 1, status = "paused"),
                            cardJobs(c),
                            skillOwner(c),
                        )
                    }
                }
            }
        }
        recentCues()
    }
