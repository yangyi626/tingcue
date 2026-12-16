// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/** Only TurnDiagnostics builds the payload. The local join and time are never exported. */
internal class DiagnosticArchive(
    private val db: Library,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val retention = 7L * 24 * 60 * 60 * 1000

        fun create(db: Library) {
            db.exec(
                """CREATE TABLE IF NOT EXISTS diagnostic_report(
                meeting TEXT PRIMARY KEY REFERENCES meetings(id) ON DELETE CASCADE,
                batch TEXT NOT NULL UNIQUE, ended INTEGER NOT NULL, report TEXT NOT NULL)"""
            )
            db.exec("CREATE INDEX IF NOT EXISTS diagnostic_date ON diagnostic_report(ended)")
        }
    }

    // Fail closed for timestamps in the future after a wall-clock rollback.
    fun prune(): Long? =
        synchronized(db) {
            val current = now()
            db.exec(
                "DELETE FROM diagnostic_report WHERE ended<=? OR ended>?",
                (current - retention).toString(),
                current.toString(),
            )
            db.rows("SELECT ended FROM diagnostic_report ORDER BY ended LIMIT 1") {
                    it.getLong(0) + retention - current
                }
                .firstOrNull()
        }

    class Entry private constructor(val batch: String, val ended: Long, val report: JSONObject) {
        companion object {
            fun capture(
                log: TurnDiagnostics,
                recording: String,
                samples: Long,
                version: String,
                ended: Long,
            ): Entry {
                require(version.matches(Regex("""[0-9]+(?:\.[0-9]+){1,3}(?:-[a-zA-Z0-9.]+)?""")))
                val batch = UUID.randomUUID().toString()
                val payload =
                    log.report(recording, samples).put("version", version).put("batch", batch)
                return Entry(batch, ended, payload)
            }
        }
    }

    fun save(meeting: String, entry: Entry) {
        val payload = entry.report.toString()
        synchronized(db) {
            val current = now()
            if (entry.ended > current || current - entry.ended >= retention) return
            // A delayed write must not recreate a removed meeting or overwrite a newer report.
            db.exec(
                """INSERT OR IGNORE INTO diagnostic_report(meeting,batch,ended,report)
                SELECT id,?,?,? FROM meetings WHERE id=?""",
                entry.batch,
                entry.ended.toString(),
                payload,
                meeting,
            )
        }
    }

    fun list() =
        synchronized(db) {
            prune()
            jsonList(
                db.rows(
                    "SELECT batch,ended FROM diagnostic_report ORDER BY ended DESC,rowid DESC"
                ) {
                    obj("batch" to it.getText(0), "ended" to it.getLong(1))
                }
            )
        }

    // The Activity holds only a handle while the user is outside the app choosing a file.
    data class Handle(val batch: String, val digest: String)

    data class Preview(val batch: String, val json: String) {
        val handle =
            Handle(
                batch,
                android.util.Base64.encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(json.toByteArray(Charsets.UTF_8)),
                    android.util.Base64.NO_WRAP,
                ),
            )
    }

    fun preview(batch: String = ""): Preview? =
        synchronized(db) {
            prune()
            db.rows(
                    """SELECT batch,report FROM diagnostic_report WHERE (?='' OR batch=?)
            ORDER BY ended DESC,rowid DESC LIMIT 1""",
                    batch,
                    batch,
                ) {
                    Preview(it.getText(0), it.getText(1))
                }
                .firstOrNull()
        }

    fun export(handle: Handle): ByteArray {
        // User may keep Android's destination picker open across expiry, removal or a reset.
        val current = preview(handle.batch)
        check(current != null && current.handle == handle) { "STALE" }
        return JSONObject(current.json).toString(2).toByteArray(Charsets.UTF_8)
    }

    fun clear() = synchronized(db) { db.exec("DELETE FROM diagnostic_report") }
}
