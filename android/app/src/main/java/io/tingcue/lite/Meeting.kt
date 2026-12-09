package io.tingcue.lite

import android.content.Context
import android.media.*
import android.os.Build
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class Meeting(private val app: TingCue) {
    private val captureThread = Executors.newSingleThreadExecutor()
    private val persistence = Executors.newSingleThreadExecutor()
    private val liveRequests = Executors.newFixedThreadPool(2)
    private val retrieval = Executors.newSingleThreadExecutor()
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    private var tts: TextToSpeech? = null
    private var voiceReady = false
    private var generation: Generation? = null
    private var capture: Capture? = null
    private var closing: (() -> Unit)? = null
    private var id = ""
    private var version = 0
    private var turn = 0
    private var question = ""
    private var confirmed = false
    private var spoken = false
    private var prepared = ""
    private var preparedRefs = listOf<Source>()
    private var history = mutableListOf<String>()
    private var references = listOf<Source>()
    private var retrievedQuestion = ""
    private var sessionRefs = listOf<Source>()
    private var searchFinished = 0L
    private var sentenceReady = 0L
    val timings = org.json.JSONObject()
    private var searchedAt = 0L
    private var queryVersion = 0
    private var utterance = ""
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

    private fun privateDevice(type: Int) =
        type in
            listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID,
            )

    fun hasHeadset(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            val routed = runCatching { audio.getAudioDevicesForAttributes(attributes) }.getOrNull()
            if (!routed.isNullOrEmpty()) return routed.all { privateDevice(it.type) }
        }
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { privateDevice(it.type) }
    }

    private val devices =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
                if (phase == "active" && removed.any { privateDevice(it.type) }) stop("route")
            }
        }

    fun start(onClosed: () -> Unit) {
        if (phase != "idle") return
        if (!app.keys.configured()) {
            app.message("noKey")
            onClosed()
            return
        }
        phase = "connecting"
        closing = onClosed
        id = UUID.randomUUID().toString()
        val session = id
        val topic = app.topic
        val lang = app.lang
        persistence.execute { app.library.start(topic, lang, session) }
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
        audio.registerAudioDeviceCallback(devices, app.main)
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
        voiceReady = false
        tts =
            TextToSpeech(app) { status ->
                app.main.post {
                    if (session == id && phase != "ending" && phase != "idle") {
                        val language =
                            if (app.lang == "en") Locale.US else Locale.SIMPLIFIED_CHINESE
                        voiceReady =
                            status == TextToSpeech.SUCCESS &&
                                (tts?.setLanguage(language) ?: -2) >= 0
                        tts?.setAudioAttributes(attributes)
                        if (!voiceReady) app.message("ttsMissing")
                    }
                }
            }
        tts?.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(uid: String) {
                    app.main.post {
                        if (uid == utterance && endTime > 0) {
                            val elapsed = SystemClock.elapsedRealtime() - endTime
                            timings.put("ttsStartMs", elapsed)
                            delay = elapsed / 1000.0
                            app.update()
                        }
                    }
                }

                override fun onDone(uid: String) {}

                @Deprecated("Android TTS callback")
                override fun onError(uid: String) {
                    app.main.post { if (uid == utterance) app.message("ttsMissing") }
                }
            }
        )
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
                        ui {
                            if (phase == "active") {
                                cancel()
                                turn++
                                timings.keys().asSequence().toList().forEach { timings.remove(it) }
                                references = emptyList()
                                retrievedQuestion = ""
                                partial = ""
                                searchedAt = 0
                                app.update()
                            }
                        }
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
                                    val previousTurn = history.lastOrNull().orEmpty()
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
                        ui { cancel() }
                    }

                    override fun final(text: String, end: Long, continued: Boolean) {
                        ui {
                            partial = ""
                            if (text.isNotBlank()) {
                                addLine("room", text)
                                if (!continued && phase == "active") {
                                    endTime = end
                                    timings.put("confirmedMs", SystemClock.elapsedRealtime() - end)
                                    if (question != text || generation == null) {
                                        cancel()
                                        begin(text, true)
                                    } else {
                                        confirmed = true
                                        deliver()
                                    }
                                } else cancel()
                                history.add(text)
                                if (history.size > 10) history.removeAt(0)
                            } else cancel()
                            app.update()
                        }
                    }
                },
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

    private fun addLine(role: String, text: String) {
        lines.add(obj("role" to role, "text" to text))
        if (lines.size > 120) lines.removeAt(0)
        val session = id
        persistence.execute { app.library.line(session, role, text) }
    }

    private fun cancel() {
        version++
        generation?.cancel()
        generation = null
        tts?.stop()
        utterance = ""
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

    private fun begin(text: String, final: Boolean) {
        if (generation != null) cancel()
        question = text
        confirmed = final
        prepared = ""
        spoken = false
        val token = Generation()
        generation = token
        val v = version
        val previous = history.takeLast(8).joinToString("\n").takeLast(4500)
        val cached = if (retrievedQuestion == text) references else null
        val topic = app.topic
        val pin = app.pinned
        val previousTurn = history.lastOrNull().orEmpty()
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
        if (!voiceReady) app.message("ttsMissing")
        else if (!hasHeadset()) app.message("headphones")
        else {
            timings.put("ttsSubmitMs", SystemClock.elapsedRealtime() - endTime)
            utterance = "$id-$turn-$version"
            if (tts?.speak(cue, TextToSpeech.QUEUE_FLUSH, null, utterance) != TextToSpeech.SUCCESS)
                app.message("ttsMissing")
        }
        app.update()
    }

    fun stop(reason: String = "") {
        if (phase == "idle" || phase == "ending") return
        phase = "ending"
        cancel()
        capture?.stop()
        if (reason.isNotBlank()) app.message(reason)
        if (capture == null) cleanup() else app.update()
    }

    private fun cleanup() {
        phase = "idle"
        capture = null
        partial = ""
        cancel()
        runCatching { audio.unregisterAudioDeviceCallback(devices) }
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        tts?.shutdown()
        tts = null
        val session = id
        persistence.execute {
            app.library.finish(session)
            app.retryArchive()
        }
        closing?.invoke()
        closing = null
        app.update()
    }
}
