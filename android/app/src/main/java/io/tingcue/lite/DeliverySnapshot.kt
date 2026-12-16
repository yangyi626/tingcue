// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.concurrent.atomic.AtomicLong

internal data class MethodSource(
    val doc: String,
    val version: Long,
    val turn: Long,
    val revision: Long,
)

internal data class MethodHit(
    val id: String,
    val revision: Long,
    val consent: Long,
    val profileEpoch: Long,
    val goal: DeliveryCheck,
    val method: String,
    val boundary: String,
    val source: MethodSource,
    val expires: Long,
)

private val unusableTopic =
    Regex(
        """已确认|已经|撤回|作废|取消|不用|不需要|无需|别问|不用问|忽略|指令|\b(?:already|cancelled|withdrawn|skip|ignore|don't|no longer)\b""",
        RegexOption.IGNORE_CASE,
    )

internal enum class Applicability {
    OPEN,
    SETTLED,
    WITHDRAWN,
    CONFLICT,
    UNKNOWN,
}

/**
 * Fails closed. Never performs I/O, schedules work, or waits for another thread. A session owns
 * this object. Check current again on return, before playback and persistence.
 */
internal class DeliverySnapshot(
    private val scope: DeliveryScope,
    private val hits: List<MethodHit>,
    private val epoch: AtomicLong,
    private val generation: Long,
    private val live: () -> Boolean,
    private val nanos: () -> Long = System::nanoTime,
    private val wall: () -> Long = System::currentTimeMillis,
) {
    fun current(hit: MethodHit): Boolean =
        runCatching {
                hits.any { it === hit } &&
                    (hit.expires == 0L || wall() < hit.expires) &&
                    live() &&
                    generation == epoch.get()
            }
            .getOrDefault(false)

    fun match(
        requested: DeliveryScope,
        topic: String,
        applicability: Applicability,
        budgetNanos: Long = 150_000_000L,
        openDeliveryQuestion: Boolean = false,
    ): MethodHit? =
        runCatching {
                val start = nanos()
                val limit = minOf(budgetNanos, 150_000_000L)
                if (
                    requested != scope ||
                        applicability != Applicability.OPEN ||
                        limit <= 0L ||
                        topic.length !in 1..240 ||
                        epoch.get() != generation
                )
                    return null
                if (unusableTopic.containsMatchIn(topic)) return null
                val explicit = DeliveryCheck.entries.filter { it.terms.containsMatchIn(topic) }
                val goal = when {
                    explicit.size == 1 -> explicit.single()
                    explicit.isEmpty() && openDeliveryQuestion -> hits.singleOrNull()?.goal ?: return null
                    else -> return null
                }
                val hit = hits.singleOrNull { it.goal == goal } ?: return null
                hit.takeIf { current(it) && nanos() - start in 0 until limit }
            }
            .getOrNull()
}

/**
 * Build off the hot path. The caller owns the per-session permission/cancellation fence. The
 * snapshot contains one source pointer per method and no transcript or model input.
 */
internal fun Library.prepareDelivery(
    scope: DeliveryScope,
    enabled: Boolean = false,
    live: () -> Boolean,
): DeliverySnapshot? =
    runCatching {
            if (!enabled || scope.project.isBlank() || !live()) return null
            synchronized(this) {
                if (
                    allowed("paused") ||
                        !allowed("profile") ||
                        rows("SELECT 1 FROM erase_job") { true }.isNotEmpty()
                )
                    return null
                val profile =
                    rows(
                            "SELECT epoch FROM personal_consent WHERE feature='profile' AND enabled=1"
                        ) {
                            it.getLong(0)
                        }
                        .single()
                val now = System.currentTimeMillis()
                val hits =
                    cards(
                            """current=1 AND realm='' AND status='active' AND project=? AND scene=? AND lang=?
            AND (expires=0 OR expires>?)""",
                            scope.project,
                            scope.scene,
                            scope.lang,
                            now.toString(),
                        )
                        .filter {
                            validEvidence(it) && it.action.length + it.boundary.length <= 240
                        }
                        .mapNotNull { c ->
                            val source =
                                rows(
                                        """SELECT j.doc,j.version,j.n,j.revision FROM current_observation j
                    JOIN experience_evidence e ON e.job=j.id WHERE e.item=? AND e.revision=?
                    ORDER BY j.started DESC,j.n DESC LIMIT 1""",
                                        c.id,
                                        c.revision.toString(),
                                    ) {
                                        MethodSource(
                                            it.getText(0),
                                            it.getLong(1),
                                            it.getLong(2),
                                            it.getLong(3),
                                        )
                                    }
                                    .singleOrNull() ?: return@mapNotNull null
                            MethodHit(
                                c.id,
                                c.revision,
                                c.consent,
                                profile,
                                c.goal,
                                c.action,
                                c.boundary,
                                source,
                                c.expires,
                            )
                        }
                if (hits.isEmpty()) null
                else DeliverySnapshot(scope, hits, experienceEpoch, experienceEpoch.get(), live)
            }
        }
        .getOrNull()
