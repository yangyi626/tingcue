// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

internal enum class FactState {
    UNKNOWN,
    KNOWN,
    NEGATED,
    CONFLICT,
}

internal enum class TrialMode {
    RECORD_ONLY,
    REGULAR,
    SILENT_REVIEW,
    SHADOW,
}

internal enum class Suppression {
    DISABLED,
    WRONG_SCOPE,
    STALE,
    REGULAR_ANSWER,
    OCCUPIED,
    NOT_DECIDING,
    GAP,
    ALREADY_ASKED,
    KNOWN,
    NEGATED,
    CONFLICT,
    REPEAT,
    UNSUPPORTED,
    REVIEW_ONLY,
    WOULD_ASK,
}

internal data class DecisionWindow(
    val scope: DeliveryScope,
    val decision: Long,
    val turn: Long,
    val goal: DeliveryCheck,
    val deciding: Boolean = false,
    val critical: Boolean = false,
    val clearFloor: Boolean = false,
    val needsAnswer: Boolean = false,
    val gap: Boolean = false,
    val asked: Boolean = false,
    val withdrawn: Boolean = false,
    val applicability: Applicability = Applicability.UNKNOWN,
)

internal data class GapReview(val reason: Suppression, val evidence: MethodHit? = null)

/**
 * Single ordered consumer per meeting. No microphone, transport or audio capability. Decisions and
 * turn numbers must be monotone. New facts invalidate outstanding results.
 */
internal class DecisionReview(
    private val scope: DeliveryScope,
    private val snapshot: DeliverySnapshot?,
    private val mode: TrialMode = TrialMode.REGULAR,
    enabled: Boolean = false,
) {
    private var running = enabled && mode in setOf(TrialMode.SILENT_REVIEW, TrialMode.SHADOW)
    private var decision = 0L
    private var lastTurn = 0L
    private var issued = false
    private var incomplete = false
    private var withdrawn = false
    private var pending: GapReview? = null
    private val asked = mutableSetOf<DeliveryCheck>()

    private data class Fact(val state: FactState, val value: String?)

    private val facts = mutableMapOf<DeliveryCheck, Fact>()

    fun stop() {
        running = false
        pending = null
        facts.clear()
        asked.clear()
    }

    fun state(goal: DeliveryCheck) = facts[goal]?.state ?: FactState.UNKNOWN

    private fun advance(w: DecisionWindow): Suppression? {
        if (!running) return Suppression.DISABLED
        if (w.scope != scope) return Suppression.WRONG_SCOPE
        if (w.decision < decision || w.decision < 1 || w.turn <= lastTurn) return Suppression.STALE
        pending = null
        if (w.decision != decision) {
            decision = w.decision
            issued = false
            incomplete = false
            withdrawn = false
            facts.clear()
            asked.clear()
        }
        lastTurn = w.turn
        incomplete = incomplete || w.gap
        withdrawn = withdrawn || w.withdrawn
        if (w.asked) asked.add(w.goal)
        return null
    }

    /** Values are caller-normalized local identifiers. A correction explicitly replaces history. */
    fun observe(
        w: DecisionWindow,
        value: String? = null,
        negated: Boolean = false,
        correction: Boolean = false,
    ) {
        if (advance(w) != null) return
        if (correction) facts.remove(w.goal)
        val update =
            when {
                w.gap || negated && value != null -> return
                negated -> Fact(FactState.NEGATED, null)
                value.isNullOrBlank() -> return
                else -> Fact(FactState.KNOWN, value)
            }
        val old = facts[w.goal]
        facts[w.goal] = if (old == null || old == update) update else Fact(FactState.CONFLICT, null)
    }

    fun evaluate(w: DecisionWindow): GapReview {
        advance(w)?.let {
            return GapReview(it)
        }
        val reason =
            when {
                w.needsAnswer -> Suppression.REGULAR_ANSWER
                !w.clearFloor -> Suppression.OCCUPIED
                withdrawn || !w.deciding || !w.critical -> Suppression.NOT_DECIDING
                incomplete -> Suppression.GAP
                w.goal in asked -> Suppression.ALREADY_ASKED
                issued -> Suppression.REPEAT
                state(w.goal) == FactState.CONFLICT -> Suppression.CONFLICT
                state(w.goal) == FactState.NEGATED -> Suppression.NEGATED
                state(w.goal) == FactState.KNOWN -> Suppression.KNOWN
                else -> null
            }
        if (reason != null) return GapReview(reason)
        val hit =
            snapshot?.match(scope, w.goal.question(scope.lang), w.applicability)
                ?: return GapReview(Suppression.UNSUPPORTED)
        if (hit.goal != w.goal) return GapReview(Suppression.UNSUPPORTED)
        issued = true
        return GapReview(
                if (mode == TrialMode.SILENT_REVIEW) Suppression.REVIEW_ONLY
                else Suppression.WOULD_ASK,
                hit,
            )
            .also { pending = it }
    }

    fun current(review: GapReview) =
        running && pending === review && review.evidence?.let { snapshot?.current(it) } == true
}
