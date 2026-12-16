package io.tingcue.lite

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** A different decoded length is a transport problem, not an incomplete speaker request. */
internal class AsrDurationMismatch : java.io.IOException()

internal fun asrResponse(body: org.json.JSONObject, bytes: Int, timing: TransportTiming): String {
    require(bytes > 0 && bytes % 2 == 0)
    // Compare the actual 16 kHz PCM payload, not the room span, WAV header,
    // pre-roll or original recording. Early and verification calls use different audio.
    val sent = bytes / 32
    val value = body.opt("duration_ms")
    val reported =
        (value as? Number)?.toDouble()?.takeIf { it in 0.0..120000.0 && it % 1.0 == 0.0 }?.toInt()
    timing.audio(sent, reported)
    // Keep older responses without the optional measurement usable. Never accept
    // a malformed measurement, a large discrepancy or JSON null as speech.
    if (body.has("duration_ms") && (reported == null || kotlin.math.abs(reported - sent) > 1))
        throw AsrDurationMismatch()
    return (body.opt("text") as? String)?.trim() ?: throw java.io.IOException("provider")
}

/** Session-local ordering keeps concurrent ASR and relevance checks away from the live cue path. */
internal class CloudTranscript(
    private val store: Library,
    private val meeting: String,
    private val writes: Executor,
    private val network: Executor,
    private val main: Executor,
    private val transcribe: (ByteArray, Generation) -> String,
    private val archive: () -> Unit,
    private val screening: Executor = Executor { it.run() },
) {
    private class Slot(val turn: Int?, val edge: Long?) {
        var commit: (() -> Unit)? = null
        var coach: Runnable? = null
        var released = false
        var gap = false
        var withhold: (() -> Unit)? = null

        fun match(start: Long) {
            // The first fully zero read can lag the last nonzero sample by part of a frame.
            if (!released && edge != null && start - edge in 0L until 640L) gap = true
        }
    }

    // A row number is stable even with repeated wording, screened gaps and out-of-order ASR.
    // Keep no text here and bound the mapping to the listening page's last 120 entries.
    private val persisted = linkedMapOf<Long, Int>()

    fun refreshLine(rows: List<org.json.JSONObject>, n: Long, text: String) {
        val turn = synchronized(persisted) { persisted[n] } ?: return
        rows
            .firstOrNull { it.optInt("turn") == turn && it.optString("role") == "room" }
            ?.put("text", text)
    }

    // Only an accepted, archivable REPLY grants one coach write. Expire unused grants
    // along with the diagnostic window, even if a late callback arrives after drain().
    private val coachGrants = linkedSetOf<Int>()
    private val gaps = ArrayDeque<Long>()

    fun inputReopened(reason: InputRecovery, samplesRead: Long, silentSamples: Long) {
        if (reason != InputRecovery.DIGITAL_SILENCE || silentSamples !in 1200L * 16..samplesRead)
            return
        val start = samplesRead - silentSamples
        // Input runs ahead of decoding. Retain sample offsets, never audio or text.
        if (gaps.size == 120) gaps.removeFirst()
        gaps.addLast(start)
        for (slot in slots) {
            slot.match(start)
            withdrawIfLost(slot)
        }
        drain()
    }

    private fun withdrawIfLost(slot: Slot) {
        if (!slot.gap) return
        val withdraw = slot.withhold ?: return
        slot.withhold = null
        slot.turn?.let { coachGrants.remove(it) }
        withdraw()
    }

    fun nextSpeech() {
        slots.forEach { it.released = true }
        drain()
    }

    private val slots = ArrayDeque<Slot>()
    private var closed = false
    private var archived = false

    fun appendRoom(
        draft: String,
        pcm: ByteArray?,
        range: LongRange?,
        classify: (String) -> TurnAction,
        unavailable: (String?) -> Unit,
        early: EarlyTranscript.Ticket? = null,
        metrics: TurnMetrics? = null,
        liveTurn: Int? = null,
        cleaned: SpeechCleaner.Result? = null,
        isolate: ((String) -> MixedSpeech.Selection)? = null,
        tailEdge: Long? = null,
        recent: String = "",
        onTailLoss: () -> Unit = {},
        speaker: () -> Identity = { Identity.UNKNOWN },
        resolved: (String, Boolean, TurnAction) -> Unit,
    ) {
        check(!closed)
        val slot = Slot(liveTurn, tailEdge)
        if (tailEdge != null) gaps.forEach(slot::match)
        slots.addLast(slot)
        fun resolve(
            text: String,
            cloud: Boolean,
            action: TurnAction,
            sessionOnly: Boolean = false,
        ) {
            val save = !sessionOnly && (action == TurnAction.REPLY || action == TurnAction.NOTE)
            if (save && action == TurnAction.REPLY && liveTurn != null && !closed) {
                coachGrants.add(liveTurn)
                if (coachGrants.size > 120) coachGrants.remove(coachGrants.first())
            }
            val suspect =
                save &&
                    liveTurn != null &&
                    tailEdge != null &&
                    ReplyReview.possibleFragment(text, recent)
            if (suspect) {
                slot.withhold = {
                    metrics?.mark(TurnStep.TAIL_WITHHELD)
                    onTailLoss()
                }
                withdrawIfLost(slot)
            }
            // A slow earlier screen may delay the archive, never a newer live verdict.
            if (liveTurn != null)
                resolved(text, cloud, if (suspect && slot.gap) TurnAction.PARTIAL else action)
            slot.commit = {
                if (save && !(suspect && slot.gap)) {
                    metrics?.mark(TurnStep.ARCHIVE_QUEUED)
                    val identity = speaker()
                    writes.execute {
                        val row =
                            try {
                                store.roomLine(meeting, text, range, identity)
                            } catch (_: Exception) {
                                writeFailed = true
                                return@execute
                            }
                        if (liveTurn != null)
                            synchronized(persisted) {
                                persisted[row] = liveTurn
                                if (persisted.size > 120) persisted.remove(persisted.keys.first())
                            }
                    }
                    slot.coach?.let(writes::execute)
                }
                if (liveTurn == null) resolved(text, cloud, action)
            }
            drain()
        }
        val tentative = early?.takeUnless { it.token.cancelled }
        if (pcm != null && tentative == null) metrics?.mark(TurnStep.ASR_QUEUED)
        var submission = if (pcm == null) TurnStage.SCREEN else TurnStage.ASR
        try {
            fun process(direct: Boolean) {
                val corrected =
                    pcm?.let {
                        try {
                            fun completeUpload(): String {
                                if (cleaned != null) metrics?.cleaning(cleaned, false)
                                val audio = asrInput(cleaned?.audio ?: it)
                                val token = Generation()
                                metrics?.asr(audio.size / 2, null, token.timing)
                                val result =
                                    try {
                                        transcribe(audio, token).trim()
                                    } catch (e: java.io.IOException) {
                                        // No stacked retries or submitted payloads.
                                        if (
                                            early != null ||
                                                token.cancelled ||
                                                !token.timing.disconnectedBeforeUpload(e)
                                        )
                                            throw e
                                        val retry = Generation()
                                        metrics?.reconnect(retry.timing)
                                        transcribe(audio, retry).trim()
                                    }
                                return result.also { metrics?.mark(TurnStep.ASR_DONE) }
                            }
                            val text =
                                if (tentative == null) {
                                    if (early != null) metrics?.asr(it.size / 2, early)
                                    completeUpload()
                                } else {
                                    // Early ASR can fail on a stale socket or a mismatched audio
                                    // length.
                                    // Retry once with the final waveform, never a partial draft.
                                    try {
                                        if (cleaned != null) metrics?.cleaning(cleaned, true)
                                        try {
                                            tentative.result().trim().also {
                                                tentative.completed?.let { at ->
                                                    metrics?.mark(TurnStep.ASR_DONE, at)
                                                }
                                            }
                                        } finally {
                                            metrics?.asr(it.size / 2, tentative)
                                        }
                                    } catch (e: Exception) {
                                        if (!tentative.canRetry(e)) throw e
                                        // A mismatched receipt can only request a different,
                                        // finalized waveform, never replay the same upload.
                                        if (e is AsrDurationMismatch &&
                                            asrInput(cleaned?.audio ?: it).size / 2 == tentative.samples)
                                            throw e
                                        metrics?.failed(TurnStage.EARLY_ASR, e)
                                        metrics?.mark(TurnStep.ASR_QUEUED)
                                        completeUpload()
                                    }
                                }
                            if (draft.isBlank() && BudgetCheck.needsCheck(text)) {
                                // Always verify amounts against the original recording, even if
                                // the primary upload used the enhanced signal.
                                val second =
                                    if (!BudgetCheck.requiresSecondPass(text)) null
                                    else
                                        try {
                                            val token = Generation()
                                            metrics?.request(TurnStage.VERIFY, token.timing)
                                            transcribe(asrInput(it, 120), token).trim()
                                        } catch (e: Exception) {
                                            metrics?.failed(TurnStage.VERIFY, e)
                                            null
                                        } finally {
                                            metrics?.mark(TurnStep.VERIFY_DONE)
                                        }
                                BudgetCheck.reconcile(text, second)
                            } else text.takeIf(String::isNotEmpty)
                        } catch (e: Exception) {
                            metrics?.failed(TurnStage.ASR, e)
                            if (draft.isBlank()) {
                                // There is nothing to screen. Release the slot even if all
                                // screening workers are busy, preserving the first failure.
                                main.execute {
                                    unavailable("cloudAsrFailed")
                                    resolve("", false, TurnAction.DROP)
                                }
                                return
                            }
                            null
                        }
                    }
                val original = BudgetCheck.checked(draft, corrected)
                try {
                    if (!direct) metrics?.mark(TurnStep.SCREEN_QUEUED)
                    val screen = Runnable {
                        metrics?.mark(TurnStep.SCREEN_WORKER)
                        // Filter once, before recall and archive. Neither a failed half-decision
                        // nor a later coach can restore discarded text.
                        var text = ""
                        var sessionOnly = false
                        val action =
                            try {
                                if (isFiller(original)) TurnAction.DROP
                                else {
                                    val selected = isolate?.invoke(original)
                                    sessionOnly = selected?.sessionOnly == true
                                    val approved = selected?.text ?: original
                                    check(approved in original)
                                    text = approved
                                    when {
                                        text.isBlank() -> TurnAction.BACKGROUND
                                        selected?.uncertain == true -> TurnAction.PARTIAL
                                        else -> classify(text)
                                    }
                                }
                            } catch (e: Exception) {
                                if (text.isNotEmpty()) metrics?.failed(TurnStage.SCREEN, e)
                                val reason =
                                    if (e is java.io.InterruptedIOException) "filterTimeout"
                                    else
                                        e.message?.takeIf {
                                            it in setOf("keyDenied", "balance", "busy")
                                        }
                                main.execute { unavailable(reason) }
                                TurnAction.DROP
                            }
                        metrics?.mark(TurnStep.DECISION_READY)
                        main.execute { resolve(text, corrected != null, action, sessionOnly) }
                    }
                    if (direct) screen.run() else screening.execute(screen)
                } catch (e: RejectedExecutionException) {
                    metrics?.failed(TurnStage.SCREEN, e)
                    main.execute {
                        unavailable(null)
                        resolve("", corrected != null, TurnAction.DROP)
                    }
                }
            }
            val upload = Runnable { process(false) }
            when (tentative?.dispatch(upload)) {
                EarlyTranscript.Ticket.Dispatch.ATTACHED -> Unit
                EarlyTranscript.Ticket.Dispatch.SCREEN -> {
                    submission = TurnStage.SCREEN
                    metrics?.mark(TurnStep.SCREEN_QUEUED)
                    screening.execute { process(true) }
                }
                else -> network.execute(upload)
            }
        } catch (e: RejectedExecutionException) {
            if (submission == TurnStage.ASR) tentative?.cancel()
            if (early != null) metrics?.asr(0, early)
            metrics?.failed(submission, e)
            unavailable(
                if (draft.isBlank() && submission == TurnStage.ASR) "cloudAsrFailed" else null
            )
            resolve(draft, false, TurnAction.DROP)
        }
    }

    fun coach(
        turn: Int,
        text: String,
        sources: List<InputSource> = emptyList(),
        citation: Citation? = null,
    ) {
        if (closed || !coachGrants.remove(turn)) return
        val save = Runnable {
            try {
                store.recordInputs(meeting, turn, sources, text, citation)
            } catch (_: Exception) {
                writeFailed = true
            }
        }
        val pending = slots.firstOrNull { it.turn == turn }
        if (pending != null) pending.coach = save else writes.execute(save)
    }

    private var interrupted = false

    // Only the serial persistence executor reads or changes this flag.
    private var writeFailed = false
    private var onDrained: ((Boolean) -> Unit)? = null

    fun close(interrupted: Boolean = false, onDrained: ((Boolean) -> Unit)? = null) {
        if (closed) return
        this.onDrained = onDrained
        this.interrupted = interrupted
        closed = true
        coachGrants.clear()
        drain()
    }

    private fun drain() {
        while (slots.isNotEmpty()) {
            val first = slots.first()
            val commit = first.commit ?: break
            if (first.withhold != null && !first.released && !closed) break
            slots.removeFirst()
            commit()
        }
        if (closed && slots.isEmpty() && !archived) {
            archived = true
            val completed = onDrained
            onDrained = null
            writes.execute {
                // Do not release the foreground service at the last microphone frame.
                // All admitted screens and ordered local writes must finish first.
                val finished =
                    try {
                        store.finish(meeting, interrupted || writeFailed)
                        true
                    } catch (_: Exception) {
                        false
                    }
                try {
                    if (finished) archive()
                } finally {
                    if (completed != null) main.execute { completed(finished && !writeFailed) }
                }
            }
        }
    }
}

private val filler = Regex("""(?:嗯|呃|额|唔|啊|哦|唉|um|uhhuh|uh|erm|hmm|mmhmm|mhm)+""")

internal fun isFiller(text: String): Boolean {
    val words = text.filter { it.isLetterOrDigit() }.lowercase()
    return words.isEmpty() || filler.matches(words)
}

/**
 * Remove only exact zero samples at the edges of the upload. Keep the recording and its time
 * coordinates unchanged, including quiet consonants and pauses.
 */
internal fun asrInput(pcm: ByteArray, tailMs: Int = 240): ByteArray {
    require(pcm.size % 2 == 0)
    fun zero(i: Int) = pcm[i] == 0.toByte() && pcm[i + 1] == 0.toByte()
    var start = 0
    while (start < pcm.size && zero(start)) start += 2
    if (start == pcm.size) return pcm
    var end = pcm.size
    while (end > start && zero(end - 2)) end -= 2
    // Normalize existing digital padding. An immediate stop with no padding
    // keeps the exact final sample and does not acquire a synthetic tail.
    if (end < pcm.size || tailMs != 240) end += tailMs * 32
    if (start == 0 && end == pcm.size) return pcm
    return if (end <= pcm.size) pcm.copyOfRange(start, end)
    else pcm.copyOfRange(start, pcm.size).copyOf(end - start)
}

internal fun pcmWave(data: ByteArray): ByteArray =
    ByteBuffer.allocate(44 + data.size)
        .order(ByteOrder.LITTLE_ENDIAN)
        .apply {
            put("RIFF".toByteArray())
            putInt(data.size + 36)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(16000)
            putInt(32000)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(data.size)
            put(data)
        }
        .array()
