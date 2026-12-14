package io.tingcue.lite

import android.content.Context
import android.media.*
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

// ASR commonly restores Chinese pauses and terminal punctuation. Keep word
// boundaries, signs, decimal points, letter case and all other corrections.
internal fun sameWording(first: String, second: String): Boolean {
    fun key(text: String) = text.trim().trimEnd('。', '？', '！').replace("，", "")
    return key(first) == key(second)
}

class Meeting(private val app: TingCue) {
    private val voiceEncoder = VoiceEncoder(app.assets)
    private val voiceFeatures =
        ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(3))
    private val captureThread = Executors.newSingleThreadExecutor()
    private val persistence = Executors.newSingleThreadExecutor()
    private val liveRequests = Executors.newFixedThreadPool(2)
    private val corrections =
        ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(2))
    private lateinit var transcript: CloudTranscript
    private val retrieval = Executors.newSingleThreadExecutor()
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    private val speech = DeepSeekSpeech(attributes, app.agent)
    private var previewId = 0
    private var previewFocus: AudioFocusRequest? = null

    private class CueRequest(val question: String) {
        val token = Generation()
        var waiting = false
        var retry = false
        var endedAt = 0L
        var confirmedAt = 0L
        var approvedAt = 0L
        var sentence = ""
        var refs = emptyList<Source>()
        var foundAt = 0L
        var readyAt = 0L
    }

    // A microphone onset starts a new turn. Completed turns retain their own in-flight work.
    private val requests = mutableMapOf<Int, CueRequest>()
    private var capture: Capture? = null
    private var closing: (() -> Unit)? = null
    private var id = ""
    private var playbackId = 0L
    private var turn = 0
    private var history = mutableListOf<JSONObject>()
    private var sessionRefs = listOf<Source>()
    var timings = JSONObject()
        private set

    private var diagnostics: TurnDiagnostics? = null
    private var endReason = ""

    internal fun listeningStatus() = capture?.health?.state(SystemClock.elapsedRealtime())

    internal fun turnStatus() = diagnostics?.latest()

    internal fun diagnosticsReport() = diagnostics?.report(recording, recordingSamples)

    internal fun clearDiagnostics() {
        check(phase == "idle")
        diagnostics = null
    }

    private var focus: AudioFocusRequest? = null
    var phase = "idle"
        private set

    var cue = ""
        private set

    var delay: Double? = null
        private set

    var latestRefs = listOf<Source>()
        private set

    val lines = mutableListOf<org.json.JSONObject>()

    fun stopPreview() {
        previewId++
        previewFocus?.let {
            speech.stop()
            audio.abandonAudioFocusRequest(it)
        }
        previewFocus = null
    }

    fun preview() {
        if (phase != "idle") return
        stopPreview()
        if (!app.keys.configured()) {
            app.message("noKey")
            return
        }
        val token = previewId
        val request =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(
                    { change -> if (change < 0 && token == previewId) stopPreview() },
                    app.main,
                )
                .build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            app.message("audioFailed")
            return
        }
        previewFocus = request
        app.message("voiceLoading")
        val text = if (app.lang == "en") "Audio playback is ready." else "语音播报已就绪。"
        speech.speak(
            text,
            { app.main.post { if (previewId == token) app.message("voicePlaying") } },
        ) { error ->
            app.main.post {
                if (previewId == token) {
                    stopPreview()
                    app.message(error ?: "voiceComplete")
                }
            }
        }
    }

    @Volatile
    var recording = "off"
        private set

    @Volatile
    var recordingSamples = 0L
        private set

    fun start(keepAudio: Boolean = false, onClosed: () -> Unit) {
        if (phase != "idle") return
        if (!app.keys.configured()) {
            app.message("noKey")
            onClosed()
            return
        }
        stopPreview()
        phase = "connecting"
        closing = onClosed
        id = UUID.randomUUID().toString()
        val session = id
        val topic = app.topic
        val lang = app.lang
        recording = if (keepAudio) "writing" else "off"
        recordingSamples = 0
        val initialized = persistence.submit { app.library.start(topic, lang, session) }
        val voices = VoiceContext()
        val log = TurnDiagnostics(true, keepAudio)
        log.deepSeekVoice = true
        diagnostics = log
        endReason = ""
        timings = JSONObject()
        transcript =
            CloudTranscript(
                app.library,
                session,
                persistence,
                corrections,
                Executor { action -> app.main.post(action) },
                app.agent::transcribe,
                app::retryArchive,
            )
        turn = 0
        sessionRefs = emptyList()
        val pinAtStart = app.pinned
        if (topic.isNotBlank() || pinAtStart.isNotBlank()) {
            retrieval.execute {
                val remembered = app.library.search(topic, topic, pinAtStart)
                app.main.post { if (session == id) sessionRefs = remembered }
            }
        }
        history.clear()
        lines.clear()
        latestRefs = emptyList()
        cue = ""
        delay = null
        focus =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(
                    { change -> if (change < 0 && phase != "idle") stop("focusLost") },
                    app.main,
                )
                .build()
        if (audio.requestAudioFocus(focus!!) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            stop("focusLost")
            return
        }
        runCatching { voiceFeatures.execute { runCatching { voiceEncoder.warm() } } }
        fun ui(action: () -> Unit) =
            app.main.post { if (id == session && phase != "idle") action() }
        var writer: RecordingWriter? = null
        var interrupted = false
        val worker =
            Capture(
                app,
                object : CaptureEvents {
                    override fun inputSummary(total: Long, zeroSamples: Long) {
                        if (total == zeroSamples) interrupted = true
                        ui { log.inputSummary(total, zeroSamples) }
                    }

                    override fun inputRecovered(reason: InputRecovery, samplesRead: Long) {
                        interrupted = true
                        if (keepAudio && writer != null)
                            persistence.execute {
                                runCatching {
                                    app.library.recordingGap(session, samplesRead, reason)
                                }
                            }
                        ui {
                            log.restart(reason, samplesRead)
                            app.message("micRecovered")
                        }
                    }

                    override fun decoderGap(start: Long, count: Long) {
                        ui {
                            log.decoderGap(start, count)
                            app.message("decoderGap")
                        }
                    }

                    override fun ready() {
                        ui {
                            if (phase == "connecting") {
                                phase = "active"
                                app.update()
                            }
                        }
                    }

                    override fun onset() {
                        ui { onSpeechOnset() }
                    }

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) {
                        ui {
                            val finishedTurn = turn
                            val canPrompt = !continued && phase == "active"
                            val confirmedAt = SystemClock.elapsedRealtime()
                            val trace =
                                log.capture(
                                    finishedTurn,
                                    (range.last - range.first + 1).coerceAtLeast(0),
                                    0,
                                    continued,
                                    confirmedAt - end,
                                    range.first,
                                )
                            trace.transcribing()
                            val recent =
                                history
                                    .takeLast(4)
                                    .joinToString("\n") { it.optString("text") }
                                    .takeLast(1800)
                            // Compute speaker features while DeepSeek transcribes the clip.
                            val embedding =
                                try {
                                    voiceFeatures.submit<FloatArray?> { voiceEncoder.encode(pcm) }
                                } catch (_: java.util.concurrent.RejectedExecutionException) {
                                    null
                                }
                            fun screen(
                                candidate: String,
                                token: Generation,
                            ): Pair<FloatArray?, TurnAction> {
                                // No voice can match an empty bank. Let the first
                                // embedding run concurrently with the network request.
                                val compare = voices.hasReference()
                                val vector =
                                    if (compare)
                                        runCatching { embedding?.get(400, TimeUnit.MILLISECONDS) }
                                            .getOrNull()
                                    else null
                                val context =
                                    obj(
                                        "utterance" to candidate,
                                        "topic" to topic,
                                        "previous" to recent,
                                        "voiceHint" to voices.hint(vector),
                                    )
                                val action =
                                    TurnAction.valueOf(
                                        app.agent.generate("relevance", context, lang, token).trim()
                                    )
                                val observed =
                                    vector
                                        ?: runCatching { embedding?.get(0, TimeUnit.MILLISECONDS) }
                                            .getOrNull()
                                return observed to action
                            }
                            transcript.appendRoom(
                                "",
                                pcm,
                                if (keepAudio) range else null,
                                { candidate ->
                                    ui {
                                        trace.transcribed()
                                        if (canPrompt && phase == "active")
                                            requestFor(finishedTurn, candidate).endedAt = end
                                        app.update()
                                    }
                                    val (vector, action) = screen(candidate, Generation())
                                    val decision =
                                        if (!canPrompt) action
                                        else
                                            ReplyReview.decide(candidate, action) {
                                                ui { trace.review() }
                                                TurnAction.valueOf(
                                                    app.agent
                                                        .generate(
                                                            "review",
                                                            obj(
                                                                "utterance" to candidate,
                                                                "previous" to recent,
                                                                "topic" to topic,
                                                                "voiceHint" to voices.hint(vector),
                                                            ),
                                                            lang,
                                                        )
                                                        .trim()
                                                )
                                            }
                                    voices.observe(vector, decision)
                                    decision
                                },
                                { error ->
                                    if (session == id) {
                                        if (error == "cloudAsrFailed") trace.transcriptionFailed()
                                        else trace.screenFailed(error == "filterTimeout")
                                        app.message(error ?: "filterUnavailable")
                                    }
                                },
                            ) { accepted, cloudFinal, action ->
                                if (session != id) return@appendRoom
                                trace.screened(
                                    action,
                                    accepted.length,
                                    cloudFinal,
                                    true,
                                    SystemClock.elapsedRealtime() - end,
                                )
                                if (action == TurnAction.REPLY || action == TurnAction.NOTE) {
                                    val line =
                                        obj("text" to accepted, "role" to "room", "asr" to "cloud")
                                    showLine(line)
                                    // Decisions arrive in transcript order. A newer relevant
                                    // statement supersedes older prepared replies; noise
                                    // cannot.
                                    requests.keys
                                        .filter { it < finishedTurn }
                                        .forEach { old ->
                                            log[old]?.interrupt("REPLACED")
                                            cancelRequest(old)
                                        }
                                    if (
                                        action == TurnAction.REPLY && canPrompt && phase == "active"
                                    ) {
                                        val request = requestFor(finishedTurn, accepted)
                                        request.endedAt = end
                                        request.confirmedAt = confirmedAt
                                        request.approvedAt = SystemClock.elapsedRealtime()
                                        deliver(finishedTurn, request)
                                    } else cancelRequest(finishedTurn)
                                    history.add(line)
                                    if (history.size > 10) history.removeAt(0)
                                } else {
                                    cancelRequest(finishedTurn)
                                }
                                app.update()
                            }
                            app.update()
                        }
                    }
                },
                retain =
                    if (keepAudio)
                        { block, count ->
                            if (writer?.offer(block, count) == true) recordingSamples += count
                        }
                    else null,
            )
        log.health = worker.health
        capture = worker
        captureThread.execute {
            var issue = ""
            try {
                initialized.get()
                if (keepAudio)
                    try {
                        app.library.beginRecording(session)
                        writer =
                            RecordingWriter(
                                app.library.audioDir(session),
                                { part -> app.library.segment(session, part) },
                                { status, saved ->
                                    val stored =
                                        try {
                                            app.library.recordingStatus(session, status)
                                            status
                                        } catch (_: Exception) {
                                            "interrupted"
                                        }
                                    app.main.post {
                                        if (session == id) {
                                            recording = stored
                                            recordingSamples = saved
                                            if (stored == "interrupted")
                                                app.message("recordingInterrupted")
                                            app.update()
                                        }
                                    }
                                },
                            )
                    } catch (_: Exception) {
                        ui {
                            recording = "interrupted"
                            app.message("recordingInterrupted")
                        }
                    }
                worker.run()
            } catch (e: Throwable) {
                issue = if (e is SecurityException) "micDenied" else app.errorCode(e)
            } finally {
                writer?.finish(interrupted || issue.isNotEmpty())
                ui {
                    if (issue.isNotEmpty()) {
                        endReason = issue
                        app.message(issue)
                    }
                    cleanup()
                }
            }
        }
        app.update()
    }

    internal fun onSpeechOnset() {
        if (phase != "active") return
        if (requests[turn]?.endedAt == 0L) cancelRequest(turn)
        turn++
        app.update()
    }

    private fun showLine(line: JSONObject) {
        lines.add(line)
        if (lines.size > 120) lines.removeAt(0)
    }

    private fun cancelRequest(turnId: Int) {
        val request = requests.remove(turnId) ?: return
        request.token.cancel()
    }

    private fun requestFor(turnId: Int, text: String): CueRequest {
        val existing = requests[turnId]
        return if (existing != null && sameWording(existing.question, text)) existing
        else begin(turnId, text)
    }

    private fun recall(
        text: String,
        previous: String,
        topic: String,
        pin: String,
        initial: List<Source>,
    ): List<Source> {
        val hits = app.library.search(text, topic, pin)
        if (hits.isNotEmpty()) return hits
        if (previous.isNotBlank()) {
            val contextHits = app.library.search(previous, topic, pin)
            if (contextHits.isNotEmpty()) return contextHits
        }
        return initial
    }

    private fun begin(turnId: Int, text: String, retry: Boolean = false): CueRequest {
        val prior = requests.remove(turnId)
        prior?.token?.cancel()
        val request = CueRequest(text).also { it.retry = retry }
        requests[turnId] = request
        val token = request.token
        val priorTurns = history
        val previous =
            priorTurns.takeLast(8).joinToString("\n") { it.optString("text") }.takeLast(4500)
        val topic = app.topic
        val pin = app.pinned
        val previousTurn = priorTurns.lastOrNull()?.optString("text").orEmpty()
        val initial = sessionRefs
        val scene = app.scene
        val priorCue = cue
        val lang = app.lang
        liveRequests.execute {
            if (token.cancelled) return@execute
            try {
                val refs = recall(text, previousTurn, topic, pin, initial)
                val foundAt = SystemClock.elapsedRealtime()
                val input =
                    obj(
                        "question" to text,
                        "scene" to scene,
                        "topic" to topic,
                        "previous" to previous,
                        "priorCue" to priorCue,
                        "preferences" to jsonList(app.library.preferences()),
                        "references" to jsonList(refs.map { it.json() }),
                    )
                if (retry) input.put("confirmedOpportunity", true)
                fun offer(sentence: String) {
                    val readyAt = SystemClock.elapsedRealtime()
                    app.main.post {
                        if (requests[turnId] === request && phase == "active") {
                            request.foundAt = foundAt
                            request.readyAt = readyAt
                            request.sentence = sentence
                            request.refs = refs
                            deliver(turnId, request)
                        }
                    }
                }
                var started = false
                val answer =
                    app.agent.generate("cue", input, lang, token) { draft ->
                        if (!started && !draft.startsWith("[")) {

                            val end = Regex("[。！？!?]|(?<![0-9])\\.(?:\\s|$)|\\.\\s").find(draft)
                            if (end != null) {
                                started = true
                                offer(draft.substring(0, end.range.last + 1).trim())
                            }
                        }
                    }
                if (!started && answer != "[WAIT]" && answer.isNotBlank()) offer(answer)
                else if (!started)
                    app.main.post {
                        if (requests[turnId] === request) {
                            request.waiting = true
                            deliver(turnId, request)
                        }
                    }
            } catch (e: Exception) {
                app.main.post {
                    if (requests[turnId] === request) {
                        diagnostics
                            ?.get(turnId)
                            ?.generationFailed(e is java.io.InterruptedIOException)
                        cancelRequest(turnId)
                        app.message(app.errorCode(e))
                    }
                }
            }
        }
        return request
    }

    private fun deliver(turnId: Int, request: CueRequest) {
        if (request.approvedAt == 0L || phase != "active") return
        if (request.waiting) {
            // The speculative generator may have chosen WAIT before the final
            // relevance decision. Retry once, with current context, only for
            // approved questions. Replacement and stop still cancel the token.
            if (ReplyReview.retryAfterWait(request.question, request.retry)) {
                diagnostics?.get(turnId)?.retry()
                val next = begin(turnId, request.question, retry = true)
                next.endedAt = request.endedAt
                next.confirmedAt = request.confirmedAt
                next.approvedAt = request.approvedAt
                return
            }
            diagnostics?.get(turnId)?.waitForMore()
            cancelRequest(turnId)
            return
        }
        if (request.sentence.isBlank()) return
        requests.remove(turnId)
        val endTime = request.endedAt
        timings = JSONObject()
        diagnostics?.show(turnId, timings)
        timings.put("confirmedMs", request.confirmedAt - endTime)
        timings.put("retrievedMs", request.foundAt - endTime)
        timings.put("sentenceReadyMs", request.readyAt - endTime)
        timings.put("approvedMs", request.approvedAt - endTime)
        timings.put("shownMs", SystemClock.elapsedRealtime() - endTime)
        cue = request.sentence
        latestRefs = request.refs
        delay = null
        showLine(obj("role" to "coach", "text" to cue))
        transcript.coach(cue)
        // Mic onsets invalidate speculative replies. Only replacement playback or a
        // session boundary invalidates the confirmed cue that is already on screen.
        val token = ++playbackId
        val cueEnd = endTime
        timings.put("ttsSubmitMs", SystemClock.elapsedRealtime() - endTime)
        speech.speak(
            cue,
            { output ->
                val at = SystemClock.elapsedRealtime()
                app.main.post {
                    if (playbackId == token && phase == "active") {
                        diagnostics?.get(turnId)?.started(output)
                        val elapsed = at - cueEnd
                        timings.put("ttsStartMs", elapsed)
                        delay = elapsed / 1000.0
                        app.update()
                    }
                }
            },
            onAudioReady = { submitted, ready ->
                app.main.post {
                    if (playbackId == token && phase == "active") {
                        timings.put("synthesisQueuedMs", submitted - cueEnd)
                        timings.put("audioReadyMs", ready - cueEnd)
                    }
                }
            },
        ) { error ->
            val completed = SystemClock.elapsedRealtime()
            app.main.post {
                if (playbackId == token && phase == "active") {
                    diagnostics?.get(turnId)?.finished(error)
                    if (error != null) app.message(error)
                    else timings.put("ttsFinishedMs", completed - cueEnd)
                }
            }
        }
        app.update()
    }

    fun stop(reason: String = "") {
        if (phase == "idle" || phase == "ending") return
        endReason = reason
        phase = "ending"
        speech.stop()
        requests.keys.toList().forEach(::cancelRequest)
        capture?.stop()
        if (reason.isNotBlank()) app.message(reason)
        if (capture == null) cleanup() else app.update()
    }

    private fun cleanup() {
        diagnostics?.end(endReason)
        phase = "idle"
        playbackId++
        capture = null
        lines.removeAll { it.optString("asr") == "unscreened" }
        requests.keys.toList().forEach(::cancelRequest)
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        speech.stop()
        transcript.close()
        closing?.invoke()
        closing = null
        app.update()
    }
}
