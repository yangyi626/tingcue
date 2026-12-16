// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class OverlapWindowTest {
    @Test
    fun aBriefCollisionMustBeContinuousToOverrideDilution() {
        assertFalse(OverlapEvidence(149, 29, 0).detected)
        val burst = OverlapEvidence(51, 30, 0)
        assertTrue(burst.detected)
        assertFalse(burst.sessionOnly)
        val strong = OverlapEvidence(500, 30, 0)
        assertEquals(
            strong,
            OverlapDetector.scan(320000) { offset, _ ->
                assertEquals(160000, offset)
                strong
            },
        )
    }

    @Test
    fun aLaterWindowCanStillDisallowArchiving() {
        val weak = OverlapEvidence(180, 30, 0)
        val strong = OverlapEvidence(640, 120, 0)
        val offsets = mutableListOf<Int>()
        val best =
            OverlapDetector.scan(22 * 16000) { offset, width ->
                offsets.add(offset)
                assertEquals(160000, width)
                if (offset != 0) weak else strong
            }
        assertEquals(listOf(12 * 16000, 0), offsets)
        assertEquals(strong, best)
        assertTrue(checkNotNull(best).sessionOnly)
    }

    @Test
    fun intermittentHitsCannotReplaceACredibleRunOrAccumulateAcrossWindows() {
        val weak = OverlapEvidence(180, 30, 0)
        val scattered = OverlapEvidence(550, 8, 0)
        val offsets = mutableListOf<Int>()
        val best =
            OverlapDetector.scan(20 * 16000) { offset, _ ->
                offsets.add(offset)
                if (offset == 0) weak else scattered
            }
        assertEquals(listOf(10 * 16000, 0, 5 * 16000), offsets)
        assertEquals(weak, best)
        assertFalse(checkNotNull(best).sessionOnly)
        assertFalse(checkNotNull(OverlapDetector.scan(320000) { _, _ -> scattered }).detected)
        assertEquals(
            weak,
            OverlapDetector.scan(320000) { start, _ -> if (start != 0) weak else null },
        )
        assertNull(OverlapDetector.scan(320000) { start, _ -> if (start != 0) scattered else null })
    }
}
