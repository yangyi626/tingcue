package io.tingcue.lite

import org.json.JSONObject

enum class InputRecovery {
    DEAD_OBJECT,
    READ_ERROR,
    DIGITAL_SILENCE,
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
    private val turns = linkedMapOf<Int, Trace>()
    var health: ListeningHealth? = null

    fun latest() = turns.values.lastOrNull()?.result()

    private var removed = 0
    private var deadObjects = 0
    private var readErrors = 0
    private var silence = 0
    private var stopReason = "ACTIVE"
    private var playing: Trace? = null

    private var samples: Long? = null
    private var zeros: Long? = null

    fun inputSummary(total: Long, zeroSamples: Long) {
        samples = total
        zeros = zeroSamples
    }

    private val gaps = ArrayDeque<JSONObject>()

    fun decoderGap(start: Long, count: Long) {
        if (gaps.size == 120) gaps.removeFirst()
        gaps.addLast(obj("offsetMs" to start / 16, "durationMs" to count / 16))
    }

    private val recoveries = ArrayDeque<JSONObject>()

    fun restart(cause: InputRecovery, samplesRead: Long) {
        if (recoveries.size == 120) recoveries.removeFirst()
        recoveries.addLast(obj("reason" to cause.name, "offsetMs" to samplesRead / 16))
        when (cause) {
            InputRecovery.DEAD_OBJECT -> deadObjects++
            InputRecovery.READ_ERROR -> readErrors++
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
    ): Trace {
        val trace = Trace(number, samples, chars, continued, confirmMs, start)
        turns[number] = trace
        if (turns.size > 120) {
            turns.remove(turns.keys.first())
            removed++
        }
        return trace
    }

    operator fun get(number: Int) = turns[number]

    fun show(number: Int, timings: JSONObject) {
        playing?.interrupt("REPLACED")
        playing = turns[number]?.also { it.show(timings) }
    }

    fun end(reason: String) {
        stopReason =
            when (reason) {
                "" -> "ENDED"
                "focusLost" -> "FOCUS_LOST"
                "micDenied" -> "MIC_ERROR"
                "recordingFailed" -> "CAPTURE_OVERLOAD"
                else -> "CAPTURE_ERROR"
            }
        turns.values.forEach { it.interrupt("STOPPED") }
        playing = null
    }

    fun report(recording: String = "off", recordingSamples: Long = 0) =
        obj(
            "schema" to 1,
            "listening" to health?.metrics(),
            "inputMs" to samples?.div(16),
            "zeroFrameMs" to zeros?.div(16),
            "input" to
                when {
                    samples == null -> "UNKNOWN_INPUT"
                    samples == 0L -> "NO_SAMPLES"
                    samples == zeros -> "ALL_ZERO"
                    else -> "SIGNAL"
                },
            "cloudCorrection" to cloud,
            "deepSeekVoice" to deepSeekVoice,
            "saveAudio" to recorded,
            "session" to stopReason,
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
            "silenceRestarts" to silence,
            "earlierTurnsOmitted" to removed,
            "turns" to jsonList(turns.values.map { it.json() }),
        )

    class Trace(
        private val number: Int,
        private val samples: Long,
        private val chars: Int,
        private val continued: Boolean,
        private val confirmMs: Long,
        private val start: Long,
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

        fun transcriptionFailed() {
            state = "ASR_FAILED"
        }

        fun screenFailed(timeout: Boolean = false) {
            if (state == "SCREENING") state = if (timeout) "SCREEN_TIMEOUT" else "SCREEN_FAILED"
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
            state =
                when {
                    length == 0 -> "NO_TEXT"
                    continued -> "CONTINUED"
                    decision == TurnAction.REPLY -> "GENERATING"
                    else -> decision.name
                }
        }

        fun waitForMore() {
            if (state == "GENERATING") state = "WAIT"
        }

        fun generationFailed(timeout: Boolean) {
            if (state == "GENERATING")
                state = if (timeout) "GENERATION_TIMEOUT" else "GENERATION_FAILED"
        }

        fun interrupt(reason: String) {
            if (state in setOf("SCREENING", "GENERATING", "SYNTHESIZING", "PLAYING"))
                state = if (reason == "REPLACED") "REPLACED" else "STOPPED"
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

        fun finished(error: String?) {
            if (state != "PLAYING" && state != "SYNTHESIZING") return
            state =
                when (error) {
                    null -> if (state == "PLAYING") "PLAYED" else "PLAYBACK_FAILED"
                    "voiceFailed" -> "SYNTHESIS_FAILED"
                    else -> "PLAYBACK_FAILED"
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
            return obj(
                "turn" to number,
                "offsetMs" to start / 16,
                "spanMs" to samples / 16,
                "draftChars" to chars,
                "finalChars" to finalChars,
                "asr" to asr,
                "decision" to action?.name,
                "reviewedNote" to reviewed,
                "retriedWait" to retried,
                "result" to state,
                "output" to route?.name,
                "timings" to times,
            )
        }
    }
}
