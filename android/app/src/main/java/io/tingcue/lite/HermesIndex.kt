// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class ProjectionObject(
    val id: String,
    val version: Long,
    val kind: String,
    val data: JSONObject,
)

internal fun sessionDigest(pair: JSONObject) =
    learningKey("session", pair.getString("id"), pair.getString("other"), pair.getString("self"))

private fun ProjectionObject.digest() =
    when (kind) {
        "skill" -> data.getString("digest")
        "session" -> sessionDigest(data)
        "user" -> learningKey("user", id, data.getString("value"))
        else -> error("UNSUPPORTED")
    }

private data class PendingIndex(
    val scope: String,
    val token: String,
    val op: String,
    val options: LearningOptions,
)

// The Android adapter passes up to 128 exchanges to SessionDB. The skill file and
// MemoryStore are separate from that count. Query one extra row to detect overflow.
private const val MAX_SESSIONS = 128

// Recheck the source even for old indexes. The view already binds both manual speakers
// and their revisions. Gaps or a preceding suggestion disqualify independent evidence.
// A manual correction can recreate a missing attribution at revision one. Later corrections
// must not hide the missing capture row. Each recorded correction needs a revision increment;
// automatic transcript fixes before archival can add increments without a correction event.
internal const val CLEAN_EXCHANGE =
    """j.revision>1 AND j.prior_revision>1 AND EXISTS(
        SELECT 1 FROM turns a JOIN turns b ON b.n=j.n AND b.meeting=j.doc
        WHERE a.n=j.prior AND a.meeting=j.doc
        AND a.start_sample>=0 AND a.end_sample>a.start_sample
        AND b.start_sample>=a.end_sample AND b.end_sample>b.start_sample
        AND NOT EXISTS(SELECT 1 FROM turns x WHERE x.meeting=j.doc AND x.role='room'
            AND x.n NOT IN (j.prior,j.n) AND x.start_sample<b.end_sample AND x.end_sample>a.start_sample))
    AND (SELECT count(*) FROM learning_event l WHERE l.source=j.doc AND l.action='corrected')
        <= (SELECT sum(a.revision-1) FROM turn_attribution a JOIN turns t ON t.n=a.n
            WHERE t.meeting=j.doc AND t.role='room')
    AND NOT EXISTS(SELECT 1 FROM turns t WHERE t.meeting=j.doc AND t.role='coach' AND t.n<j.n)
    AND NOT EXISTS(SELECT 1 FROM recordings rec WHERE rec.meeting=j.doc AND rec.status='interrupted')
    AND NOT EXISTS(SELECT 1 FROM recording_gaps g WHERE g.meeting=j.doc)
    AND NOT EXISTS(SELECT 1 FROM meeting_usage u WHERE u.meeting=j.doc AND u.interrupted=1)"""

internal fun matchesObservation(
    signal: String,
    body: String,
    goal: String,
    counter: Boolean,
    fingerprint: String,
) =
    studyTextEligible(signal, body, DeliveryCheck.valueOf(goal), counter) &&
        skillHash(StyleEvidence.signature(body)) == fingerprint

private fun Library.projectedSessions(scope: String, epoch: Long): List<ProjectionObject> =
    rows(
            """SELECT j.id,j.revision,j.signal,j.body,j.goal,j.role,j.fingerprint,j.doc,j.n FROM current_observation j
        JOIN review_run r ON j.id=r.job JOIN hermes_session h ON j.doc=h.doc AND j.consent=h.epoch
        WHERE r.scope=? AND j.extractor=2 AND j.stage NOT IN ('invalid','ignored') AND j.consent=? AND $CLEAN_EXCHANGE
        ORDER BY j.id LIMIT ${MAX_SESSIONS + 1}""",
            scope,
            epoch.toString(),
        ) {
            if (
                !boundSource(it.getText(0), it.getText(7), it.getLong(8), it.getLong(1), scope) ||
                    !matchesObservation(
                        it.getText(2),
                        it.getText(3),
                        it.getText(4),
                        it.getText(5) == "counter",
                        it.getText(6),
                    )
            )
                return@rows null
            ProjectionObject(
                it.getText(0),
                it.getLong(1),
                "session",
                obj("id" to it.getText(0), "other" to it.getText(2), "self" to it.getText(3)),
            )
        }
        .filterNotNull()

private fun projectionPayload(
    token: String,
    records: List<ProjectionObject>,
    skill: JSONObject?,
): JSONObject {
    val sessions = records.filter { it.kind == "session" }
    check(sessions.size <= MAX_SESSIONS) { "SESSION_CAPACITY" }
    val request =
        obj(
            "token" to token,
            "preferences" to
                jsonList(records.filter { it.kind == "user" }.map { it.data.getString("value") }),
            "sessions" to jsonList(sessions.map { it.data }),
        )
    if (skill != null) request.put("skill", skill)
    check(request.toString().length <= 65536) {
        if (sessions.isEmpty()) "CAPACITY" else "SESSION_CAPACITY"
    }
    return request
}

/**
 * Called in the approval transaction, before invalidating the last working index. Budget for a
 * later confirmation or change to any of this realm's allowed phrasings. A job UUID and a
 * projection token have the same wire length.
 */
internal fun Library.checkSessionCapacity(pair: StudyPair, job: String) {
    val sample = pair.sample
    val lang = sample.scope.lang
    val largest = sample.check.phrasings(lang).maxBy { it.length }
    val reserve = skillFile(sample.check.skillText(lang, largest), "agent")
    projectionPayload(job, projectedSessions(pair.realm, pair.epoch), reserve)
}

internal fun Library.projectedObjects(
    scope: String,
    options: LearningOptions,
): List<ProjectionObject> {
    if (scope == preferenceRealm) {
        if (!options.keep) return emptyList()
        return rows(
            """SELECT p.uid,p.revision,p.text FROM hermes_preference h
            JOIN pref_metadata p ON p.uid=h.uid AND p.revision=h.revision
            WHERE $GLOBAL_MEMORY ORDER BY p.uid"""
        ) {
            check(learningTextAllowed(it.getText(2))) { "UNSAFE_CONTENT" }
            ProjectionObject(it.getText(0), it.getLong(1), "user", obj("value" to it.getText(2)))
        }
    }
    val records = mutableListOf<ProjectionObject>()
    if (options.keep) records += projectedSessions(scope, options.epoch)
    val card = currentSkill(scope)
    if (card != null && card.activeNow() && !hasCounter(scope) && validSkill(card))
        records += ProjectionObject(card.id, card.revision, "skill", card.file(skillOwner(card)))
    return records
}

private fun Library.stillPending(p: PendingIndex) =
    learningOptions() == p.options &&
        rows("SELECT 1 FROM hermes_sync WHERE scope=? AND token=?", p.scope, p.token) { true }
            .isNotEmpty()

/** Serialize disk updates outside the DB lock. The durable work item is also the read barrier. */
internal class HermesIndex(private val db: Library, private val port: LearningPort?) {
    private val files = LearningFiles(db.appContext)

    private fun next(): PendingIndex? =
        synchronized(db) {
            val condition = if (port == null || !db.canStudy()) "AND op<>'held'" else ""
            db.rows(
                    """SELECT scope,token,op FROM hermes_sync WHERE attempts<2 $condition
            ORDER BY (op='erase') DESC,attempts,rowid LIMIT 1"""
                ) {
                    PendingIndex(it.getText(0), it.getText(1), it.getText(2), db.learningOptions())
                }
                .singleOrNull()
        }

    fun step(idle: () -> Boolean): Boolean {
        if (!idle()) return false
        val p = next() ?: return false
        fun current() = idle() && synchronized(db) { db.stillPending(p) && db.canStudy() }
        try {
            // All rows in this realm are already logically stale. Wipe old versions even
            // on downgrade to a build with no Python and even when learning is paused.
            files.erase(p.options.profile, p.scope)
            val records =
                synchronized(db) {
                    if (!db.stillPending(p)) return true
                    db.projectedObjects(p.scope, p.options)
                }
            if (records.isEmpty()) {
                synchronized(db) {
                    db.exec("DELETE FROM hermes_sync WHERE scope=? AND token=?", p.scope, p.token)
                }
                return true
            }
            if (port == null || !current()) {
                // Never let a paused rebuild postpone another pending erasure.
                return synchronized(db) {
                    if (!idle() || !db.stillPending(p)) return@synchronized false
                    if (port == null || !db.canStudy()) {
                        db.exec(
                            "UPDATE hermes_sync SET op='held' WHERE scope=? AND token=?",
                            p.scope,
                            p.token,
                        )
                        true
                    } else false
                }
            }
            val token = UUID.randomUUID().toString()
            val skill = records.singleOrNull { it.kind == "skill" }?.data
            val request = projectionPayload(token, records, skill)
            val reply = port.execute(p.options.profile, p.scope, "publish", request, ::current)
            if (skill != null) check(reply.getString("skill") == skill.getString("digest"))
            val profileText =
                records
                    .filter { it.kind == "user" }
                    .joinToString("\n") { it.data.getString("value") }
            check(reply.getString("memory") == skillHash(profileText))
            val digests = records.map { it.digest() }
            synchronized(db) {
                if (!current()) return true
                db.transaction {
                    for ((idx, item) in records.withIndex()) db.exec(
                        """INSERT INTO hermes_projection
                        (profile,scope,kind,object_id,revision,locator,digest,consent)
                        VALUES(?,?,?,?,?,?,?,?)""",
                        p.options.profile,
                        p.scope,
                        item.kind,
                        item.id,
                        item.version.toString(),
                        token,
                        digests[idx],
                        p.options.epoch.toString(),
                    )
                    db.exec("DELETE FROM hermes_sync WHERE scope=? AND token=?", p.scope, p.token)
                }
            }
        } catch (_: Exception) {
            if (!idle()) return false
            synchronized(db) {
                db.exec(
                    "UPDATE hermes_sync SET attempts=attempts+1 WHERE scope=? AND token=?",
                    p.scope,
                    p.token,
                )
            }
        }
        return true
    }

    /** Scope comes from a selected local source, not from model text. Never return remote text. */
    fun search(job: String, query: String, idle: () -> Boolean): JSONArray {
        require(query.isNotBlank() && query.length <= 120) { "invalid" }
        val state =
            synchronized(db) {
                val o = db.learningOptions()
                check(idle() && o.keep && db.canStudy()) { "BUSY" }
                val row =
                    db.rows(
                            """SELECT scope,locator FROM hermes_projection
                WHERE profile=? AND object_id=? AND kind='session' AND consent=?""",
                            o.profile,
                            job,
                            o.epoch.toString(),
                        ) {
                            it.getText(0) to it.getText(1)
                        }
                        .singleOrNull() ?: error("SOURCE_GONE")
                Triple(o, row.first, row.second)
            }
        val (o, scope, token) = state
        fun current() =
            idle() &&
                synchronized(db) {
                    db.learningOptions() == o &&
                        db.canStudy() &&
                        db.rows(
                                "SELECT 1 FROM hermes_projection WHERE scope=? AND locator=? AND object_id=?",
                                scope,
                                token,
                                job,
                            ) {
                                true
                            }
                            .isNotEmpty()
                }
        val api = port ?: error("UNSUPPORTED")
        val expected =
            synchronized(db) {
                check(current()) { "STALE" }
                val digests = JSONObject()
                db.rows(
                    """SELECT object_id,digest FROM hermes_projection
                WHERE profile=? AND scope=? AND locator=? AND consent=? AND kind='session'""",
                    o.profile,
                    scope,
                    token,
                    o.epoch.toString(),
                ) {
                    digests.put(it.getText(0), it.getText(1))
                    Unit
                }
                check(digests.has(job)) { "SOURCE_GONE" }
                val records = db.projectedSessions(scope, o.epoch)
                if (
                    records.size != digests.length() ||
                        records.any { it.digest() != digests.optString(it.id) }
                ) {
                    db.scheduleProjection(scope)
                    error("INDEX_UNAVAILABLE")
                }
                digests
            }
        val hits =
            try {
                api.execute(
                        o.profile,
                        scope,
                        "search",
                        obj(
                            "token" to token,
                            "queries" to jsonList(listOf(query)),
                            "expectedSessions" to expected,
                        ),
                        ::current,
                    )
                    .getJSONArray("hits")
                    .getJSONArray(0)
            } catch (e: Exception) {
                synchronized(db) { if (current()) db.scheduleProjection(scope) }
                error("INDEX_UNAVAILABLE")
            }
        return synchronized(db) {
            check(current()) { "STALE" }
            jsonList(
                (0 until minOf(hits.length(), 3)).mapNotNull { index ->
                    db.rows(
                            """SELECT j.doc,j.title,j.n,j.revision,j.body,j.version,j.signal,j.id FROM hermes_projection p
                    JOIN current_observation j ON p.object_id=j.id AND j.revision=p.revision
                    WHERE p.scope=? AND p.locator=? AND p.object_id=? AND p.kind='session' AND j.consent=p.consent AND $CLEAN_EXCHANGE""",
                            scope,
                            token,
                            hits.getString(index),
                        ) {
                            val id = it.getText(7)
                            if (
                                !db.boundSource(
                                    id,
                                    it.getText(0),
                                    it.getLong(2),
                                    it.getLong(3),
                                    scope,
                                ) ||
                                    learningKey("session", id, it.getText(6), it.getText(4)) !=
                                        expected.optString(id)
                            )
                                return@rows null
                            obj(
                                "doc" to it.getText(0),
                                "title" to it.getText(1),
                                "n" to it.getLong(2),
                                "revision" to it.getLong(3),
                                "body" to it.getText(4),
                                "version" to it.getLong(5),
                            )
                        }
                        .singleOrNull()
                }
            )
        }
    }
}
