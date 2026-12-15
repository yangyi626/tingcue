// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class PlayerBaselineTest {
    private fun played(start: Long, live: Boolean = true) =
        obj(
            "result" to "PLAYED",
            "decision" to "REPLY",
            "requests" to if (live) obj("tts" to 1) else obj(),
            "timings" to
                obj(
                    "ttsSubmitMs" to 80L,
                    "ttsStartMs" to start,
                    "ttsFinishedMs" to start + 1000,
                    "confirmedMs" to 40,
                    "asrDoneMs" to 70,
                    "audioReadyMs" to start - 10,
                    (if (live) "ttsRequestMs" else "preparedVoiceMs") to 90,
                ),
        )

    @Test
    fun empiricalReplaySeparatesCachedFromNetworkAndUsesDisjointIntervals() {
        // Timings only, from the 0.2.19 ten-case emulator comparison.
        val rows =
            listOf(
                    listOf(425, 1138, 1443, 1445, 2521, 2558),
                    listOf(415, 949, 1633, 1640, 2838, 2877),
                    listOf(448, 1205, 1698, 1701, 2677, 2695),
                )
                .map { v ->
                    played(v[5].toLong()).also {
                        it.getJSONObject("timings")
                            .put("confirmedMs", v[0])
                            .put("asrDoneMs", v[1])
                            .put("ttsSubmitMs", v[2])
                            .put("ttsRequestMs", v[3])
                            .put("audioReadyMs", v[4])
                    }
                } +
                listOf(1295L, 1278L, 1351L, 1904L, 2008L, 1565L).map { played(it, false) } +
                obj("result" to "NOTE", "decision" to "NOTE", "timings" to obj("asrDoneMs" to 984))
        val summary = PlayerBaseline.summarize(rows)
        val all = summary.getJSONObject("total")
        assertEquals(9, all.getInt("submitted"))
        assertEquals(5, all.getInt("within2s"))
        assertEquals(1904, all.getInt("medianMs"))
        assertEquals(2877, all.getInt("p95Ms"))
        val fresh = summary.getJSONObject("live")
        assertEquals(3, fresh.getInt("stageSamples"))
        assertEquals(0, fresh.getInt("within2s"))
        assertEquals(3, fresh.getInt("overWithoutDecision"))
        assertEquals(1138, fresh.getInt("inputMedianMs"))
        assertEquals(496, fresh.getInt("decisionMedianMs"))
        assertEquals(1076, fresh.getInt("synthesisMedianMs"))
        assertEquals(37, fresh.getInt("playerMedianMs"))
        assertEquals(6, summary.getJSONObject("reused").getInt("measured"))
    }

    @Test
    fun failedAndIncompleteRemainInDenominatorWithoutPollutingQuantiles() {
        val failed = played(1300).put("result", "REPLACED")
        val missing = played(1000).also { it.getJSONObject("timings").remove("ttsFinishedMs") }
        val reversed = played(400).also { it.getJSONObject("timings").put("ttsFinishedMs", 399) }
        val stale = played(500).also { it.getJSONObject("timings").put("ttsSubmitMs", 501) }
        val rows = listOf(failed, missing, reversed, stale, played(2000), played(2001))
        val group = PlayerBaseline.summarize(rows).getJSONObject("live")
        assertEquals(6, group.getInt("submitted"))
        assertEquals(1, group.getInt("unfinished"))
        assertEquals(2, group.getInt("measured"))
        assertEquals(1, group.getInt("within2s"))
        assertEquals(2000.5, group.getDouble("medianMs"), 0.0)
        assertEquals(2001, group.getInt("p95Ms"))
        val many = PlayerBaseline.summarize((101L..120L).map { played(it) }).getJSONObject("live")
        assertEquals(119, many.getInt("p95Ms"))
    }

    @Test
    fun overlappingEndpointAndMissingMilestonesNeverIncreaseSampleCount() {
        val before = played(2050).also { it.getJSONObject("timings").put("asrDoneMs", -40) }
        val missing = played(2000).also { it.getJSONObject("timings").remove("audioReadyMs") }
        val invalid = played(1900).also { it.getJSONObject("timings").put("ttsRequestMs", 1950) }
        val conflict = played(1800).also { it.getJSONObject("timings").put("sessionVoiceMs", 80) }
        val report = PlayerBaseline.summarize(listOf(before, missing, invalid, conflict))
        assertEquals(1, report.getInt("unknown"))
        val live = report.getJSONObject("live")
        assertEquals(3, live.getInt("measured"))
        assertEquals(1, live.getInt("stageSamples"))
        assertEquals(40, live.getInt("inputMedianMs"))
        // 40 + (2050 - 90) is exactly two seconds.
        assertEquals(0, live.getInt("overWithoutDecision"))
    }

    @Test
    fun reportIncludesOnlyRetainedRowsAndNoSensitiveData() {
        val log = TurnDiagnostics(true, false)
        for (i in 1..121) {
            val trace = log.capture(i, 16000, 0, false, 400)
            trace.screened(TurnAction.REPLY, 2, true, false, 600)
            if (i == 1 || i == 121) {
                log.show(
                    i,
                    obj(
                        "ttsSubmitMs" to 760,
                        "ttsStartMs" to 810,
                        "ttsFinishedMs" to 2500,
                        "private" to "secret",
                    ),
                )
                trace.metrics.mark(TurnStep.SESSION_VOICE)
                trace.started(CueOutput.BLUETOOTH)
                trace.finished(null)
            } else trace.waitForMore()
        }
        val report = log.report()
        assertFalse(report.toString().contains("secret"))
        assertEquals(1, report.getInt("earlierTurnsOmitted"))
        val summary = report.getJSONObject("playerBaseline")
        assertEquals(119, summary.getInt("replyWithoutSubmission"))
        assertEquals(1, summary.getJSONObject("reused").getInt("submitted"))
        assertFalse(summary.getJSONObject("live").has("medianMs"))
    }
}
