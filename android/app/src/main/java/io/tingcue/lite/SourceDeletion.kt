// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.util.UUID
import org.json.JSONObject

/**
 * Bind the user's confirmation to one source and the effects they actually saw. Unrelated meetings
 * may keep recording without invalidating this preview.
 */
internal class SourceDeletion(
    private val db: Library,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Ticket(
        val id: String,
        val token: String,
        val expires: Long,
        val state: String,
    )

    private var ticket: Ticket? = null

    private fun snapshot(id: String, pinned: String): JSONObject =
        with(db) {
            fun count(sql: String) = rows(sql, id) { it.getLong(0) }.single()
            val row =
                rows(
                        """SELECT coalesce(d.title,m.display_title,m.topic,''),coalesce(d.updated,0),
            coalesce(m.state,''),coalesce(r.status,''),m.id IS NOT NULL
            FROM (SELECT ? AS id) x LEFT JOIN docs d ON d.id=x.id
            LEFT JOIN meetings m ON m.id=x.id LEFT JOIN recordings r ON r.meeting=x.id
            WHERE m.id IS NOT NULL OR d.id IS NOT NULL""",
                        id,
                    ) {
                        obj(
                            "title" to it.getText(0),
                            "updated" to it.getLong(1),
                            "status" to it.getText(2),
                            "audio" to it.getText(3),
                            "meeting" to (it.getLong(4) == 1L),
                        )
                    }
                    .singleOrNull() ?: error("SOURCE_GONE")
            val audio = row.getString("audio")
            check(row.getString("status") != "active" && audio != "writing") { "BUSY" }
            val bytes =
                if (audio.isEmpty() || audio == "deleted") 0L
                else audioDir(id).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            row.put("audioBytes", bytes)
                .put("reviewDraft", count("SELECT count(*) FROM recording_jobs WHERE meeting=?"))
                .put("reviewDoc", count("SELECT count(*) FROM recording_notes WHERE meeting=?"))
                .put(
                    "reviewVersion",
                    count(
                        "SELECT coalesce(max(updated),0) FROM docs JOIN recording_notes ON doc=id WHERE meeting=?"
                    ),
                )
                .put(
                    "experiences",
                    count(
                        """SELECT count(DISTINCT e.item) FROM
                    experience_evidence e JOIN learning_job j ON j.id=e.job WHERE j.doc=?"""
                    ),
                )
                .put("pinned", id == pinned)
                .put("diagnostics", count("SELECT count(*) FROM diagnostic_report WHERE meeting=?"))
                .put("turns", count("SELECT count(*) FROM turns WHERE meeting=? AND role='room'"))
                .put(
                    "insights",
                    count(
                        """SELECT count(*) FROM file_insights i
                    WHERE i.doc=?1 OR i.doc IN (SELECT doc FROM recording_notes WHERE meeting=?1)"""
                    ),
                )
                .put("versions", count("SELECT count(*) FROM doc_history WHERE doc=?"))
                .put(
                    "drafts",
                    count("SELECT count(*) FROM followups WHERE meeting=? AND status='draft'"),
                )
                .put(
                    "retained",
                    count("SELECT count(*) FROM followups WHERE meeting=? AND status<>'draft'"),
                )
                .put(
                    "pending",
                    count("SELECT count(*) FROM style_candidates WHERE doc=?") +
                        count(
                            "SELECT count(*) FROM skill_proof p JOIN learning_job j ON p.job=j.id WHERE j.doc=?"
                        ) +
                        count(
                            "SELECT count(*) FROM memory_source s JOIN personal_memory m ON s.item=m.id WHERE s.doc=? AND m.status='pending' AND $losesSupport"
                        ),
                )
                .put(
                    "paused",
                    count(
                        "SELECT count(*) FROM pref_metadata p WHERE doc=? AND active=1 AND NOT EXISTS(SELECT 1 FROM current_pref_source e WHERE e.uid=p.uid AND e.doc<>p.doc)"
                    ) +
                        count(
                            "SELECT count(*) FROM memory_source s JOIN personal_memory m ON s.item=m.id WHERE s.doc=? AND m.status='active' AND $losesSupport"
                        ),
                )
                .put(
                    "learning",
                    count(
                        "SELECT count(*) FROM learning_job WHERE doc=? AND stage IN ('queued','authorized','sending')"
                    ) +
                        count(
                            "SELECT count(*) FROM meeting_style WHERE meeting=? AND claimed=0 AND source_turn IS NOT NULL"
                        ),
                )
                .put(
                    "tips",
                    count(
                        "SELECT count(*) FROM tip_source WHERE kind='doc' AND source=? AND meeting<>source"
                    ),
                )
        }

    fun preview(id: String, pinned: String) =
        synchronized(db) {
            val row = snapshot(id, pinned)
            val token = UUID.randomUUID().toString()
            ticket = Ticket(id, token, clock() + 60_000, row.toString())
            row.put("token", token)
        }

    fun remove(id: String, token: String, pinned: String): Boolean =
        synchronized(db) {
            val expected = ticket ?: error("STALE")
            ticket = null
            check(
                id == expected.id &&
                    token == expected.token &&
                    clock() < expected.expires &&
                    snapshot(id, pinned).toString() == expected.state
            ) {
                "STALE"
            }
            db.delete(id)
        }
}

// The SQL change and the intent to clean up files commit together. SQLite rollback
// must never leave a live note pointing at audio we already unlinked.
internal fun Library.finishAudioRemoval(id: String): Boolean =
    synchronized(this) {
        if (rows("SELECT 1 FROM removed_audio WHERE meeting=?", id) { true }.isEmpty())
            return@synchronized true
        val dir = audioDir(id)
        if (dir.exists() && !dir.deleteRecursively()) return@synchronized false
        exec("DELETE FROM removed_audio WHERE meeting=?", id)
        true
    }

internal fun Library.retryAudioRemovals(): Boolean =
    synchronized(this) {
        var complete = true
        for (id in rows("SELECT meeting FROM removed_audio") { it.getText(0) }) {
            if (!runCatching { finishAudioRemoval(id) }.getOrDefault(false)) complete = false
        }
        complete
    }
