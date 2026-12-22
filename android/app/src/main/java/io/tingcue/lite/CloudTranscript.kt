package io.tingcue.lite

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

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
    network: Executor,
    private val main: Executor,
    private val transcribe: (ByteArray, Generation) -> String,
    private val archive: () -> Unit,
    screening: Executor = Executor { it.run() },
    private val limits: TranscriptLimits = TranscriptLimits(),
) {
    private val load = TranscriptLoad.open(network)
    private val uploads = TranscriptQueue(network, TurnStage.ASR, load?.route)
    private val screens = TranscriptQueue(screening, TurnStage.SCREEN)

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
        speakerClear: () -> Boolean = { true },
        resolved: (String, Boolean, TurnAction) -> Unit,
    ) {
        check(!closed)
        if (early != null && !early.claim()) return
        val slot = Slot(liveTurn, tailEdge)
        if (tailEdge != null) gaps.forEach(slot::match)
        slots.addLast(slot)
        val buffered = (pcm?.size ?: 0) + (cleaned?.audio?.size ?: 0)
        val release = load?.admitted(buffered)
        fun resolve(
            text: String,
            cloud: Boolean,
            action: TurnAction,
            sessionOnly: Boolean = false,
        ) {
            release?.invoke()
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
            slot.commit = {
                if (save && !(suspect && slot.gap)) {
                    metrics?.mark(TurnStep.ARCHIVE_QUEUED)
                    val identity = speaker()
                    val clear = speakerClear()
                    submitWrite {
                        val row =
                            try {
                                store.roomLine(meeting, text, range, identity, clear)
                            } catch (_: Exception) {
                                writeFailed = true
                                return@submitWrite
                            }
                        if (liveTurn != null)
                            synchronized(persisted) {
                                persisted[row] = liveTurn
                                if (persisted.size > 120) persisted.remove(persisted.keys.first())
                            }
                    }
                    slot.coach?.let(::submitWrite)
                }
                if (liveTurn == null) resolved(text, cloud, action)
            }
            // Install the commit before notifying the live listener. A synchronous close
            // or an exception from a UI observer must not strand the following turns.
            try {
                if (liveTurn != null)
                    resolved(text, cloud, if (suspect && slot.gap) TurnAction.PARTIAL else action)
            } finally {
                drain()
            }
        }
        val tentative = early?.takeUnless { it.token.cancelled }
        val accounted = AtomicBoolean()
        fun accountEarly() {
            if (early != null && accounted.compareAndSet(false, true))
                metrics?.asr((pcm?.size ?: 0) / 2, early)
        }
        val work =
            TranscriptWork(limits) { stage, failure ->
                accountEarly()
                if (
                    stage == TurnStage.ASR &&
                        failure is java.io.InterruptedIOException &&
                        tentative != null &&
                        tentative.completed == null
                )
                    tentative.expire()
                metrics?.failed(stage, failure)
                val code =
                    when {
                        stage == TurnStage.ASR && draft.isBlank() -> "cloudAsrFailed"
                        stage == TurnStage.SCREEN && failure is java.io.InterruptedIOException ->
                            "filterTimeout"
                        else -> null
                    }
                main.execute {
                    try {
                        unavailable(code)
                    } finally {
                        resolve("", false, TurnAction.DROP)
                    }
                }
            }
        if (pcm != null && tentative == null) metrics?.mark(TurnStep.ASR_QUEUED)
        fun screen(corrected: String?, direct: Boolean) {
            if (work.finished) return
            val original = BudgetCheck.checked(draft, corrected)
            if (!direct) metrics?.mark(TurnStep.SCREEN_QUEUED)
            val decision = Runnable {
                if (!work.watch(TurnStage.SCREEN)) return@Runnable
                metrics?.mark(TurnStep.SCREEN_WORKER)
                // Filter once, before recall and archive. Neither a failed half-decision
                // nor a later coach can restore discarded text.
                var text = ""
                var sessionOnly = false
                var screenFailure: Exception? = null
                val action =
                    try {
                        if (isFiller(original)) TurnAction.DROP
                        else {
                            val selected = isolate?.invoke(original)
                            if (work.finished) return@Runnable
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
                        screenFailure = e
                        TurnAction.DROP
                    }
                if (!work.finish()) return@Runnable
                metrics?.mark(TurnStep.DECISION_READY)
                val failure = screenFailure
                if (failure != null && text.isNotEmpty()) metrics?.failed(TurnStage.SCREEN, failure)
                main.execute {
                    try {
                        if (failure != null)
                            unavailable(
                                if (failure is java.io.InterruptedIOException) "filterTimeout"
                                else
                                    failure.message?.takeIf {
                                        it in setOf("keyDenied", "balance", "busy")
                                    }
                            )
                    } finally {
                        resolve(text, corrected != null, action, sessionOnly)
                    }
                }
            }
            if (direct) decision.run() else screens.execute(work, decision)
        }

        fun completeUpload(raw: ByteArray): String {
            if (cleaned != null) metrics?.cleaning(cleaned, false)
            val audio = asrInput(cleaned?.audio ?: raw)
            if (early?.ambiguousReplay(audio) == true) throw java.io.EOFException()
            val token = Generation()
            if (!work.watch(TurnStage.ASR, token)) return ""
            metrics?.asr(audio.size / 2, null, token.timing)
            val result =
                try {
                    transcribe(audio, token).trim()
                } catch (e: java.io.IOException) {
                    // No stacked retries or submitted payloads.
                    if (
                        early != null ||
                            work.finished ||
                            token.cancelled ||
                            !token.timing.disconnectedBeforeUpload(e)
                    )
                        throw e
                    val retry = Generation()
                    if (!work.watch(TurnStage.ASR, retry)) throw e
                    metrics?.reconnect(retry.timing)
                    transcribe(audio, retry).trim()
                }
            if (!work.finished) metrics?.mark(TurnStep.ASR_DONE)
            return result
        }

        fun recognize(raw: ByteArray): String =
            if (tentative == null) {
                accountEarly()
                completeUpload(raw)
            } else {
                // Early ASR can fail on a stale socket or a mismatched audio
                // length.
                // Retry once with the final waveform, never a partial draft.
                try {
                    if (cleaned != null) metrics?.cleaning(cleaned, true)
                    try {
                        tentative.result().trim().also {
                            tentative.completed?.let { at -> metrics?.mark(TurnStep.ASR_DONE, at) }
                        }
                    } finally {
                        accountEarly()
                    }
                } catch (e: Exception) {
                    if (work.finished || !tentative.canRetry(e)) throw e
                    // A mismatched receipt can only request a different,
                    // finalized waveform, never replay the same upload.
                    if (
                        e is AsrDurationMismatch &&
                            asrInput(cleaned?.audio ?: raw).size / 2 == tentative.samples
                    )
                        throw e
                    metrics?.failed(TurnStage.EARLY_ASR, e)
                    metrics?.mark(TurnStep.ASR_QUEUED)
                    completeUpload(raw)
                }
            }

        fun process(direct: Boolean) {
            if (work.finished) return
            if (pcm == null) return screen(null, direct)
            val text =
                try {
                    recognize(pcm)
                } catch (e: Exception) {
                    if (work.finished) return
                    // Nothing to screen. A failed upload must not occupy a decision worker.
                    if (draft.isBlank()) return work.fail(TurnStage.ASR, e)
                    metrics?.failed(TurnStage.ASR, e)
                    return screen(null, direct)
                }
            if (work.finished) return
            if (draft.isNotBlank() || !BudgetCheck.needsCheck(text))
                return screen(text.takeIf(String::isNotEmpty), direct)
            if (!BudgetCheck.requiresSecondPass(text))
                return screen(BudgetCheck.reconcile(text, null), direct)

            // A failed optional check must not erase the rest of the confirmed utterance.
            // The primary recognition may be enhanced. Verification always uses original PCM.
            val token = Generation()
            fun checked(second: String?, failure: Exception?) {
                if (failure != null) metrics?.failed(TurnStage.VERIFY, failure)
                metrics?.mark(TurnStep.VERIFY_DONE)
                screen(BudgetCheck.reconcile(text, second), false)
            }
            if (
                !work.watch(
                    TurnStage.VERIFY,
                    token,
                    verificationTimeout = { checked(null, java.net.SocketTimeoutException()) },
                )
            )
                return
            metrics?.request(TurnStage.VERIFY, token.timing)
            val second =
                try {
                    transcribe(asrInput(pcm, 120), token).trim()
                } catch (e: Exception) {
                    if (work.verified(token)) checked(null, e)
                    return
                }
            if (work.verified(token)) checked(second, null)
        }
        val upload = Runnable { process(false) }
        when (tentative?.dispatch(Runnable { work.runOnWorker(upload) }, work, uploads)) {
            EarlyTranscript.Ticket.Dispatch.ATTACHED -> Unit
            EarlyTranscript.Ticket.Dispatch.SCREEN -> {
                metrics?.mark(TurnStep.SCREEN_QUEUED)
                screens.execute(work) { process(true) }
            }
            else -> uploads.execute(work, upload)
        }
    }

    fun coach(
        turn: Int,
        text: String,
        sources: List<InputSource> = emptyList(),
        citation: Citation? = null,
        method: SkillChoice? = null,
        approved: () -> Boolean = { true },
    ) {
        if (closed || !coachGrants.remove(turn)) return
        val save = Runnable {
            // On this serial executor the matching room transaction has already
            // completed. A failed or rejected row must not leave orphan advice.
            val question = synchronized(persisted) {
                persisted.entries.firstOrNull { it.value == turn }?.key
            } ?: return@Runnable
            try {
                synchronized(store) {
                    if (approved())
                        store.recordInputs(meeting, turn, sources, text, citation, method, question)
                }
            } catch (_: Exception) {
                writeFailed = true
            }
        }
        val pending = slots.firstOrNull { it.turn == turn }
        if (pending != null) pending.coach = save else submitWrite(save)
    }

    private var interrupted = false

    @Volatile private var writeFailed = false

    // A shutting-down executor can reject the final row or the close barrier.
    // Never fall back to SQLite on the UI thread or leave the service in "ending".
    private fun submitWrite(task: Runnable): Boolean {
        var started = false
        try {
            writes.execute {
                started = true
                task.run()
            }
        } catch (e: RejectedExecutionException) {
            if (started) throw e
            writeFailed = true
            return false
        }
        return true
    }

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
            val enqueued = submitWrite {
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
                    if (finished && !writeFailed) archive()
                } finally {
                    if (completed != null) main.execute { completed(finished && !writeFailed) }
                }
            }
            if (!enqueued) completed?.invoke(false)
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
