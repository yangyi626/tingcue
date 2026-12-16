// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class TurnLatencyTest {
    @Test
    fun separateAndJointCallsDoNotSubtractParallelWorkTwice() {
        val times =
            obj(
                "asrQueuedMs" to -140,
                "asrStartMs" to -100,
                "asrDoneMs" to 250,
                "cueStartMs" to 500,
                "firstTextMs" to 720,
                "approvedMs" to 900,
                "sentenceReadyMs" to 1100,
                "ttsSubmitMs" to 1200,
                "ttsRequestMs" to 1210,
                "audioReadyMs" to 1980,
                "ttsStartMs" to 2100,
                "ttsFinishedMs" to 2900,
            )
        val row = obj("result" to "PLAYED", "requests" to obj("tts" to 1), "timings" to times)
        val split = TurnLatency.describe(row)
        assertEquals(40, split.getInt("asrQueueMs"))
        assertEquals(350, split.getInt("asrWorkMs"))
        assertEquals(770, split.getInt("synthesisMs"))
        assertEquals(120, split.getInt("playerMs"))
        assertEquals(1900, split.getInt("playerWithoutGenerationWaitMs"))
        times.put("approvedMs", 1150)
        assertEquals(2100, TurnLatency.describe(row).getInt("playerWithoutGenerationWaitMs"))
        times.put("jointDecisionMs", 500)
        assertEquals(1720, TurnLatency.describe(row).getInt("playerWithoutGenerationWaitMs"))
        // Two consecutive clock reads may straddle a tick. Only a separate
        // generation request should switch this row to the split estimate.
        times.put("jointDecisionMs", 499)
        assertEquals(1720, TurnLatency.describe(row).getInt("playerWithoutGenerationWaitMs"))
        row.getJSONObject("requests").put("cue", 1)
        assertEquals(2100, TurnLatency.describe(row).getInt("playerWithoutGenerationWaitMs"))
        times.put("firstTextMs", 1150)
        assertFalse(TurnLatency.describe(row).has("playerWithoutGenerationWaitMs"))
        times.put("firstTextMs", 720)
        row.put("result", "REPLACED")
        assertFalse(TurnLatency.describe(row).has("playerWithoutGenerationWaitMs"))
    }

    @Test
    fun distinguishCacheOriginsAndMissingEvidence() {
        for (name in listOf("session", "bundled", "prepared")) {
            val t = obj((name + "VoiceMs") to 20)
            val row = obj("timings" to t, "requests" to obj())
            assertEquals(name, TurnLatency.source(row))
            t.put("ttsRequestMs", 22)
            assertEquals("unknown", TurnLatency.source(row))
        }
    }
}
