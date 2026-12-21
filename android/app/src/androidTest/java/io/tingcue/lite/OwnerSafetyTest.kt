// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class OwnerSafetyTest {
    @Test
    fun uncertainAudioHasNoMatcherOriginOrLearningSource() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "uncertain-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("QA", "zh", scene = "discussion", styleConsent = 1)
            val phrase = "我习惯汇报时先讲结论，再说原因"
            val n = db.roomLine(id, phrase, identity = Identity.SELF, clear = false)
            db.finish(id)
            db.saveArchive(db.pending().single(), "QA", phrase)
            val row = db.speakers(id).getJSONObject(0)
            assertEquals("UNKNOWN", row.getString("identity"))
            assertEquals("unassigned", row.getString("origin"))
            assertFalse(row.getBoolean("clear"))
            assertNull(db.nextStyle(1))
            assertFalse(db.queueConfirmedTurn(id, n, 1, 1))
            db.correctSpeaker(
                obj(
                    "meeting" to id,
                    "n" to n,
                    "expectedRevision" to 1,
                    "opId" to UUID.randomUUID().toString(),
                    "identity" to "SELF",
                )
            )
            assertFalse(db.speakers(id).getJSONObject(0).getBoolean("clear"))
            assertFalse(db.queueConfirmedTurn(id, n, 2, 1))
            assertNull(db.styleSource(id))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun deletingTheReferenceInvalidatesEveryPendingResult() {
        val matcher = OwnerMatcher()
        val reference = floatArrayOf(1f, 0f)
        val old = matcher.clear()
        matcher.install(old, reference)
        val ticket = matcher.clear()
        matcher.install(old, reference)
        assertNull(matcher.ticket())
        matcher.install(ticket, floatArrayOf(0f, 1f))
        assertEquals(Identity.UNKNOWN, matcher.identify(old, reference, true))
        assertEquals(Identity.OTHER, matcher.identify(ticket, reference, true))
        matcher.clear()
        assertNull(matcher.ticket())
        assertFalse(OwnerPolicy.live)
    }

    @Test
    fun independentVerificationNeverTrainsTheTemplate() {
        val samples = EnrollmentSamples()
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0.8f, 0.6f)
        val c = floatArrayOf(0.96f, 0.28f)
        samples.accept(a)
        assertTrue(runCatching { samples.accept(a.copyOf()) }.isFailure)
        assertEquals(1, samples.size)
        samples.accept(b)
        samples.accept(c)
        assertTrue(runCatching { samples.template() }.isFailure)
        for (bad in listOf(b, floatArrayOf(-1f, 0f), FloatArray(2))) {
            assertTrue(runCatching { samples.accept(bad) }.isFailure)
            assertFalse(samples.verified)
            assertEquals(3, samples.size)
        }
        samples.accept(floatArrayOf(0.6f, 0.8f))
        assertTrue(samples.verified)
        assertArrayEquals(averageVoice(listOf(a, b, c)), samples.template(), 0f)
        samples.clear()
        assertEquals(0, samples.size)
        assertFalse(samples.verified)
        assertTrue(runCatching { samples.template() }.isFailure)
        samples.accept(a)
        assertTrue(runCatching { samples.accept(floatArrayOf(0f, 1f)) }.isFailure)
        assertEquals(0, samples.size)
    }

    @Test
    fun calibrationUsesOnlyDevelopmentScoresAndCannotEnableLiveMatching() {
        // Synthetic boundary checks only. Never select or persist production thresholds here.
        val development =
            listOf(0.28 to Identity.OTHER, 0.65 to Identity.SELF, 0.57 to Identity.OTHER)
        val candidates = listOf(OwnerPolicy(self = 0.6), OwnerPolicy(self = 0.7))
        val selected =
            candidates
                .filter { policy ->
                    development.none { (score, id) ->
                        id == Identity.OTHER && policy.classify(score) == Identity.SELF
                    }
                }
                .maxBy { policy ->
                    development.count { (score, id) -> policy.classify(score) == id }
                }
        assertEquals(0.6, selected.self, 0.0)
        assertEquals(Identity.SELF, selected.classify(0.61))
        assertEquals(Identity.UNKNOWN, OwnerPolicy().classify(0.61))
        assertEquals(Identity.UNKNOWN, selected.classify(selected.other))
        assertEquals(Identity.SELF, selected.classify(selected.self))
        assertTrue(runCatching { OwnerPolicy(0.6, 0.6) }.isFailure)
        assertFalse(OwnerPolicy.live)
    }
}
