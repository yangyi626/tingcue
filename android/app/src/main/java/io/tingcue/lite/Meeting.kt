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
    private var generation: Generation? = null
    private var capture: Capture? = null
    private var closing: (() -> Unit)? = null
    private var id = ""
    private var playbackId = 0L
    private var version = 0
    private var turn = 0
    private var question = ""
    private var confirmed = false
    private var spoken = false
    private var prepared = ""
    private var preparedRefs = listOf<Source>()
    private var history = mutableListOf<JSONObject>()
    private var references = listOf<Source>()
    private var retrievedQuestion = ""
    private var sessionRefs = listOf<Source>()
    private var searchFinished = 0L
    private var sentenceReady = 0L
    val timings = org.json.JSONObject()
    private var searchedAt = 0L
    private var queryVersion = 0
    private var endTime = 0L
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

    fun start(onClosed: () -> Unit) {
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
        persistence.execute { app.library.start(topic, lang, session) }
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
                                partial = text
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
                        ui { if (phase == "active") begin(text, false) }
                    }

                    override fun resume() {
                        ui { cancelGeneration() }
                    }

                    override fun final(
                        text: String,
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray?,
                    ) {
                        ui {
                            partial = ""
                            val finishedTurn = turn
                            val canPrompt = !continued && phase == "active"
                            if (canPrompt) {
                                endTime = end
                                timings.put("confirmedMs", SystemClock.elapsedRealtime() - end)
                            }
                            if (canPrompt && text.isNotBlank()) {
                                if (normalized(question) != normalized(text) || generation == null)
                                    begin(text, true)
                                else {
                                    confirmed = true
                                    deliver()
                                }
                            } else cancelGeneration()
                            if (text.isNotBlank() || pcm != null) {
                                val line =
                                    addLine("room", text, pcm) { corrected ->
                                        if (
                                            session == id &&
                                                turn == finishedTurn &&
                                                phase == "active" &&
                                                canPrompt
                                        ) {
                                            timings.put(
                                                "cloudAsrMs",
                                                SystemClock.elapsedRealtime() - end,
                                            )
                                            if (
                                                !spoken && normalized(corrected) != normalized(text)
                                            ) {
                                                begin(corrected, true, excludeCurrent = true)
                                            }
                                        }
                                    }
                                history.add(line)
                                if (history.size > 10) history.removeAt(0)
                            }
                            app.update()
                        }
                    }
                },
                speechLang = app.speechLang,
                cloudAsr = cloud,
            )
        capture = worker
        captureThread.execute {
            var issue = ""
            try {
                worker.run()
            } catch (e: Throwable) {
                issue = if (e is SecurityException) "micDenied" else app.errorCode(e)
            } finally {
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
        cancelGeneration()
        turn++
        timings.keys().asSequence().toList().forEach { timings.remove(it) }
        references = emptyList()
        retrievedQuestion = ""
        partial = ""
        searchedAt = 0
        app.update()
    }

    private fun normalized(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()

    private fun addLine(
        role: String,
        text: String,
        pcm: ByteArray? = null,
        onCorrected: (String) -> Unit = {},
    ): JSONObject {
        val line = obj("role" to role, "text" to text)
        if (pcm != null) line.put("asr", "pending")
        lines.add(line)
        if (lines.size > 120) lines.removeAt(0)
        val session = id
        transcript.append(role, text, pcm) { corrected ->
            if (session == id) {
                line.put("asr", if (corrected == null) "fallback" else "cloud")
                if (corrected != null) {
                    line.put("text", corrected)
                    onCorrected(corrected)
                }
                app.update()
            }
        }
        return line
    }

    private fun cancelGeneration() {
        version++
        generation?.cancel()
        generation = null
        confirmed = false
        spoken = false
        prepared = ""
        question = ""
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

    private fun begin(text: String, final: Boolean, excludeCurrent: Boolean = false) {
        if (generation != null) cancelGeneration()
        question = text
        confirmed = final
        prepared = ""
        spoken = false
        val token = Generation()
        generation = token
        val v = version
        val priorTurns = if (excludeCurrent) history.dropLast(1) else history
        val previous =
            priorTurns.takeLast(8).joinToString("\n") { it.optString("text") }.takeLast(4500)
        val cached = if (retrievedQuestion == text) references else null
        val topic = app.topic
        val pin = app.pinned
        val previousTurn = priorTurns.lastOrNull()?.optString("text").orEmpty()
        val initial = sessionRefs
        val scene = app.scene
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
                        "preferences" to jsonList(app.library.preferences()),
                        "references" to jsonList(refs.map { it.json() }),
                    )
                fun offer(sentence: String) {
                    val readyAt = SystemClock.elapsedRealtime()
                    app.main.post {
                        if (v == version && !token.cancelled && phase == "active") {
                            searchFinished = foundAt
                            sentenceReady = readyAt
                            prepared = sentence
                            preparedRefs = refs
                            deliver()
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
                    if (!token.cancelled && v == version) {
                        generation = null
                        app.message(app.errorCode(e))
                    }
                }
            }
        }
    }

    private fun deliver() {
        if (!confirmed || spoken || prepared.isBlank() || phase != "active") return
        spoken = true
        timings.put("retrievedMs", searchFinished - endTime)
        timings.put("sentenceReadyMs", sentenceReady - endTime)
        timings.put("shownMs", SystemClock.elapsedRealtime() - endTime)
        cue = prepared
        latestRefs = preparedRefs
        delay = null
        addLine("coach", cue)
        // Mic onsets invalidate speculative replies. Only replacement playback or a
        // session boundary invalidates the confirmed cue that is already on screen.
        val token = ++playbackId
        val cueTurn = turn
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
                        if (turn == cueTurn) timings.put("ttsStartMs", elapsed)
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
        cancelGeneration()
        capture?.stop()
        if (reason.isNotBlank()) app.message(reason)
        if (capture == null) cleanup() else app.update()
    }

    private fun cleanup() {
        phase = "idle"
        playbackId++
        capture = null
        partial = ""
        cancelGeneration()
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        speech.release()
        transcript.close()
        closing?.invoke()
        closing = null
        app.update()
    }
}
