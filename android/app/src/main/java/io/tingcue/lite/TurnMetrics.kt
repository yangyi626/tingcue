// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.io.InterruptedIOException
import java.util.concurrent.RejectedExecutionException
import org.json.JSONObject

/** All clocks share the detected end of speech. Screening and cue generation overlap. */
internal enum class TurnStep(val field: String) {
    TAIL_WITHHELD("tailWithheldMs"),
    ABRUPT_TAIL("abruptTailMs"),
    DIGITAL_BREAKS("digitalBreaksMs"),
    BRIEF_ASR("briefAsrMs"),
    ASR_QUEUED("asrQueuedMs"),
    ASR_START("asrStartMs"),
    ASR_RECONNECT("asrReconnectMs"),
    ASR_DONE("asrDoneMs"),
    SCREEN_QUEUED("screenQueuedMs"),
    SCREEN_WORKER("screenWorkerMs"),
    VERIFY_START("verifyStartMs"),
    VERIFY_DONE("verifyDoneMs"),
    EARLY_ASR("earlyAsrMs"),
    LIVE("jointDecisionMs"),
    SCOPE_CONFLICT("scopeConflictMs"),
    UNSUPPORTED("unsupportedMs"),
    VOTE_BLOCKED("voteBlockedMs"),
    OPTION_BLOCKED("optionBlockedMs"),
    LIMIT_CHECKED("limitCheckedMs"),
    ISOLATE_START("isolateStartMs"),
    ISOLATED("isolateDoneMs"),
    CALENDAR_SOURCE("calendarSourceMs"),
    CALENDAR_REPAIR("calendarRepairMs"),
    CORRECTED_DAY("correctedDayMs"),
    MIXED_FILTERED("mixedFilteredMs"),
    MIXED_UNCERTAIN("mixedUncertainMs"),
    SCREEN_START("screenStartMs"),
    SETTLED("settledMs"),
    REVIEW_START("reviewStartMs"),
    DECISION_READY("decisionReadyMs"),
    ARCHIVE_QUEUED("archiveQueuedMs"),
    CUE_QUEUED("cueQueuedMs"),
    SEARCH_START("retrievalStartMs"),
    RETRIEVED("retrievedMs"),
    CUE_START("cueStartMs"),
    FIRST_TEXT("firstTextMs"),
    SENTENCE("sentenceReadyMs"),
    APPROVED("approvedMs"),
    PREPARED_OFFER("preparedOfferMs"),
    RENDERING_OFFER("renderingOfferMs"),
    QUOTE_WAIT("quoteWaitMs"),
    QUOTE_RESUME("quoteResumeMs"),
    PREPARED_VOICE("preparedVoiceMs"),
    SESSION_VOICE("sessionVoiceMs"),
    WORDING_OFFER("wordingOfferMs"),
    BUNDLED_VOICE("bundledVoiceMs"),
    TTS_START("ttsRequestMs"),
    FIRST_PACKET("ttsFirstPacketMs"),
    FIRST_WRITE("ttsFirstWriteMs"),
    START_EXPIRED("ttsStartExpiredMs"),
    CANCELLED("cancelledMs"),
}

internal enum class TurnStage(val field: String, val start: TurnStep? = null) {
    EARLY_ASR("earlyAsr"),
    ASR("asr", TurnStep.ASR_START),
    VERIFY("verify", TurnStep.VERIFY_START),
    ISOLATE("isolate", TurnStep.ISOLATE_START),
    SCREEN("screen", TurnStep.SCREEN_START),
    REVIEW("review", TurnStep.REVIEW_START),
    CUE("cue", TurnStep.CUE_START),
    TTS("tts", TurnStep.TTS_START),
    PLAYBACK("playback"),
}

/** Shared by ASR, generation, playback and the main thread. Never retain arbitrary strings. */
internal class TurnMetrics(
    private val end: Long,
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val times = mutableMapOf<TurnStep, Long>()
    private var profileCount: Int? = null
    private var shadowMatch = false
    private var skillSteps: MutableSet<SkillStep>? = null
    private var skillMicros = 0L

    @Synchronized
    fun skill(step: SkillStep, elapsedNanos: Long = 0) {
        val steps = skillSteps ?: linkedSetOf<SkillStep>().also { skillSteps = it }
        steps.add(step)
        skillMicros += elapsedNanos.coerceAtLeast(0) / 1000L
    }

    @Synchronized
    fun markDeliveryMatch() {
        shadowMatch = true
    }

    @Synchronized
    fun profile(count: Int?) {
        profileCount = count ?: -1
    }

    private var ownerCheck: OwnerTiming? = null

    @Synchronized
    fun owner(timing: OwnerTiming) {
        ownerCheck = timing
    }

    private var checkedOverlap = false
    private var acoustic: OverlapEvidence? = null

    @Synchronized
    fun overlap(evidence: OverlapEvidence?) {
        checkedOverlap = true
        acoustic = evidence
    }

    private var denoiseUsed: Boolean? = null
    private var denoiseWorkMs = 0L
    private var denoiseFinishMs = 0L

    @Synchronized
    fun cleaning(result: SpeechCleaner.Result, early: Boolean) {
        denoiseUsed = if (early) result.earlyUsed else result.audio != null
        denoiseWorkMs = result.workMs
        denoiseFinishMs = result.finishMs
    }

    private var uploadMs = 0
    private var discarded = 0
    private var sparseSamples = 0
    private var reason: EarlyTranscript.Discard? = null
    private val counts = mutableMapOf<TurnStage, Int>()
    private val network = mutableMapOf<TurnStage, TransportTiming>()
    private val errors = mutableMapOf<TurnStage, Pair<String, Long>>()

    @Synchronized
    fun mark(step: TurnStep, at: Long = now()) {
        // A speculative result can arrive while the detector is still
        // holding speech. Preserve its actual interval across time zero.
        times[step] = if (step == TurnStep.ASR_DONE) at - end else (at - end).coerceAtLeast(0L)
    }

    fun canRescreen() = now() - end in 0L..2500L

    // Keep the last attempt's timings together and count all submitted requests.
    @Synchronized
    fun queueCue() {
        for (step in
            listOf(
                TurnStep.SEARCH_START,
                TurnStep.RETRIEVED,
                TurnStep.CUE_START,
                TurnStep.FIRST_TEXT,
                TurnStep.SENTENCE,
            )) times.remove(step)
        mark(TurnStep.CUE_QUEUED)
    }

    @Synchronized
    fun request(stage: TurnStage, transport: TransportTiming? = null) {
        if (transport != null) network[stage] = transport
        mark(requireNotNull(stage.start))
        counts[stage] = (counts[stage] ?: 0) + 1
    }

    // Preserve the first start so a failed connection isn't counted as queue time.
    @Synchronized
    fun reconnect(timing: TransportTiming) {
        mark(TurnStep.ASR_RECONNECT)
        network[TurnStage.ASR] = timing
        counts[TurnStage.ASR] = (counts[TurnStage.ASR] ?: 0) + 1
    }

    @Synchronized
    fun asr(samples: Int, early: EarlyTranscript.Ticket?, timing: TransportTiming? = null) {
        uploadMs = samples / 16
        if (early == null) {
            request(TurnStage.ASR, timing)
            return
        }
        val began = early.started ?: return
        network[TurnStage.EARLY_ASR] = early.token.timing
        // The ASR worker can start before the last frame still labelled
        // voiced by VAD. Preserve signed offsets to avoid losing queue /
        // network time. Durations and confirmed playback are unchanged.
        times[TurnStep.EARLY_ASR] = began - end
        sparseSamples = early.sparseSamples
        if (early.shortDigital) mark(TurnStep.BRIEF_ASR, began)
        counts[TurnStage.ASR] = (counts[TurnStage.ASR] ?: 0) + 1
        if (early.token.cancelled) {
            discarded++
            reason = early.reason
        } else {
            times[TurnStep.ASR_QUEUED] = early.queued - end
            times[TurnStep.ASR_START] = began - end
            uploadMs = early.samples / 16
        }
    }

    @Synchronized
    fun failed(stage: TurnStage, error: Exception) {
        val reason = failureReason(stage, error)
        errors[stage] = reason to (now() - end).coerceAtLeast(0L)
    }

    @Synchronized fun failure(stage: TurnStage) = errors[stage]?.first

    @Synchronized
    fun appendTo(row: JSONObject): JSONObject {
        val timings = row.getJSONObject("timings")
        times.forEach { (step, elapsed) -> timings.put(step.field, elapsed) }
        val requests = JSONObject()
        counts.forEach { (stage, count) -> requests.put(stage.field, count) }
        val wire = JSONObject()
        network.forEach { (stage, timing) ->
            val fields = timing.snapshot()
            if (fields.length() > 0) wire.put(stage.field, fields)
        }
        if (wire.length() > 0) row.put("transport", wire)
        val failures = JSONObject()
        errors.forEach { (stage, failure) ->
            failures.put(stage.field, failure.first)
            timings.put(stage.field + "FailedMs", failure.second)
        }
        if (shadowMatch) row.put("deliveryShadowMatch", true)
        skillSteps?.let {
            row.put("methodSteps", jsonList(it.map { step -> step.name }))
            timings.put("methodMatchUs", skillMicros)
        }
        profileCount?.let {
            if (it < 0) row.put("profileUnavailable", true) else row.put("profileCount", it)
        }
        ownerCheck?.let { row.put("ownerCheck", it.json()) }
        if (checkedOverlap) {
            val evidence = acoustic
            if (evidence == null) row.put("overlapUnavailable", true)
            else
                row.put("overlapDetected", evidence.detected)
                    .put("overlapSessionOnly", evidence.sessionOnly)
                    .put("overlapPermille", evidence.sharePermille)
                    .put("overlapWorkMs", evidence.workMs)
        }
        denoiseUsed?.let {
            row.put("denoiseUsed", it)
                .put("denoiseWorkMs", denoiseWorkMs)
                .put("denoiseFinishMs", denoiseFinishMs)
        }
        if (uploadMs > 0) row.put("uploadMs", uploadMs)
        if (sparseSamples > 0) row.put("sparseTailSamples", sparseSamples)
        if (discarded > 0) row.put("discardedAsr", discarded)
        reason?.let { row.put("discardReason", it.name) }
        return row.put("requests", requests).put("failures", failures)
    }
}

/** Fixed labels only. Provider response bodies and device exceptions stay off the bridge. */
internal fun failureReason(stage: TurnStage, error: Exception): String =
    when {
        error is AsrDurationMismatch -> "AUDIO_LENGTH"
        error is RejectedExecutionException -> "QUEUE_FULL"
        error is InterruptedIOException -> "TIMEOUT"
        error is java.net.UnknownHostException ||
            error is java.net.SocketException ||
            error is javax.net.ssl.SSLException -> "NETWORK"
        error is java.io.EOFException -> "INCOMPLETE"
        stage == TurnStage.PLAYBACK -> "DEVICE"
        else ->
            when (error.message) {
                "noKey",
                "keyDenied" -> "AUTH"
                "balance" -> "BALANCE"
                "busy" -> "RATE_LIMIT"
                else -> "PROVIDER"
            }
    }
