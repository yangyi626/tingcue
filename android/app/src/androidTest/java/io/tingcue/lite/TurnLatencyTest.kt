// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class TurnLatencyTest {
    @Test
    fun criticalPathAccountsForOverlapAndSeparatesFirstPacketFromBuffering() {
        val times =
            obj(
                "confirmedMs" to 400,
                "asrQueuedMs" to -180,
                "asrStartMs" to -100,
                "asrDoneMs" to 550,
                "verifyStartMs" to 560,
                "verifyDoneMs" to 690,
                "screenQueuedMs" to 690,
                "screenWorkerMs" to 700,
                "decisionReadyMs" to 1060,
                "approvedMs" to 1070,
                "cueStartMs" to 800,
                "firstTextMs" to 1000,
                "sentenceReadyMs" to 1100,
                "ttsSubmitMs" to 1110,
                "quoteWaitMs" to 1120,
                "quoteResumeMs" to 1150,
                "ttsRequestMs" to 1155,
                "ttsFirstPacketMs" to 1920,
                "audioReadyMs" to 1960,
                "ttsFirstWriteMs" to 1964,
                "ttsStartMs" to 2001,
                "ttsFinishedMs" to 3800,
            )
        val row = obj("result" to "PLAYED", "requests" to obj("tts" to 1), "timings" to times)
        val detail = TurnLatency.describe(row)
        assertEquals(80, detail.getInt("asrQueueMs"))
        assertEquals(650, detail.getInt("asrWorkMs"))
        assertEquals(500, detail.getInt("asrOverlapMs"))
        assertEquals(0, detail.getInt("asrQueueAfterVadMs"))
        assertEquals(130, detail.getInt("verifyMs"))
        assertEquals(10, detail.getInt("screenQueueMs"))
        assertEquals(10, detail.getInt("decisionHandoffMs"))
        assertEquals(300, detail.getInt("generationMs"))
        assertEquals(30, detail.getInt("generationWaitMs"))
        assertEquals(10, detail.getInt("dispatchMs"))
        assertEquals(30, detail.getInt("pickupWaitMs"))
        assertEquals(765, detail.getInt("requestToPacketMs"))
        assertEquals(40, detail.getInt("packetToAudioMs"))
        assertEquals(4, detail.getInt("audioToWriteMs"))
        assertEquals(37, detail.getInt("writeToHeadMs"))
        assertEquals(1971, detail.getInt("playerWithoutGenerationWaitMs"))
        val path = detail.getJSONObject("criticalPath")
        assertEquals(400, path.getInt("vadMs"))
        assertEquals(150, path.getInt("asrAfterVadMs"))
        assertEquals(560, path.getInt("inputToSubmitMs"))
        assertEquals(45, path.getInt("queueAndLookupMs"))
        assertEquals(805, path.getInt("sourceToAudioMs"))
        assertEquals(2001L, path.keys().asSequence().sumOf { path.getLong(it) })
        times.put("asrQueuedMs", 410).put("asrStartMs", 480)
        assertEquals(70, TurnLatency.describe(row).getInt("asrQueueAfterVadMs"))
        for (field in listOf("ttsFirstWriteMs", "audioReadyMs", "ttsFinishedMs", "confirmedMs")) {
            val value = times.remove(field)
            assertFalse(field, TurnLatency.describe(row).has("criticalPath"))
            times.put(field, value)
        }
        times.put("ttsFirstWriteMs", 1959)
        assertFalse(TurnLatency.describe(row).has("criticalPath"))
        times.put("ttsFirstWriteMs", 1964).put("ttsFirstPacketMs", 1961)
        assertFalse(TurnLatency.describe(row).has("packetToAudioMs"))
        assertFalse(TurnLatency.describe(row).has("criticalPath"))
        times.put("ttsFirstPacketMs", 1920)
        row.put("result", "REPLACED")
        assertFalse(TurnLatency.describe(row).has("criticalPath"))
    }

    @Test
    fun cachedAudioHasNoSyntheticNetworkCostAndEarlyCompletionWaitsForVad() {
        for (name in listOf("session", "prepared", "bundled")) {
            val t =
                obj(
                    "confirmedMs" to 400,
                    "asrQueuedMs" to -310,
                    "asrStartMs" to -300,
                    "asrDoneMs" to -15,
                    "ttsSubmitMs" to 900,
                    (name + "VoiceMs") to 915,
                    "audioReadyMs" to 916,
                    "ttsFirstWriteMs" to 920,
                    "ttsStartMs" to 944,
                    "ttsFinishedMs" to 2500,
                )
            val row = obj("timings" to t, "requests" to obj(), "result" to "PLAYED")
            val detail = TurnLatency.describe(row)
            val path = detail.getJSONObject("criticalPath")
            assertEquals(0, path.getInt("asrAfterVadMs"))
            assertEquals(500, path.getInt("inputToSubmitMs"))
            assertEquals(15, path.getInt("queueAndLookupMs"))
            assertEquals(1, path.getInt("sourceToAudioMs"))
            assertEquals(944L, path.keys().asSequence().sumOf { path.getLong(it) })
            assertEquals(285, detail.getInt("asrOverlapMs"))
            assertFalse(detail.has("synthesisMs"))
            assertFalse(detail.has("requestToPacketMs"))
            t.put("ttsFirstPacketMs", 911)
            assertEquals("unknown", TurnLatency.source(row))
            assertFalse(TurnLatency.describe(row).has("criticalPath"))
        }
    }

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
