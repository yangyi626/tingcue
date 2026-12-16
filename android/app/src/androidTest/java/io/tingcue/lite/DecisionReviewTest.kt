// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

internal class DecisionReviewTest : SnapshotFixture() {
    private val base =
        DecisionWindow(
            scope,
            1,
            1,
            DeliveryCheck.ROLLBACK,
            deciding = true,
            critical = true,
            clearFloor = true,
            applicability = Applicability.OPEN,
        )

    @Test
    fun correctionsAndDeduplication() {
        val s = snapshot()
        val review = DecisionReview(scope, s, TrialMode.SHADOW, true)
        review.observe(base, "owner1")
        review.observe(base.copy(turn = 2), "owner2")
        assertEquals(FactState.CONFLICT, review.state(base.goal))
        review.observe(base.copy(turn = 3), negated = true, correction = true)
        assertEquals(FactState.NEGATED, review.state(base.goal))
        review.observe(base.copy(turn = 4), "owner3", correction = true)
        assertEquals(Suppression.KNOWN, review.evaluate(base.copy(turn = 5)).reason)
        val next = base.copy(decision = 2, turn = 6)
        val result = review.evaluate(next)
        assertTrue(review.current(result))
        assertEquals(Suppression.REPEAT, review.evaluate(next.copy(turn = 7)).reason)
        assertFalse(review.current(result))
        assertEquals(Suppression.STALE, review.evaluate(base.copy(turn = 8)).reason)
        val last = review.evaluate(next.copy(decision = 3, turn = 9))
        db.reviewDelivery(edit("pause"), 3)
        assertFalse(review.current(last))
        review.stop()
        assertEquals(Suppression.DISABLED, review.evaluate(next.copy(turn = 10)).reason)
    }

    @Test
    fun abcReplay() {
        snapshot()
        val times = mutableListOf<Long>()
        val b = base.copy(turn = 3)
        val quiet =
            listOf(
                b.copy(needsAnswer = true),
                b.copy(clearFloor = false),
                b.copy(deciding = false),
                b.copy(critical = false),
                b.copy(gap = true),
                b.copy(asked = true),
                b.copy(withdrawn = true),
                b.copy(scope = scope.copy(project = "Other")),
                b.copy(scope = scope.copy(lang = "en")),
                b.copy(applicability = Applicability.UNKNOWN),
                b.copy(applicability = Applicability.CONFLICT),
                b.copy(applicability = Applicability.SETTLED),
                b.copy(goal = DeliveryCheck.DEPENDENCY),
                b,
                b,
                b,
                b,
                b,
                b,
                b,
            )
        val reasons =
            listOf(
                Suppression.REGULAR_ANSWER,
                Suppression.OCCUPIED,
                Suppression.NOT_DECIDING,
                Suppression.NOT_DECIDING,
                Suppression.GAP,
                Suppression.ALREADY_ASKED,
                Suppression.NOT_DECIDING,
                Suppression.WRONG_SCOPE,
                Suppression.WRONG_SCOPE,
                Suppression.UNSUPPORTED,
                Suppression.UNSUPPORTED,
                Suppression.UNSUPPORTED,
                Suppression.UNSUPPORTED,
                Suppression.KNOWN,
                Suppression.NEGATED,
                Suppression.CONFLICT,
                Suppression.ALREADY_ASKED,
                Suppression.GAP,
                Suppression.NOT_DECIDING,
                Suppression.REPEAT,
            )
        learn(meeting("谁跟进供应商？"), meeting("哪些外部依赖有风险？"))
        db.reviewDelivery(
            edit("confirm", current().single { it.goal == DeliveryCheck.DEPENDENCY }),
            3,
        )
        learn(meeting("剩余工作谁来跟？"), meeting("还有哪些工作？"))
        db.reviewDelivery(
            edit("confirm", current().single { it.goal == DeliveryCheck.REMAINING }),
            3,
        )
        val all = db.prepareDelivery(scope, true) { true }!!
        val inputs =
            List(20) { i ->
                b.copy(decision = i + 2L, turn = i + 3L, goal = DeliveryCheck.entries[i % 3])
            } + quiet
        inputs.forEachIndexed { i, w ->
            // A is frozen regular behavior. B only looks up an already approved method.
            assertNull(DecisionReview(scope, null).evaluate(w).evidence)
            val lookup = if (i == 32) null else all
            val baseline = lookup?.match(w.scope, w.goal.question("zh"), w.applicability)
            assertNull(DecisionReview(scope, lookup).evaluate(w).evidence)
            val c = DecisionReview(scope, lookup, TrialMode.SHADOW, true)
            if (i < 20) {
                // Vary prior context: unrelated facts, superseded decisions and closed floors.
                val prior = w.copy(turn = 1, goal = DeliveryCheck.entries[(i + 1) % 3])
                when (i / 3) {
                    0 -> c.observe(prior, "owner")
                    1 -> c.observe(prior, negated = true)
                    2 -> c.observe(prior.copy(asked = true))
                    3 -> c.observe(w.copy(decision = 1, turn = 1), "prior")
                    4 -> c.evaluate(w.copy(turn = 1, clearFloor = false))
                    5 -> c.evaluate(w.copy(turn = 1, needsAnswer = true))
                    else -> c.observe(prior.copy(decision = 1, gap = true))
                }
            }
            when (i - 20) {
                13 -> c.observe(base, "QA")
                14 -> c.observe(base, negated = true)
                15 -> {
                    c.observe(base, "QA")
                    c.observe(base.copy(turn = 2), "Ops")
                }
                16 -> c.observe(base.copy(asked = true))
                17 -> c.observe(base.copy(gap = true))
                18 -> c.observe(base.copy(withdrawn = true))
                19 -> c.evaluate(base)
            }
            val start = System.nanoTime()
            val result = c.evaluate(w)
            times += System.nanoTime() - start
            if (i < 20) {
                assertEquals(Suppression.WOULD_ASK, result.reason)
                assertNotNull(baseline)
                assertSame(baseline, result.evidence)
            } else {
                assertNull(result.evidence)
                assertEquals(reasons[i - 20], result.reason)
            }
        }
        metric("structured_replay=20/20 silent=20/20 c_p95_ns=${times.sorted()[37]}")
    }

    @Test
    fun recordingAndSilentReviewAreSeparate() {
        val s = snapshot()
        for (mode in TrialMode.entries) {
            val off = DecisionReview(scope, s, mode)
            assertEquals(Suppression.DISABLED, off.evaluate(base).reason)
        }
        val record = DecisionReview(scope, s, TrialMode.RECORD_ONLY, true)
        record.observe(base, "secret")
        assertEquals(FactState.UNKNOWN, record.state(base.goal))
        assertNull(record.evaluate(base).evidence)
        val silent = DecisionReview(scope, s, TrialMode.SILENT_REVIEW, true)
        assertEquals(Suppression.REVIEW_ONLY, silent.evaluate(base).reason)
    }
}
