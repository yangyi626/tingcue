// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal const val REVIEW_LIMIT_MS = 45_000L
// The IPC worker can take the full death wait after a cancelled transport. Keep that
// wait inside the hard cap, plus polling, temporary file cleanup and the outcome commit.
internal const val LEARNING_WORKER_EXIT_MS = 2_000L
private const val REVIEW_TEARDOWN_MS = LEARNING_WORKER_EXIT_MS + 500L
internal const val DAILY_TASKS = 5
internal const val DAILY_CALLS = 15
internal const val CALLS_PER_REVIEW = 3

internal data class NativeTask(
    val job: String,
    val pair: StudyPair,
    val options: LearningOptions,
    val base: Long,
    val plan: StudyPlan,
)

internal fun Library.setReviewStage(id: String, stage: String, reason: String = "") {
    exec("UPDATE review_run SET stage=?,reason=? WHERE job=?", stage, reason, id)
    exec("UPDATE learning_job SET stage=? WHERE id=?", stage, id)
}

// A second approved pair can be queued while the first one is in flight. Never pay
// for the paired review until its exact, previewed supporting observation is verified.
private const val READY_PAIR =
    """NOT EXISTS (SELECT 1 FROM review_input input
    JOIN review_run prior ON prior.job=input.peer WHERE input.job=j.id
    AND prior.stage IN ('queued','authorized','sending'))"""

internal fun Library.reviewWake() =
    synchronized(this) {
        rows(
                "SELECT min(wake) FROM learning_job j WHERE extractor=2 AND stage='queued' AND $READY_PAIR HAVING count(*)>0"
            ) {
                it.getLong(0)
            }
            .singleOrNull()
    }

private fun Library.nextReview(now: Long): NativeTask? {
    val o = learningOptions()
    if (!o.keep || !o.reflect || !canStudy()) return null
    val row =
        rows(
                """SELECT j.id,j.doc,j.n,j.revision,r.scope,r.base_revision FROM learning_job j
        JOIN review_run r ON r.job=j.id WHERE j.extractor=2 AND j.stage='queued' AND r.stage='queued'
        AND j.wake<=? AND r.request_count=0 AND $READY_PAIR ORDER BY j.wake,j.rowid LIMIT 1""",
                now.toString(),
            ) {
                List(6) { i -> it.getText(i) }
            }
            .singleOrNull() ?: return null
    val pair = studyPair(row[1], row[2].toLong(), row[3].toLong())
    if (pair == null || pair.realm != row[4] || pair.epoch != o.epoch) {
        exec("DELETE FROM learning_job WHERE id=?", row[0])
        return null
    }
    val plan = boundPlan(row[0], pair)
    if (plan == null) {
        setReviewStage(row[0], "cancelled", "STALE")
        return null
    }
    return NativeTask(row[0], pair, o, row[5].toLong(), plan)
}

private fun Library.stillAuthorized(t: NativeTask): Boolean {
    if (learningOptions() != t.options || !canStudy()) return false
    return rows(
            """SELECT 1 FROM current_observation j JOIN review_run r ON r.job=j.id
        WHERE j.id=? AND r.scope=? AND r.stage IN ('authorized','sending') AND j.stage=r.stage AND j.consent=?""",
            t.job,
            t.pair.realm,
            t.options.epoch.toString(),
        ) {
            true
        }
        .isNotEmpty() &&
        boundPlan(t.job, t.pair) == t.plan &&
        (cards("current=1 AND realm=?", t.pair.realm).singleOrNull()?.revision ?: 0L) == t.base
}

internal fun localDay(now: Long) =
    Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().toString()

/** Called only in a writer transaction. No retries, model calls or disk IPC inside this lock. */
private fun Library.reserveSend(t: NativeTask, day: String, now: Long): Boolean {
    if (!stillAuthorized(t)) return false
    val issued =
        rows("SELECT request_count FROM review_run WHERE job=?", t.job) { it.getLong(0) }.single()
    if (issued >= CALLS_PER_REVIEW || day != localDay(now)) return false
    exec("INSERT OR IGNORE INTO review_budget(day) VALUES(?)", day)
    val first = if (issued == 0L) 1 else 0
    exec(
        """UPDATE review_budget SET tasks=tasks+$first,requests=requests+1
        WHERE day=? AND tasks+$first<=$DAILY_TASKS AND requests<$DAILY_CALLS""",
        day,
    )
    if (rows("SELECT changes()") { it.getLong(0) }.single() != 1L) return false
    exec("UPDATE review_run SET request_count=request_count+1 WHERE job=?", t.job)
    setReviewStage(t.job, "sending")
    return true
}

// Accept integer provider counts only. Missing, truncated or malformed usage stays
// unreconciled. Never turn an unknown amount into a displayed estimate.
private fun JSONObject.tokenCount(name: String): Long? {
    val value = opt(name)
    return if (value is Int || value is Long)
        (value as Number).toLong().takeIf { it in 0L..1_000_000L }
    else null
}

private fun Library.recordResponse(day: String, reply: JSONObject) {
    val usage = reply.optJSONObject("usage")
    val input = usage?.tokenCount("prompt_tokens")
    val output = usage?.tokenCount("completion_tokens")
    val measured = input != null && output != null
    exec(
        """UPDATE review_budget SET acknowledged=acknowledged+1,metered=metered+?,
        input_tokens=input_tokens+?,output_tokens=output_tokens+?
        WHERE day=? AND acknowledged<requests""",
        if (measured) "1" else "0",
        if (measured) input.toString() else "0",
        if (measured) output.toString() else "0",
        day,
    )
}

/**
 * One task runs on the serial idle worker. Each HTTP call must independently acquire permission.
 */
internal class HermesReviews(
    private val db: Library,
    private val api: LearningPort,
    private val online: () -> Boolean,
    private val send: (JSONObject, Generation, () -> Boolean) -> JSONObject,
    private val wall: () -> Long = System::currentTimeMillis,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    @Volatile private var active: Generation? = null

    fun cancel() {
        active?.cancel()
    }

    @Synchronized
    fun step(idle: () -> Boolean): Boolean {
        val deadline = clock() + REVIEW_LIMIT_MS - REVIEW_TEARDOWN_MS
        val now = wall()
        if (!idle()) return false
        val t = synchronized(db) { db.nextReview(now) } ?: return false
        val day = localDay(now)
        val connected = runCatching { online() }.getOrDefault(false)
        val token = Generation()
        val task =
            synchronized(db) {
                if (!idle() || db.learningOptions() != t.options) return false
                db.transaction {
                    // Connectivity is checked outside the lock. A different worker may have
                    // already completed, cancelled or deferred this selection in the meantime.
                    val claimable =
                        db.rows(
                                """SELECT 1 FROM learning_job j JOIN review_run r ON r.job=j.id
                        WHERE j.id=? AND j.extractor=2 AND j.stage='queued' AND r.stage='queued'
                        AND r.request_count=0 AND j.wake<=? AND $READY_PAIR""",
                                t.job,
                                now.toString(),
                            ) {
                                true
                            }
                            .isNotEmpty()
                    if (!claimable) return@transaction null
                    if (!connected) {
                        db.exec(
                            """UPDATE learning_job SET wake=?,attempts=attempts+1 WHERE id=? AND stage='queued'""",
                            (now +
                                    if (
                                        db.rows(
                                                "SELECT attempts FROM learning_job WHERE id=?",
                                                t.job,
                                            ) {
                                                it.getLong(0)
                                            }
                                            .singleOrNull() == 0L
                                    )
                                        15000L
                                    else 60000L)
                                .toString(),
                            t.job,
                        )
                        if (
                            db.rows(
                                    "SELECT 1 FROM learning_job WHERE id=? AND attempts>=3",
                                    t.job,
                                ) {
                                    true
                                }
                                .isNotEmpty()
                        )
                            db.setReviewStage(t.job, "offline", "OFFLINE")
                        return@transaction null
                    }
                    db.setReviewStage(t.job, "authorized")
                    if (!db.stillAuthorized(t)) {
                        db.setReviewStage(t.job, "cancelled", "STALE")
                        return@transaction null
                    }
                    if (
                        db.rows(
                                "SELECT 1 FROM review_budget WHERE day=? AND (tasks>=? OR requests>=?)",
                                day,
                                DAILY_TASKS.toString(),
                                DAILY_CALLS.toString(),
                            ) {
                                true
                            }
                            .isNotEmpty()
                    ) {
                        db.setReviewStage(t.job, "budget", "BUDGET")
                        return@transaction null
                    }
                    db.exec("UPDATE review_run SET started=? WHERE job=?", now.toString(), t.job)
                    t.plan.request()
                }
            } ?: return true
        active = token
        val unknown = AtomicBoolean()
        val budget = AtomicBoolean()
        fun window(): Boolean {
            if (!idle() || clock() >= deadline) token.cancel()
            return !token.cancelled
        }
        // The DB lock and evidence checks may outlive the deadline or the idle window.
        fun current() = window() && synchronized(db) { db.stillAuthorized(t) } && window()
        fun exchange(raw: String): String {
            if (budget.get() || !current() || !unknown.compareAndSet(false, true)) return ""
            val body = JSONObject(raw)
            check(body.getString("model") == "deepseek-flash" && !body.getBoolean("stream"))
            val reserved =
                synchronized(db) { db.transaction { window() && db.reserveSend(t, day, wall()) } }
            if (!reserved) {
                if (current()) budget.set(true)
                return ""
            }
            if (!current()) return ""
            val reply = send(body, token, ::current)
            synchronized(db) { db.recordResponse(day, reply) }
            val value = reply.toString()
            if (!current() || value.length > 65536) return ""
            unknown.set(false)
            return value
        }
        val result =
            try {
                api.execute(t.options.profile, t.pair.realm, "review", task, ::current, ::exchange)
            } catch (_: Exception) {
                token.cancel()
                null
            }
        try {
            synchronized(db) {
                db.transaction {
                    val issued =
                        db.rows(
                                "SELECT request_count FROM review_run WHERE job=? AND stage IN ('authorized','sending')",
                                t.job,
                            ) {
                                it.getLong(0)
                            }
                            .singleOrNull() ?: return@transaction
                    val value = result?.optString("value").orEmpty()
                    when {
                        budget.get() -> db.setReviewStage(t.job, "budget", "BUDGET")
                        !current() ||
                            unknown.get() ||
                            result == null ||
                            result.optString("stage") == "unknown" ->
                            db.setReviewStage(
                                t.job,
                                if (issued > 0) "unknown" else "cancelled",
                                if (clock() >= deadline) "TIMEOUT" else "INTERRUPTED",
                            )
                        issued == CALLS_PER_REVIEW.toLong() &&
                            result.optString("stage") == "budget" ->
                            db.setReviewStage(t.job, "budget", "BUDGET")
                        issued == 0L || result.optString("stage") != "complete" ->
                            db.setReviewStage(t.job, "rejected", "SCHEMA")
                        value == "NONE" -> db.setReviewStage(t.job, "none")
                        !t.pair.sample.validResult(value) ->
                            db.setReviewStage(t.job, "rejected", "EVIDENCE")
                        else -> db.finishObservation(t, result, value)
                    }
                }
            }
        } finally {
            active = null
            token.cancel()
        }
        return true
    }
}
