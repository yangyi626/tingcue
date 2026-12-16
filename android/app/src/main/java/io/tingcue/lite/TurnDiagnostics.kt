package io.tingcue.lite

import org.json.JSONObject

enum class InputRecovery {
    DEAD_OBJECT,
    READ_ERROR,
    NO_FRAMES,
    DIGITAL_SILENCE,
}

internal enum class ConnectionWarmup {
    IDLE,
    READY,
    FAILED,
    CANCELLED,
}

internal enum class CueOutput {
    BLUETOOTH,
    SPEAKER,
    WIRED,
    USB,
    OTHER,
    UNKNOWN,
}

/** Main-thread only. No text, audio, device identifiers, wall clock, or provider messages. */
internal class TurnDiagnostics(private val cloud: Boolean, private val recorded: Boolean) {
    var deepSeekVoice = false
    var connectionWarmup: ConnectionWarmup? = null
    var warmupMs = 0L
    var quoteStatus: ConnectionWarmup? = null
    var quoteMs = 0L
    var quoteFirstMs: Long? = null
    var quoteStarted = 0

    fun quoteProgress(started: Int, ready: Int, elapsed: Long) {
        if (quoteStatus != ConnectionWarmup.IDLE) return
        quoteStarted = started
        quoteReady = ready
        if (ready > 0 && quoteFirstMs == null) quoteFirstMs = elapsed
    }

    var quoteRequested = 0
    var quoteReady = 0
    private val turns = linkedMapOf<Int, Trace>()
    var health: ListeningHealth? = null

    fun latest() = turns.values.lastOrNull()?.result()

    // ASR can finish out of order. A later accepted turn supersedes older errors,
    // even if those callbacks arrive after the user dismissed the warning.
    private fun lastOutcome() = turns.values.lastOrNull { it.notice != null }

    fun notice() = lastOutcome()?.notice.orEmpty()

    fun dismissNotice() {
        lastOutcome()?.dismissNotice()
    }

    private var removed = 0
    private var deadObjects = 0
    private var readErrors = 0
    private var stalls = 0
    private var silence = 0
    private var routeLosses = 0
    private var stopReason = "ACTIVE"
    private var playing: Trace? = null

    private var samples: Long? = null
    private var zeros: Long? = null

    fun inputSummary(total: Long, zeroSamples: Long) {
        samples = total
        zeros = zeroSamples
    }

    private val gaps = ArrayDeque<JSONObject>()

    private data class InputBoundary(val sample: Long, val startupSilence: Boolean)

    private val inputBoundaries = ArrayDeque<InputBoundary>()

    private fun boundary(sample: Long, startupSilence: Boolean = false) {
        if (inputBoundaries.size == 120) inputBoundaries.removeFirst()
        inputBoundaries.addLast(InputBoundary(sample, startupSilence))
    }

    // The first VAD onset after reopening can trail the cut by more than the
    // 320 ms pre-roll. Allow four additional 40 ms frames of onset uncertainty.
    // An interval ending before the cut is never affected.
    fun crossesInputGap(range: LongRange, raw: ByteArray? = null): Boolean {
        if (range.isEmpty()) return false
        val guardSamples = 160L * recordingRate / 1000
        return inputBoundaries.any { cut ->
            if (cut.sample > range.last || cut.sample <= range.first - guardSamples)
                return@any false
            // Never waive an actual cut. Only the extra uncertainty margin
            // after a startup flatline can be resolved by a clean pre-roll.
            // Require 240 ms of exact recorded zeros *inside* this segment
            // and at least 320 ms from the cut to the first possible word.
            val distance = range.first - cut.sample
            val prefix = 240 * 16
            if (
                !cut.startupSilence ||
                    distance <= 0 ||
                    distance + prefix < 320 * 16 ||
                    raw == null ||
                    raw.size <= prefix * 2 ||
                    raw.size % 2 != 0 ||
                    range.last - range.first < prefix
            )
                return@any true
            (0 until prefix * 2).any { raw[it] != 0.toByte() }
        }
    }

    fun decoderGap(start: Long, count: Long) {
        boundary(start + count)
        if (gaps.size == 120) gaps.removeFirst()
        gaps.addLast(obj("offsetMs" to start / 16, "durationMs" to count / 16))
    }

    private val recoveries = ArrayDeque<JSONObject>()

    fun signalAfterReopen(sample: Long, waitMs: Long) {
        val point = recoveries.lastOrNull() ?: return
        if (!point.isNull("signalWaitMs") || sample / 16 < point.getLong("offsetMs")) return
        point.put("signalWaitMs", waitMs)
        point.put("signalConfirmedMs", sample / 16)
    }

    fun restart(cause: InputRecovery, samplesRead: Long, silentSamples: Long = 0L) {
        boundary(
            samplesRead,
            cause == InputRecovery.DIGITAL_SILENCE &&
                silentSamples >= 1200L * 16 &&
                samplesRead - silentSamples in 0L..640L * 16 &&
                samplesRead <= 2080L * 16,
        )
        if (recoveries.size == 120) recoveries.removeFirst()
        val point =
            obj("reason" to cause.name, "offsetMs" to samplesRead / 16, "signalWaitMs" to null)
        if (silentSamples > 0)
            point.put("zeroStartMs", (samplesRead - silentSamples).coerceAtLeast(0L) / 16)
        recoveries.addLast(point)
        when (cause) {
            InputRecovery.DEAD_OBJECT -> deadObjects++
            InputRecovery.READ_ERROR -> readErrors++
            InputRecovery.NO_FRAMES -> stalls++
            InputRecovery.DIGITAL_SILENCE -> silence++
        }
    }

    fun capture(
        number: Int,
        samples: Long,
        chars: Int,
        continued: Boolean,
        confirmMs: Long,
        start: Long = 0,
        end: Long = android.os.SystemClock.elapsedRealtime() - confirmMs,
    ): Trace {
        val trace = Trace(number, samples, chars, continued, confirmMs, start, TurnMetrics(end))
        turns[number] = trace
        if (turns.size > 120) {
            turns.remove(turns.keys.first())
            removed++
        }
        return trace
    }

    operator fun get(number: Int) = turns[number]

    private val repeatRequest =
        Regex(
            """再说|再讲|再播|再来|再重复|再读|重复一|一遍|没听清|没听见|\b(?:again|repeat|replay|once more|didn't (?:hear|catch))\b""",
            RegexOption.IGNORE_CASE,
        )

    // Main-thread decision. The original turn owns its player callback and all timing.
    // A split prompt can produce the same approved sentence while it is still audible.
    fun keepPlaying(number: Int, current: String, approved: String, question: String): Boolean {
        if (current.isBlank() || current != approved || repeatRequest.containsMatchIn(question))
            return false
        val old = playing ?: return false
        if (old !== turns[number - 1] || old.result() != "PLAYING") return false
        return turns[number]?.coalesce() == true
    }

    fun show(number: Int, timings: JSONObject) {
        playing?.interrupt("REPLACED")
        playing = turns[number]?.also { it.show(timings) }
    }

    // A speaker may feed the cue straight back to the mic. On that route, wait for
    // non-echo meeting speech to be screened before stopping audible playback.
    fun yieldToSpeech(next: Int, screened: Boolean): Boolean {
        val old = playing ?: return false
        if (!old.shouldYield(next, screened)) return false
        old.interrupt("YIELDED")
        playing = null
        return true
    }

    fun cancelPendingSpeech(): Boolean {
        if (playing?.result() != "SYNTHESIZING") return false
        interruptSpeech()
        return true
    }

    fun routeLost() {
        routeLosses++
        interruptSpeech()
    }

    fun interruptSpeech() {
        playing?.interrupt("REPLACED")
        playing = null
    }

    fun end(reason: String) {
        stopReason =
            when (reason) {
                "" -> "ENDED"
                "focusLost" -> "FOCUS_LOST"
                "micDenied" -> "MIC_ERROR"
                "micStalled" -> "MIC_STALLED"
                "recordingFailed" -> "CAPTURE_OVERLOAD"
                else -> "CAPTURE_ERROR"
            }
        turns.values.forEach { it.interrupt("STOPPED") }
        playing = null
    }

    fun report(recording: String = "off", recordingSamples: Long = 0): JSONObject {
        val rows = turns.values.map { it.json() }
        return obj(
            "schema" to 2,
            "listening" to health?.metrics(),
            "inputMs" to samples?.div(16),
            "zeroFrameMs" to zeros?.div(16),
            "input" to
                when {
                    samples == null -> "UNKNOWN_INPUT"
                    samples == 0L -> "NO_SAMPLES"
                    samples == zeros -> "ALL_ZERO"
                    health?.faintOnly(samples) == true -> "FAINT_ONLY"
                    else -> "SIGNAL"
                },
            "cloudCorrection" to cloud,
            "deepSeekVoice" to deepSeekVoice,
            "saveAudio" to recorded,
            "session" to stopReason,
            "connectionWarmup" to connectionWarmup?.name,
            "warmupMs" to warmupMs,
            "quoteStatus" to quoteStatus?.name,
            "quoteMs" to quoteMs,
            "quoteFirstMs" to quoteFirstMs,
            "quoteStarted" to if (quoteStatus != null) quoteStarted else null,
            "quoteRequested" to quoteRequested,
            "quoteReady" to quoteReady,
            "recording" to
                when (recording) {
                    "ready" -> "SAVED"
                    "writing" -> "WRITING"
                    "interrupted" -> "INTERRUPTED"
                    else -> "OFF"
                },
            "recordingMs" to recordingSamples / 16,
            "decoderGaps" to jsonList(gaps.toList()),
            "recoveries" to jsonList(recoveries.toList()),
            "deadObjectRestarts" to deadObjects,
            "readErrorRestarts" to readErrors,
            "stallRestarts" to stalls,
            "silenceRestarts" to silence,
            "routeLosses" to routeLosses,
            "earlierTurnsOmitted" to removed,
            "playerBaseline" to PlayerBaseline.summarize(rows),
            "turns" to jsonList(rows),
        )
    }

    class Trace(
        private val number: Int,
        private val samples: Long,
        private val chars: Int,
        private val continued: Boolean,
        private val confirmMs: Long,
        private val start: Long,
        val metrics: TurnMetrics,
    ) {
        private var action: TurnAction? = null
        private var screenMs: Long? = null
        private var finalChars = chars
        private var asr = "LOCAL"
        private var state = "SCREENING"
        private var route: CueOutput? = null
        private var timing: JSONObject? = null

        private var remoteOnly = false
        private var transcribing = false

        fun transcribing() {
            remoteOnly = true
            asr = "CLOUD"
            transcribing = true
        }

        fun transcribed() {
            transcribing = false
        }

        fun result() = if (state == "SCREENING" && transcribing) "TRANSCRIBING" else state

        private var uncertainAmount = false

        fun amountUncertain() {
            uncertainAmount = true
        }

        private var reviewed = false
        private var retried = false

        fun review() {
            reviewed = true
        }

        fun retry() {
            retried = true
        }

        fun skipped() {
            state = if (chars == 0) "NO_TEXT" else "FILLER"
        }

        // null means no verdict yet. An empty code retires earlier warnings.
        var notice: String? = null
            private set

        fun dismissNotice() {
            notice = ""
        }

        private fun issue(stage: TurnStage, fallback: String): String =
            when (metrics.failure(stage)) {
                "AUTH" -> "keyDenied"
                "BALANCE" -> "balance"
                "RATE_LIMIT" -> "busy"
                "NETWORK",
                "TIMEOUT" ->
                    when (stage) {
                        TurnStage.ASR -> "asrNetwork"
                        TurnStage.CUE -> "cueNetwork"
                        else -> fallback
                    }
                "QUEUE_FULL" -> "turnBacklog"
                else -> fallback
            }

        fun transcriptionFailed() {
            if (state != "SCREENING") return
            state = "ASR_FAILED"
            notice = issue(TurnStage.ASR, "cloudAsrFailed")
        }

        fun screenFailed(timeout: Boolean = false) {
            if (state != "SCREENING") return
            state = if (timeout) "SCREEN_TIMEOUT" else "SCREEN_FAILED"
            notice = issue(TurnStage.SCREEN, if (timeout) "filterTimeout" else "filterUnavailable")
        }

        fun screened(
            decision: TurnAction,
            length: Int,
            corrected: Boolean,
            fallback: Boolean,
            elapsed: Long,
        ) {
            screenMs = elapsed
            finalChars = length
            asr =
                when {
                    remoteOnly || corrected -> "CLOUD"
                    fallback -> "FALLBACK"
                    else -> "LOCAL"
                }
            if (state == "ASR_FAILED") {
                asr = "CLOUD"
                return
            }
            if (state == "SCREEN_FAILED" || state == "SCREEN_TIMEOUT") return
            action = decision
            if (state != "SCREENING") return
            if (decision != TurnAction.DROP && length > 0) notice = ""
            state =
                when {
                    decision == TurnAction.BACKGROUND -> decision.name
                    length == 0 -> "NO_TEXT"
                    continued -> "CONTINUED"
                    decision == TurnAction.REPLY -> "GENERATING"
                    else -> decision.name
                }
        }

        fun withholdTail() {
            // Preserve any playback or failure already observed.
            if (state == "NOTE" || state == "GENERATING" || state == "WAIT") {
                action = TurnAction.PARTIAL
                state = "PARTIAL"
            }
        }

        fun waitForMore() {
            if (state == "GENERATING") state = "WAIT"
        }

        fun coalesce(): Boolean {
            if (state != "GENERATING") return false
            state = "ALREADY_PLAYING"
            return true
        }

        fun unsupported() {
            if (state == "GENERATING") state = "UNSUPPORTED"
        }

        fun generationFailed(timeout: Boolean) {
            if (state != "GENERATING") return
            state = if (timeout) "GENERATION_TIMEOUT" else "GENERATION_FAILED"
            notice = issue(TurnStage.CUE, "cueUnavailable")
        }

        fun shouldYield(next: Int, screened: Boolean): Boolean =
            number < next &&
                (state == "SYNTHESIZING" ||
                    (state == "PLAYING" &&
                        (screened || route == CueOutput.BLUETOOTH || route == CueOutput.WIRED)))

        fun interrupt(reason: String) {
            if (state in setOf("SCREENING", "GENERATING", "SYNTHESIZING", "PLAYING")) {
                metrics.mark(TurnStep.CANCELLED)
                state =
                    when (reason) {
                        "REPLACED" -> "REPLACED"
                        "YIELDED" -> "YIELDED"
                        "EXPIRED" -> "EXPIRED"
                        else -> "STOPPED"
                    }
            }
        }

        fun show(metrics: JSONObject) {
            timing = metrics
            state = "SYNTHESIZING"
        }

        fun started(output: CueOutput) {
            if (state != "SYNTHESIZING") return
            state = "PLAYING"
            route = output
        }

        var voiceIssue: String? = null
            private set

        fun finished(error: String?) {
            if (error == "expired") return interrupt("EXPIRED")
            if (state != "PLAYING" && state != "SYNTHESIZING") return
            voiceIssue =
                when (error) {
                    "balance",
                    "busy",
                    "noKey",
                    "keyDenied",
                    "voiceNetwork" -> error
                    else -> null
                }
            state =
                when (error) {
                    null -> if (state == "PLAYING") "PLAYED" else "PLAYBACK_FAILED"
                    "audioFailed" -> "PLAYBACK_FAILED"
                    else -> "SYNTHESIS_FAILED"
                }
        }

        fun json(): JSONObject {
            val times = obj("confirmedMs" to confirmMs, "screenedMs" to screenMs)
            // Whitelist numeric fields even if live timing data later gains debugging fields.
            timing?.let { metrics ->
                for (k in
                    listOf(
                        "retrievedMs",
                        "sentenceReadyMs",
                        "approvedMs",
                        "shownMs",
                        "ttsSubmitMs",
                        "synthesisQueuedMs",
                        "audioReadyMs",
                        "ttsStartMs",
                        "ttsFinishedMs",
                    )) {
                    (metrics.opt(k) as? Number)?.let { times.put(k, it.toLong()) }
                }
            }
            return metrics.appendTo(
                obj(
                    "turn" to number,
                    "offsetMs" to start / 16,
                    "spanMs" to samples / 16,
                    "draftChars" to chars,
                    "finalChars" to finalChars,
                    "asr" to asr,
                    "decision" to action?.name,
                    "amountUncertain" to uncertainAmount,
                    "reviewedNote" to reviewed,
                    "retriedWait" to retried,
                    "result" to result(),
                    "output" to route?.name,
                    "timings" to times,
                )
            ).also { it.put("latency", TurnLatency.describe(it)) }
        }
    }
}
