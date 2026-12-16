// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/**
 * Observe only questions that the normal assistant has already decided to answer. Neither the
 * method nor its sources leave this object. A match is not a claim that the method was useful.
 */
internal class DeliveryShadow private constructor(
    private val scope: DeliveryScope,
    private val snapshot: DeliverySnapshot,
) {
    companion object {
        fun prepare(db: Library, scope: DeliveryScope, live: () -> Boolean): DeliveryShadow? =
            db.prepareDelivery(scope, enabled = true, live = live)?.let { DeliveryShadow(scope, it) }
    }

    fun observe(question: String, metrics: TurnMetrics) {
        // Only an explicit, open delivery question is in scope for the first offline comparison.
        // Custom boundaries need independent verification before use.
        if (question.length !in 1..240 || !question.trimEnd().endsWithQuestion()) return
        val hit = snapshot.match(scope, question, Applicability.OPEN) ?: return
        if (hit.boundary == deliveryBoundary(scope.lang) && snapshot.current(hit)) {
            metrics.markDeliveryMatch()
        }
    }

    private fun String.endsWithQuestion() = endsWith('?') || endsWith('？')
}
