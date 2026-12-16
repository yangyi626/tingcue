// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.JsonReader
import java.io.StringReader
import java.util.UUID
import org.json.JSONObject

/** Closed output vocabulary. In particular the model cannot supply prose, facts, or DB keys. */
internal fun DeliverySample.contract() =
    mapOf(
        "context" to "delivery",
        "signal" to "S",
        "judgment" to check.name,
        "action" to if (counter) "skip" else "ask",
        "reasoning" to "observed",
        "boundary" to "unresolved_only",
        "outcome" to "unknown",
        "provenance" to "A",
    )

internal fun DeliverySample.validResult(raw: String): Boolean {
    if (raw.length !in 2..512) return false
    return runCatching {
            JsonReader(StringReader(raw)).use { reader ->
                val expected = contract().toMutableMap()
                reader.beginObject()
                while (reader.hasNext()) {
                    val value = expected.remove(reader.nextName()) ?: return false
                    if (reader.nextString() != value) return false
                }
                reader.endObject()
                expected.isEmpty() && reader.peek() == android.util.JsonToken.END_DOCUMENT
            }
        }
        .getOrDefault(false)
}

private fun Library.canLearnDelivery() =
    rows(
            """SELECT 1 WHERE NOT EXISTS(SELECT 1 FROM erase_job)
    AND NOT EXISTS(SELECT 1 FROM personal_consent WHERE feature='paused' AND enabled=1)"""
        ) {
            true
        }
        .isNotEmpty()

internal fun Library.deliveryPreview(args: JSONObject, consent: Long) =
    synchronized(this) {
        check(consent >= 0 && canLearnDelivery()) { "BUSY" }
        val sample =
            deliverySample(args.getString("meeting"), args.getLong("n"), args.getLong("revision"))
                ?: error("SOURCE_GONE")
        sample
            .payload()
            .put("ticket", sample.ticket())
            .put("consent", consent)
            .put("project", sample.scope.project)
            .put("scene", sample.scope.scene)
            .put("lang", sample.scope.lang)
    }

internal fun Library.queueDelivery(args: JSONObject, consent: Long) =
    synchronized(this) {
        transaction {
            check(
                consent >= 0 &&
                    canLearnDelivery() &&
                    args.getBoolean("confirmed") &&
                    args.getLong("consent") == consent
            ) {
                "STALE"
            }
            val s =
                deliverySample(
                    args.getString("meeting"),
                    args.getLong("n"),
                    args.getLong("revision"),
                ) ?: error("SOURCE_GONE")
            check(s.ticket() == args.getString("ticket")) { "STALE" }
            check(
                cards(
                        "current=1 AND realm='' AND status='invalid' AND project=? AND scene=? AND lang=? AND goal=?",
                        s.scope.project,
                        s.scope.scene,
                        s.scope.lang,
                        s.check.name,
                    )
                    .isEmpty()
            ) {
                "CONFLICT"
            }
            // One observation per meeting and goal. Copies with new document IDs also collide.
            if (
                rows(
                        """SELECT 1 FROM current_observation WHERE extractor=1 AND goal=? AND stage<>'invalid' AND
            (doc=? OR (project=? AND scene=? AND lang=? AND fingerprint=?)) LIMIT 1""",
                        s.check.name,
                        s.doc,
                        s.scope.project,
                        s.scope.scene,
                        s.scope.lang,
                        s.fingerprint(),
                    ) {
                        true
                    }
                    .isNotEmpty()
            )
                return@transaction false
            exec(
                """INSERT INTO learning_job(id,doc,version,n,revision,prior,prior_revision,consent,extractor,stage,fingerprint,goal,role)
            VALUES(?,?,?,?,?,?,?,?,1,'queued',?,?,?)""",
                UUID.randomUUID().toString(),
                s.doc,
                s.version.toString(),
                s.turn.toString(),
                s.revision.toString(),
                s.before.toString(),
                s.beforeRevision.toString(),
                consent.toString(),
                s.fingerprint(),
                s.check.name,
                if (s.counter) "counter" else "support",
            )
            true
        }
    }

internal fun Library.nextDeliveryRetry(consent: Long) =
    synchronized(this) {
        rows(
                "SELECT min(wake) FROM learning_job WHERE extractor=1 AND consent=? AND stage='queued' HAVING count(*)>0",
                consent.toString(),
            ) {
                it.getLong(0)
            }
            .singleOrNull()
    }

private data class Attempt(val id: String, val sample: DeliverySample)

/** Invoked only by the existing serial idle worker. Never hold the writer during model I/O. */
internal fun Library.processDelivery(
    consent: Long,
    idle: () -> Boolean,
    online: () -> Boolean,
    now: Long = System.currentTimeMillis(),
    analyze: (String, () -> Boolean) -> String,
): Boolean {
    val attempt =
        synchronized(this) {
            if (!idle() || !canLearnDelivery()) return false
            val row =
                rows(
                        """SELECT id,doc,n,revision FROM current_observation
            WHERE consent=? AND extractor=1 AND stage='queued' AND wake<=? ORDER BY wake,n LIMIT 1""",
                        consent.toString(),
                        now.toString(),
                    ) { r ->
                        List(4) { r.getText(it) }
                    }
                    .singleOrNull() ?: return false
            val sample = deliverySample(row[1], row[2].toLong(), row[3].toLong())
            if (sample == null) {
                exec("DELETE FROM learning_job WHERE id=?", row[0])
                return true
            }
            Attempt(row[0], sample)
        }
    val (id, s) = attempt
    fun current(stage: String) =
        idle() &&
            canLearnDelivery() &&
            rows(
                    """SELECT 1 FROM current_observation WHERE id=? AND consent=? AND stage=?""",
                    id,
                    consent.toString(),
                    stage,
                ) {
                    true
                }
                .isNotEmpty() &&
            deliverySample(s.doc, s.turn, s.revision) == s
    if (!online()) {
        synchronized(this) {
            if (!current("queued")) return false
            exec(
                """UPDATE learning_job SET attempts=attempts+1,wake=?,stage=CASE WHEN attempts>=2
                THEN 'offline' ELSE 'queued' END WHERE id=?""",
                (now + 60_000).toString(),
                id,
            )
        }
        return true
    }
    var issued = false
    fun authorize() =
        synchronized(this) {
            if (issued || !current("queued")) return@synchronized false
            exec("UPDATE learning_job SET stage='sending',attempts=attempts+1 WHERE id=?", id)
            issued = true
            idle()
        }
    val raw =
        try {
            analyze(s.payload().toString(), ::authorize)
        } catch (_: Exception) {
            null
        }
    val valid = raw != null && s.validResult(raw)
    synchronized(this) {
        transaction {
            if (!issued) {
                if (current("queued")) exec("UPDATE learning_job SET stage='failed' WHERE id=?", id)
                return@transaction
            }
            val state =
                when {
                    raw == null || !current("sending") -> "unknown"
                    !valid -> "rejected"
                    else -> "observed"
                }
            exec("UPDATE learning_job SET stage=? WHERE id=? AND stage='sending'", state, id)
            if (state == "observed") combineDelivery(s, consent)
        }
    }
    return true
}
