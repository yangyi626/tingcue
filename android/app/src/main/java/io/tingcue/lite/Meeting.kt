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

class Meeting(private val app: TingCue) {
    private val voiceEncoder = VoiceEncoder(app.assets)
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
    private val speech = BundledSpeech(app, attributes)
    private var previewId = 0
    private var previewFocus: AudioFocusRequest? = null
    private class CueRequest(val question: String) {
        val token = Generation()
        var endedAt = 0L
        var confirmedAt = 0L
        var approved = false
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
    private var references = listOf<Source>()
    private var retrievedQuestion = ""
    private var sessionRefs = listOf<Source>()
    val timings = org.json.JSONObject()
    private var searchedAt = 0L
    private var queryVersion = 0
    private var focus: AudioFocusRequest? = null
    var phase = "idle"
        private set

    var partial = ""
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
            app.lang,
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
        val cloud = app.cloudAsr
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
        partial = ""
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
        speech.warm(lang)
        fun ui(action: () -> Unit) =
            app.main.post { if (id == session && phase != "idle") action() }
        var writer: RecordingWriter? = null
        val worker =
            Capture(
                app,
                object : CaptureEvents {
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

                    override fun partial(text: String) {
                        ui {
                            if (phase == "active") {
                                if (!isFiller(text)) partial = text
                                app.update()
                                if (SystemClock.elapsedRealtime() - searchedAt >= 300) {
                                    searchedAt = SystemClock.elapsedRealtime()
                                    val v = ++queryVersion
                                    val t = turn
                                    val previousTurn =
                                        history.lastOrNull()?.optString("text").orEmpty()
                                    val initial = sessionRefs
                                    retrieval.execute {
                                        val refs =
                                            recall(
                                                text,
                                                previousTurn,
                                                app.topic,
                                                app.pinned,
                                                initial,
                                            )
                                        ui {
                                            if (t == turn && queryVersion == v) {
                                                references = refs
                                                retrievedQuestion = text
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    override fun candidate(text: String) {
                        ui { if (phase == "active" && !isFiller(text)) begin(turn, text) }
                    }

                    override fun resume() {
                        ui { cancelRequest(turn) }
                    }

                    override fun final(
                        text: String,
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray?,
                        range: LongRange,
                    ) {
                        ui {
                            partial = ""
                            val finishedTurn = turn
                            val canPrompt = !continued && phase == "active"
                            val confirmedAt = SystemClock.elapsedRealtime()
                            if (canPrompt && !isFiller(text)) {
                                val request = requestFor(finishedTurn, text)
                                request.endedAt = end
                            } else cancelRequest(finishedTurn)
                            if (!isFiller(text) || (text.isBlank() && cloud && pcm != null)) {
                                val line = obj("role" to "room", "text" to text, "asr" to "pending")
                                if (text.isNotBlank()) showLine(line)
                                val recent =
                                    history
                                        .takeLast(4)
                                        .joinToString("\n") { it.optString("text") }
                                        .takeLast(1800)
                                transcript.appendRoom(
                                    text,
                                    if (cloud) pcm else null,
                                    if (keepAudio) range else null,
                                    { candidate ->
                                        val vector =
                                            pcm?.let {
                                                try {
                                                    voiceEncoder.encode(it)
                                                } catch (_: Exception) {
                                                    null
                                                }
                                            }
                                        val context =
                                            obj(
                                                "utterance" to candidate,
                                                "topic" to topic,
                                                "previous" to recent,
                                                "voiceHint" to voices.hint(vector),
                                            )
                                        val action =
                                            TurnAction.valueOf(
                                                app.agent
                                                    .generate("relevance", context, lang)
                                                    .trim()
                                            )
                                        voices.observe(vector, action)
                                        action
                                    },
                                    { error ->
                                        if (session == id) {
                                            line.put("asr", "unscreened")
                                            app.message(error ?: "filterUnavailable")
                                        }
                                    },
                                ) { accepted, cloudFinal, action ->
                                    if (session != id) return@appendRoom
                                    if (action == TurnAction.REPLY || action == TurnAction.NOTE) {
                                        line.put("text", accepted)
                                        line.remove("asr")
                                        if (cloud && pcm != null)
                                            line.put("asr", if (cloudFinal) "cloud" else "fallback")
                                        if (text.isBlank()) showLine(line)
                                        // Decisions arrive in transcript order. A newer relevant
                                        // statement supersedes older prepared replies; noise cannot.
                                        requests.keys.filter { it < finishedTurn }.forEach(::cancelRequest)
                                        if (action == TurnAction.REPLY && canPrompt && phase == "active") {
                                            val request = requestFor(finishedTurn, accepted)
                                            request.endedAt = end
                                            request.confirmedAt = confirmedAt
                                            request.approved = true
                                            deliver(finishedTurn, request)
                                        } else cancelRequest(finishedTurn)
                                        history.add(line)
                                        if (history.size > 10) history.removeAt(0)
                                    } else {
                                        if (phase != "active" || line.optString("asr") != "unscreened")
                                            lines.remove(line)
                                        cancelRequest(finishedTurn)
                                    }
                                    app.update()
                                }
                            }
                            app.update()
                        }
                    }
                },
                speechLang = app.speechLang,
                cloudAsr = cloud,
                useVoiceContext = true,
                retain =
                    if (keepAudio)
                        { block, count ->
                            writer?.offer(block, count)
                            if (recording == "writing") recordingSamples += count
                        }
                    else null,
            )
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
                writer?.finish()
                ui {
                    if (issue.isNotEmpty()) app.message(issue)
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
        references = emptyList()
        retrievedQuestion = ""
        partial = ""
        searchedAt = 0
        app.update()
    }

    private fun normalized(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()

    private fun showLine(line: JSONObject) {
        lines.add(line)
        if (lines.size > 120) lines.removeAt(0)
    }

    private fun cancelRequest(turnId: Int) {
        requests.remove(turnId)?.token?.cancel()
    }

    private fun requestFor(turnId: Int, text: String): CueRequest {
        val existing = requests[turnId]
        return if (existing != null && normalized(existing.question) == normalized(text)) existing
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

    private fun begin(turnId: Int, text: String): CueRequest {
        cancelRequest(turnId)
        val request = CueRequest(text)
        requests[turnId] = request
        val token = request.token
        val priorTurns = history
        val previous =
            priorTurns.takeLast(8).joinToString("\n") { it.optString("text") }.takeLast(4500)
        val cached = if (retrievedQuestion == text) references else null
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
                val refs = cached ?: recall(text, previousTurn, topic, pin, initial)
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
            } catch (e: Exception) {
                app.main.post {
                    if (requests[turnId] === request) {
                        cancelRequest(turnId)
                        app.message(app.errorCode(e))
                    }
                }
            }
        }
        return request
    }

    private fun deliver(turnId: Int, request: CueRequest) {
        if (!request.approved || request.sentence.isBlank() || phase != "active") return
        requests.remove(turnId)
        val endTime = request.endedAt
        timings.keys().asSequence().toList().forEach { timings.remove(it) }
        timings.put("confirmedMs", request.confirmedAt - endTime)
        timings.put("retrievedMs", request.foundAt - endTime)
        timings.put("sentenceReadyMs", request.readyAt - endTime)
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
            app.lang,
            {
                val at = SystemClock.elapsedRealtime()
                app.main.post {
                    if (playbackId == token && phase == "active") {
                        val elapsed = at - cueEnd
                        timings.put("ttsStartMs", elapsed)
                        delay = elapsed / 1000.0
                        app.update()
                    }
                }
            },
        ) { error ->
            if (error != null)
                app.main.post { if (playbackId == token && phase == "active") app.message(error) }
        }
        app.update()
    }

    fun stop(reason: String = "") {
        if (phase == "idle" || phase == "ending") return
        phase = "ending"
        speech.stop()
        requests.keys.toList().forEach(::cancelRequest)
        capture?.stop()
        if (reason.isNotBlank()) app.message(reason)
        if (capture == null) cleanup() else app.update()
    }

    private fun cleanup() {
        phase = "idle"
        playbackId++
        capture = null
        partial = ""
        lines.removeAll { it.optString("asr") == "unscreened" }
        requests.keys.toList().forEach(::cancelRequest)
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        speech.release()
        transcript.close()
        closing?.invoke()
        closing = null
        app.update()
    }
}
