package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class TurnDiagnosticsTest {
    private val log = TurnDiagnostics(false, true)

    @Test
    fun sameApprovedLineKeepsItsPlayerOnlyWhileThePreviousTurnIsSpeaking() {
        val first = log.capture(1, 16000, 0, false, 400)
        first.screened(TurnAction.REPLY, 9, true, false, 500)
        log.show(1, obj())
        val second = log.capture(2, 16000, 0, false, 400)
        second.screened(TurnAction.REPLY, 7, true, false, 500)
        val sentence = "新人第一天，遇到问题该找谁问？"
        fun same(q: String = "说一句开场白。") = log.keepPlaying(2, sentence, sentence, q)
        assertFalse(same())
        first.started(CueOutput.SPEAKER)
        assertFalse(same("再说一遍开场白。"))
        assertFalse(same("Please repeat that."))
        assertFalse(log.keepPlaying(2, sentence, "新的开场。", "换个说法。"))
        assertFalse(log.keepPlaying(3, sentence, sentence, "另一题。"))
        assertTrue(same())
        assertEquals("ALREADY_PLAYING", second.result())
        assertEquals("PLAYING", first.result())
        first.finished(null)
        assertEquals("PLAYED", first.result())
        assertFalse(same())
    }

    @Test
    fun aProfileIsReadOnlyWhenReadyAndLogsNoWording() {
        val pending = java.util.concurrent.FutureTask { listOf("private") }
        val metrics = TurnMetrics(0L)
        fun report() = metrics.appendTo(obj("timings" to obj()))
        assertTrue(readyProfile(pending, metrics).isEmpty())
        assertTrue(report().getBoolean("profileUnavailable"))
        pending.run()
        assertEquals(listOf("private"), readyProfile(pending, metrics))
        assertEquals(1, report().getInt("profileCount"))
        assertFalse(report().toString().contains("private"))
        val failed = java.util.concurrent.FutureTask<List<String>> { error("secret") }
        failed.run()
        assertTrue(readyProfile(failed, metrics).isEmpty())
        assertTrue(report().getBoolean("profileUnavailable"))
        assertFalse(report().toString().contains("secret"))
    }

    @Test
    fun failuresAndRetriesKeepSafePerStageMeasurements() {
        var now = 1400L
        val metrics = TurnMetrics(1000L) { now }
        metrics.mark(TurnStep.ASR_QUEUED)
        now += 8
        metrics.request(TurnStage.ASR)
        now += 200
        metrics.failed(TurnStage.ASR, java.net.UnknownHostException("private.test"))
        metrics.failed(TurnStage.SCREEN, java.net.SocketTimeoutException("private input"))
        metrics.failed(TurnStage.REVIEW, java.io.IOException("private response"))
        metrics.failed(TurnStage.TTS, java.io.IOException("keyDenied"))
        metrics.queueCue()
        metrics.request(TurnStage.CUE)
        metrics.mark(TurnStep.FIRST_TEXT)
        now += 50
        metrics.queueCue()
        metrics.request(TurnStage.CUE)
        val row = metrics.appendTo(obj("timings" to obj()))
        val times = row.getJSONObject("timings")
        assertEquals(400, times.getInt("asrQueuedMs"))
        assertEquals(408, times.getInt("asrStartMs"))
        assertEquals(608, times.getInt("asrFailedMs"))
        assertEquals(658, times.getInt("cueStartMs"))
        assertFalse(times.has("firstTextMs"))
        assertEquals(2, row.getJSONObject("requests").getInt("cue"))
        val failures = row.getJSONObject("failures")
        assertEquals("TIMEOUT", failures.getString("screen"))
        assertEquals("NETWORK", failures.getString("asr"))
        assertEquals("PROVIDER", failures.getString("review"))
        assertEquals("AUTH", failures.getString("tts"))
        assertFalse(row.toString().contains("private"))
        assertFalse(row.toString().contains("keyDenied"))
    }

    @Test
    fun lateFailureCannotReplaceStoppedTurn() {
        val trace = log.capture(1, 16000, 0, false, 400)
        trace.transcribing()
        assertEquals("TRANSCRIBING", results().single())
        log.end("")
        trace.transcriptionFailed()
        assertEquals("STOPPED", results().single())
        assertTrue(trace.json().getJSONObject("timings").has("cancelledMs"))
    }

    @Test
    fun newDecisionOnlyCancelsAudioThatHasNotStarted() {
        reply(1)
        log.show(1, obj())
        assertTrue(log.cancelPendingSpeech())
        assertEquals("REPLACED", log.latest())
        val b = reply(2)
        log.show(2, obj())
        b.started(CueOutput.SPEAKER)
        assertFalse(log.cancelPendingSpeech())
        b.finished(null)
        assertEquals("PLAYED", log.latest())
    }

    @Test
    fun staleReplyCannotStartPlayingAfterExpiry() {
        val trace = reply(1)
        log.show(1, obj())
        trace.finished("expired")
        trace.started(CueOutput.SPEAKER)
        trace.finished(null)
        assertEquals("EXPIRED", trace.result())
        assertTrue(trace.json().getJSONObject("timings").has("cancelledMs"))
    }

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
    fun onlyFaintInputIsDistinctFromNoDataSilenceAndAQuietEnding() {
        val h = ListeningHealth()
        h.opened(0)
        log.health = h
        fun status(samples: Long, zeros: Long): String {
            log.inputSummary(samples, zeros)
            return log.report().getString("input")
        }
        assertEquals("NO_SAMPLES", status(0, 0))
        h.read(16000, 16000, 1000, true)
        assertEquals("ALL_ZERO", status(16000, 16000))
        h.read(48000, 0, 3000, true)
        h.frame(48000, 640, true)
        assertEquals("FAINT", h.state(3000))
        assertEquals("FAINT_ONLY", status(48000, 16000))
        h.read(48640, 0, 3040, false)
        assertEquals("SIGNAL", status(48640, 16000))
        h.read(160000, 0, 10000, true)
        assertEquals("SIGNAL", status(160000, 16000))
    }

    @Test
    fun onlyAnIntactRawLeadInAfterStartupCanResolveExtraUncertainty() {
        val cut = 1840L * 16
        val zeros = 1440L * 16
        val raw = ByteArray(16000 * 2) { if (it < 240 * 32) 0 else 1 }
        fun span(ms: Int) = (cut + ms * 16) until (cut + ms * 16 + 16000)
        log.restart(InputRecovery.DIGITAL_SILENCE, cut, zeros)
        assertFalse(log.crossesInputGap(span(120), raw))
        assertTrue(log.crossesInputGap(span(120)))
        assertTrue(log.crossesInputGap(span(120), raw.copyOf().apply { this[240 * 32 - 1] = 1 }))
        for (ms in listOf(-1, 0, 1, 40, 79)) assertTrue(log.crossesInputGap(span(ms), raw))
        assertTrue(log.crossesInputGap(span(120), raw.copyOf(100)))
        for (cause in
            listOf(InputRecovery.NO_FRAMES, InputRecovery.DEAD_OBJECT, InputRecovery.READ_ERROR)) {
            val other = TurnDiagnostics(true, true)
            other.restart(cause, cut, zeros)
            assertTrue(other.crossesInputGap(span(120), raw))
        }
        log.decoderGap(0, cut)
        assertTrue(log.crossesInputGap(span(120), raw))
        val late = TurnDiagnostics(true, true)
        late.restart(InputRecovery.DIGITAL_SILENCE, cut + 160000, zeros)
        assertTrue(late.crossesInputGap((span(120).first + 160000)..(span(120).last + 160000), raw))
    }

    @Test
    fun restartIsDistinctFromSignalReturnAndReadStalls() {
        val health = ListeningHealth()
        log.health = health
        health.read(16000, 0, 1000)
        health.read(64000, 48000, 4000)
        log.restart(InputRecovery.DIGITAL_SILENCE, 64000, 48000)
        health.read(64640, 48640, 4050)
        val report = log.report()
        val restart = report.getJSONArray("recoveries").getJSONObject(0)
        assertEquals(1000, restart.getInt("zeroStartMs"))
        assertEquals(4000, restart.getInt("offsetMs"))
        val snapshot = report.getJSONObject("listening")
        assertEquals(1000, snapshot.getInt("longestZeroStartMs"))
        assertEquals(3040, snapshot.getInt("endingZeroMs"))
        assertEquals(3000, snapshot.getInt("longestReadWaitMs"))
        health.read(65280, 0, 4090)
        assertEquals(0, health.metrics().getInt("endingZeroMs"))
    }

    @Test
    fun reopeningCanFailToRestoreAnySignal() {
        val signal = ReopenSignal(log::signalAfterReopen)
        var total = 0L
        fun input(frames: Int, faint: Boolean = false) {
            repeat(frames) {
                total += 640
                signal.read(total, 640, faint, total / 16)
            }
        }
        fun reopen() {
            log.restart(InputRecovery.NO_FRAMES, total)
            signal.opened(total / 16)
        }
        fun point(i: Int) = log.report().getJSONArray("recoveries").getJSONObject(i)
        input(15)
        reopen()
        input(2)
        input(200, true)
        input(2)
        assertTrue(point(0).isNull("signalWaitMs"))
        reopen()
        input(4, true)
        input(2)
        input(1, true)
        input(3)
        val confirmed = total / 16
        input(60)
        assertTrue(point(0).isNull("signalWaitMs"))
        assertEquals(400L, point(1).getLong("signalWaitMs"))
        assertEquals(confirmed, point(1).getLong("signalConfirmedMs"))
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
