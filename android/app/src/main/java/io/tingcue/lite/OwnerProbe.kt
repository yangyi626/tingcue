// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Only aggregate identity counts belong in EnrollmentController. Never attach a speaker, similarity
 * score, template version or feature vector to the per-turn diagnostic.
 */
internal data class OwnerTiming(
    val outcome: Outcome,
    val queueUs: Long?,
    val encodeUs: Long?,
    val compareUs: Long?,
) {
    enum class Outcome {
        READY,
        DEADLINE,
        BUSY,
        SKIPPED,
        UNAVAILABLE,
        CANCELLED,
    }

    fun json(): JSONObject =
        JSONObject()
            .put("status", outcome.name)
            .put("queueUs", queueUs)
            .put("encodeUs", encodeUs)
            .put("compareUs", compareUs)
}

/**
 * Shares the meeting's existing CAM++ job. Only the screening thread publishes a snapshot. A job
 * finishing after the decision cannot add a sample or mutate that snapshot.
 */
internal class OwnerProbe(private val now: () -> Long = SystemClock::elapsedRealtimeNanos) {
    private val queued = now()
    private var queueUs: Long? = null
    private var encodeUs: Long? = null
    private var missing: OwnerTiming.Outcome? = null

    fun encode(work: () -> FloatArray?): FloatArray? {
        val start = now()
        queueUs = (start - queued) / 1000
        return try {
            work()
        } finally {
            encodeUs = (now() - start) / 1000
        }
    }

    // Called once, at the existing screening cutoff. Future.get publishes the worker timings.
    fun sample(job: Future<FloatArray?>?): FloatArray? {
        missing =
            when {
                job == null -> OwnerTiming.Outcome.BUSY
                !job.isDone -> OwnerTiming.Outcome.DEADLINE
                job.isCancelled -> OwnerTiming.Outcome.CANCELLED
                else -> {
                    val vector = runCatching { job.get(0, TimeUnit.MILLISECONDS) }.getOrNull()
                    if (vector != null && vector.validVoice()) return vector
                    OwnerTiming.Outcome.UNAVAILABLE
                }
            }
        return null
    }

    fun check(
        matcher: OwnerMatcher,
        ticket: Long,
        vector: FloatArray?,
        eligible: Boolean,
        metrics: TurnMetrics,
    ): Identity {
        if (matcher.ticket() != ticket) return Identity.UNKNOWN
        val outcome =
            when {
                !eligible -> OwnerTiming.Outcome.SKIPPED
                missing != null -> requireNotNull(missing)
                vector == null || !vector.validVoice() -> OwnerTiming.Outcome.UNAVAILABLE
                else -> OwnerTiming.Outcome.READY
            }
        val start = now()
        val result =
            if (outcome == OwnerTiming.Outcome.READY) matcher.identify(ticket, vector, true)
            else Identity.UNKNOWN
        val elapsed = if (outcome == OwnerTiming.Outcome.READY) (now() - start) / 1000 else null
        if (matcher.ticket() != ticket) return Identity.UNKNOWN
        val finished =
            outcome == OwnerTiming.Outcome.READY || outcome == OwnerTiming.Outcome.UNAVAILABLE
        metrics.owner(
            OwnerTiming(
                outcome,
                if (finished) queueUs else null,
                if (finished) encodeUs else null,
                elapsed,
            )
        )
        return result
    }
}
