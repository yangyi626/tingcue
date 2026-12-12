package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class TurnDiagnosticsTest {
    private val log = TurnDiagnostics(false, true)

    private fun reply(i: Int) =
        log.capture(i, 16000L, 10, false, 400).apply {
            screened(TurnAction.REPLY, 11, true, false, 550)
        }

    private fun results() =
        log.report().getJSONArray("turns").let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it).getString("result") }
        }

    @Test
    fun onlyApprovedNumericMetricsSurviveAndTurnsDoNotShareTiming() {
        val a = reply(1)
        log.show(
            1,
            obj("ttsStartMs" to 1220, "secret" to "hidden", "shownMs" to "private", "other" to 999),
        )
        a.started(CueOutput.BLUETOOTH)
        a.finished(null)
        reply(2)
        log.show(2, obj())
        reply(3)
        log.show(3, obj())
        log.end("private")
        assertEquals(listOf("PLAYED", "REPLACED", "STOPPED"), results())
        val report = log.report()
        for (k in listOf("private", "hidden", "other", "secret", "shownMs")) assertFalse(
            report.toString().contains(k)
        )
        val rows = report.getJSONArray("turns")
        assertEquals("BLUETOOTH", rows.getJSONObject(0).getString("output"))
        assertEquals(1220, rows.getJSONObject(0).getJSONObject("timings").getInt("ttsStartMs"))
        assertFalse(rows.getJSONObject(1).getJSONObject("timings").has("ttsStartMs"))
    }

    @Test
    fun distinguishSilenceFilteringWaitAndPipelineFailures() {
        log.capture(1, 0, 0, false, 0).skipped()
        log.capture(2, 100, 1, false, 100).skipped()
        log.capture(3, 900, 4, false, 200).apply {
            screenFailed()
            screened(TurnAction.DROP, 0, false, false, 1000)
        }
        reply(4).waitForMore()
        reply(5).generationFailed(false)
        reply(6).generationFailed(true)
        reply(7).apply {
            log.show(7, obj())
            finished("voiceFailed")
        }
        reply(8).apply {
            log.show(8, obj())
            finished("audioFailed")
        }
        listOf(TurnAction.NOTE, TurnAction.DROP, TurnAction.BACKGROUND).forEachIndexed { i, action
            ->
            log.capture(i + 9, 1600, 12, false, 250).screened(action, 12, false, true, 500)
        }
        log.capture(12, 1600, 12, true, 250).screened(TurnAction.REPLY, 12, false, false, 500)
        log.end("")
        assertEquals(
            listOf(
                "NO_TEXT",
                "FILLER",
                "SCREEN_FAILED",
                "WAIT",
                "GENERATION_FAILED",
                "GENERATION_TIMEOUT",
                "SYNTHESIS_FAILED",
                "PLAYBACK_FAILED",
                "NOTE",
                "DROP",
                "BACKGROUND",
                "CONTINUED",
            ),
            results(),
        )
    }

    @Test
    fun savedFileCanContainOnlyZeroFrames() {
        log.inputSummary(32000, 32000)
        val report = log.report("ready", 32000)
        assertEquals("SAVED", report.getString("recording"))
        assertEquals("ALL_ZERO", report.getString("input"))
        assertEquals(2000, report.getInt("zeroFrameMs"))
        log.inputSummary(32000, 16000)
        assertEquals("SIGNAL", log.report().getString("input"))
        log.inputSummary(0, 0)
        assertEquals("NO_SAMPLES", log.report().getString("input"))
    }

    @Test
    fun retentionAndRecoveryCountersAreBoundedToSession() {
        repeat(121) { reply(it) }
        log.restart(InputRecovery.DEAD_OBJECT, 16000)
        log.restart(InputRecovery.DIGITAL_SILENCE, 80000)
        log.end("focusLost")
        val report = log.report("interrupted", 96000)
        assertEquals("INTERRUPTED", report.getString("recording"))
        assertEquals(6000, report.getInt("recordingMs"))
        assertEquals(5000, report.getJSONArray("recoveries").getJSONObject(1).getInt("offsetMs"))
        assertEquals(120, report.getJSONArray("turns").length())
        assertNull(log[0])
        assertEquals(1, report.getInt("earlierTurnsOmitted"))
        assertEquals(1, report.getInt("deadObjectRestarts"))
        assertEquals(1, report.getInt("silenceRestarts"))
        assertEquals("FOCUS_LOST", report.getString("session"))
    }
}
