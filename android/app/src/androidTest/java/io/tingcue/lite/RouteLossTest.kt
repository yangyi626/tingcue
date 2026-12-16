// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class RouteLossTest {
    @Test
    fun interruptedCueCannotResumeAfterLosingTheHeadset() {
        for (playing in listOf(false, true)) {
            val log = TurnDiagnostics(true, false)
            val trace = log.capture(1, 16000, 0, false, 400)
            trace.screened(TurnAction.REPLY, 8, true, false, 670)
            log.show(1, obj())
            if (playing) trace.started(CueOutput.BLUETOOTH)
            val retired = mutableListOf<Int>()
            var stops = 0
            val floor = LiveFloor(log, { retired.add(it) }, { stops++ })
            floor.routeLost(1)
            floor.screened(1, TurnAction.REPLY)
            trace.started(CueOutput.BLUETOOTH)
            trace.finished(null)
            assertFalse(floor.permits(1))
            assertTrue(floor.permits(2))
            assertEquals(1, stops)
            assertEquals(1, log.report().getInt("routeLosses"))
            assertEquals("REPLACED", trace.result())
        }
    }
}
