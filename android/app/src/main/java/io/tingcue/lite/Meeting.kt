package io.tingcue.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.*
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

// Two slow requests must not serialize the next question. Keep both stages bounded
// and let idle workers exit between meetings. Archive ordering stays in CloudTranscript.
internal fun liveWorkers(backlog: Int) =
    ThreadPoolExecutor(3, 3, 30L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(backlog)).apply {
        allowCoreThreadTimeOut(true)
    }

// ASR commonly restores Chinese pauses and terminal punctuation. Keep word
// boundaries, signs, decimal points, letter case and all other corrections.
internal fun sameWording(first: String, second: String): Boolean {
    fun key(text: String) = text.trim().trimEnd('。', '？', '！').replace("，", "")
    return key(first) == key(second)
}

// Live replies cannot wait for an unfinished read or an after-meeting agent.
internal fun readyProfile(
    profile: java.util.concurrent.Future<List<String>>?,
    metrics: TurnMetrics?,
): List<String> {
    val available =
        if (profile?.isDone == true)
            runCatching { profile.get(0, TimeUnit.MILLISECONDS) }.getOrNull()
        else null
    metrics?.profile(available?.size)
    return available.orEmpty()
}

// Stop drains captured frames asynchronously. Every announced segment still
// needs its own identity for ordered history and subsequent row corrections.
internal fun nextSpeechTurn(current: Int, phase: String): Int =
    if (phase == "active" || phase == "ending") current + 1 else current

class Meeting(private val app: TingCue, private val agent: Agent = app.agent) {
    private companion object {
        const val staleAfterMs = 6000L
    }

    private val overlapDetector = OverlapDetector(app.assets)
    private val voiceEncoder = VoiceEncoder(app.assets)
    private val voiceFeatures =
        ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(3))
    private val captureThread = Executors.newSingleThreadExecutor()
    private val persistence = Executors.newSingleThreadExecutor()
    private val liveRequests = Executors.newFixedThreadPool(2)
    private val screening = liveWorkers(4)
    private val corrections = liveWorkers(2)
    private lateinit var transcript: CloudTranscript
    private val retrieval = Executors.newSingleThreadExecutor()
    // A slow optional synthesis must not occupy a live ASR, decision or playback worker.
    private val secondQuote =
        ThreadPoolExecutor(
            0,
            1,
            20L,
            TimeUnit.SECONDS,
            java.util.concurrent.SynchronousQueue<Runnable>(),
        )
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    private val speech = DeepSeekSpeech(attributes, agent)
    private val replyAudio = ReplyAudio(app.assets)
    private var sessionVoice: SessionVoice? = null

    private fun resetVoice() {
        sessionVoice?.close()
        sessionVoice = if (phase == "active" || phase == "connecting") SessionVoice() else null
    }

    private var routeReceiver: BroadcastReceiver? = null
    private var preflight: Generation? = null
    internal val previewing
        get() = previewFocus != null

    private var previewId = 0
    private var previewFocus: AudioFocusRequest? = null

    private class CueRequest(val question: String, val epoch: Long, val memory: LiveTurn) {
        val token = Generation()
        var failed = false
        var unsupported = false
        var sessionOnly = false
        var waiting = false
        var retry = false
        var endedAt = 0L
        var confirmedAt = 0L
        var approvedAt = 0L
        var sentence = ""
        var personalInputs = emptyList<InputSource>()
        var method: SkillChoice? = null
        var citation: Citation? = null
        var selfAtApproval: () -> Boolean = { false }
        var prepared = emptyList<PreparedVoice.Line>()
        var refs = emptyList<Source>()
        var foundAt = 0L
        var readyAt = 0L
    }

    // A microphone onset starts a new turn. Completed turns retain their own in-flight work.
    private val requests = mutableMapOf<Int, CueRequest>()
    private var capture: Capture? = null
    private var closing: (() -> Unit)? = null
    private var saving: (() -> Unit)? = null
    internal var visibleTurn = 0
        private set

    internal val meetingId
        get() = id

    private var id = ""
    @Volatile private var playbackId = 0L
    private var recordedTurn = 0

    private fun playbackStage(state: String) {
        val recorded = recordedTurn
        if (recorded <= 0) return
        val session = id
        persistence.execute { runCatching { app.library.tipPlayback(session, recorded, state) } }
        if (state != "QUEUED" && state != "PLAYING") recordedTurn = 0
    }

    private var playbackWindow = PlaybackWindow()
    private var turn = 0
    private var history = mutableListOf<JSONObject>()
    private var sessionRefs = listOf<Source>()
    @Volatile private var sessionScope: Future<MeetingScope>? = null
    private var shadow: Future<DeliveryShadow?>? = null
    @Volatile private var liveSkills: LiveSkills? = null
    private var privateCue = false
    private val methodLines = mutableSetOf<JSONObject>()

    private fun clearMethodCues() {
        if (methodLines.isNotEmpty()) {
            lines.removeAll(methodLines)
            methodLines.clear()
        }
        if (privateCue) {
            cue = ""
            delay = null
            latestRefs = emptyList()
            privateCue = false
        }
    }

    @Volatile private var profile: java.util.concurrent.Future<PersonalContext>? = null
    private var skipProfile = false
    private var roleOverride = ""

    private var liveProject: String? = null
    private var liveSession = 0L
    private var liveIndex: RecallIndex? = null

    private fun closeMemory() {
        liveSession++
        liveIndex = null
        app.library.live.frame.window.stop()
    }

    private fun prepareMemory() {
        closeMemory()
        val live = app.library.live
        val frame = live.frame
        if (!frame.managed || liveProject == null || frame.scope?.projectId != liveProject ||
            app.contextFence.blocked || skipProfile) return
        val revision = liveSession
        val scope = sessionScope ?: return
        val session = id
        val scene = app.scene
        val lang = app.lang
        val pinned = app.pinned
        val role = roleOverride
        retrieval.execute {
            val attached = runCatching {
                scope.get()
                app.library.memory.captured(session)
            }.getOrNull() ?: return@execute
            if (attached != frame.scope?.projectId || !frame.current()) return@execute
            val index = live.prepare(frame, pinned, scene, lang, role) ?: return@execute
            app.main.post {
                if (revision == liveSession && !app.contextFence.blocked &&
                    (phase == "active" || phase == "connecting") &&
                    live.publish(frame, index)) liveIndex = index
            }
        }
    }

    internal fun memoryChanged() {
        if (recordOnly) return
        sourceEpoch++
        sessionRefs = emptyList()
        latestRefs = emptyList()
        cue = ""
        delay = null
        clearMethodCues()
        lines.removeAll { it.optString("role") == "coach" }
        if (phase == "active" || phase == "connecting") {
            interruptPlayback()
            invalidateRequests()
            resetVoice()
            prepareMemory()
        }
        app.update()
    }

    internal fun reloadPreferences() {
        clearMethodCues()
        dropShadow()
        resetVoice()
        if (phase == "idle") return
        val scene = app.scene
        val lang = app.lang
        val topic = app.topic
        val pinned = app.pinned
        val scope = sessionScope ?: return
        val skip = skipProfile
        val role = roleOverride
        prepareMemory()
        profile =
            if (app.contextFence.blocked || app.library.live.managed) null
            else
                retrieval.submit<PersonalContext> {
                    app.library.personalContext(scene, lang, topic, pinned, skip, role, scope.get())
                }
        if (phase == "active") {
            // A forgotten preference must not survive via the previous suggestion
            // or an in-flight fallback. Leave the accepted transcript intact.
            invalidateRequests()
            cue = ""
            latestRefs = emptyList()
            delay = null
            interruptPlayback()
        }
    }

    // stop() cancels callbacks, so the old echo interval must be closed here too.
    private fun interruptPlayback() {
        playbackId++
        speech.stop()
        playbackWindow.finished(SystemClock.elapsedRealtime())
        diagnostics?.interruptSpeech()
        playbackStage("INTERRUPTED")
    }

    @Volatile private var sourceEpoch = 0

    internal fun audioRemoved(meeting: String? = null) {
        if (phase == "idle" && (meeting == null || id == meeting)) {
            recording = "off"
            recordingSamples = 0L
        }
    }

    internal fun sourceCorrected(doc: String, row: Long, text: String) {
        invalidateSource(doc)
        if (phase != "idle" || doc != id) return
        transcript.refreshLine(lines, row, text)
        history.clear()
        cue = ""
        delay = null
        latestRefs = emptyList()
    }

    internal fun sourceRemoved(doc: String) {
        invalidateSource(doc)
        if (phase != "idle" || doc != id) return
        audioRemoved(doc)
        id = ""
        visibleTurn = 0
        delay = null
        timings = JSONObject()
        cue = ""
        latestRefs = emptyList()
        sessionRefs = emptyList()
        history.clear()
        clearLines()
        clearDiagnostics()
    }

    internal fun invalidateSource(id: String) {
        dropShadow()
        resetVoice()
        app.preparedVoice.clear()
        diagnostics?.let { if (it.quoteStatus != null) it.quoteStatus = ConnectionWarmup.CANCELLED }
        sourceEpoch++
        sessionRefs = sessionRefs.filterNot { it.id == id }
        if (privateCue || latestRefs.any { it.id == id }) {
            latestRefs = emptyList()
            cue = ""
            if (phase == "active") interruptPlayback()
        }
        clearMethodCues()
        invalidateRequests()
    }

    private fun invalidateRequests() {
        // No in-flight generation may publish a stale quote after an edit.
        requests.keys.toList().forEach { turnId ->
            diagnostics?.get(turnId)?.interrupt("REPLACED")
            cancelRequest(turnId)
        }
    }

    var timings = JSONObject()
        private set

    private var diagnostics: TurnDiagnostics? = null
    private var endReason = ""
    private var reportDeadline = Long.MAX_VALUE
    private val diagnosticSweep = Runnable { pruneDiagnostics() }

    // Use the session write queue so an immediate preview or clear cannot race the final snapshot.
    internal fun runDiagnosticJob(block: () -> Unit) = persistence.execute { block() }

    internal fun pruneDiagnostics() {
        app.main.removeCallbacks(diagnosticSweep)
        expireDiagnostics()
        runDiagnosticJob {
            val delay = runCatching { app.diagnosticsArchive.prune() }.getOrNull()
            if (delay != null) app.main.postDelayed(diagnosticSweep, delay.coerceAtLeast(1L))
        }
    }

    private fun expireDiagnostics() {
        if (phase == "idle" && SystemClock.elapsedRealtime() >= reportDeadline) clearDiagnostics()
    }

    private fun archiveDiagnostics() {
        val log = diagnostics ?: return
        val ended = System.currentTimeMillis()
        reportDeadline = SystemClock.elapsedRealtime() + DiagnosticArchive.retention
        val meeting = id
        val entry =
            runCatching {
                    val version =
                        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "0.0"
                    DiagnosticArchive.Entry.capture(
                        log,
                        recording,
                        recordingSamples,
                        version,
                        ended,
                    )
                }
                .getOrNull() ?: return
        runDiagnosticJob {
            runCatching { app.diagnosticsArchive.save(meeting, entry) }
                .onFailure { app.message("operationFailed") }
            app.main.post { pruneDiagnostics() }
        }
    }

    internal fun listeningStatus() = capture?.health?.state(SystemClock.elapsedRealtime())

    internal fun turnStatus() = diagnostics?.latest()

    internal fun turnNotice() = diagnostics?.notice().orEmpty()

    internal fun dismissTurnNotice() {
        diagnostics?.dismissNotice()
    }

    internal fun cueIssue() = if (cue.isBlank()) null else diagnostics?.get(visibleTurn)?.voiceIssue

    internal fun cueStatus() = if (cue.isBlank()) null else diagnostics?.get(visibleTurn)?.result()

    internal fun diagnosticsReport(): JSONObject? {
        expireDiagnostics()
        return diagnostics?.report(recording, recordingSamples)
    }

    internal fun clearPersonalCache() {
        check(phase == "idle")
        clearMethodCues()
        resetVoice()
        cue = ""
        history.clear()
        lines.removeAll { it.optString("role") == "coach" }
        latestRefs = emptyList()
        sessionRefs = emptyList()
        roleOverride = ""
        profile = null
        clearDiagnostics()
    }

    internal fun clearDiagnostics() {
        check(phase == "idle")
        diagnostics = null
        reportDeadline = Long.MAX_VALUE
    }

    private var focus: AudioFocusRequest? = null
    @Volatile
    var phase = "idle"
        private set

    var cue = ""
        private set

    var delay: Double? = null
        private set

    private var latestCitation: Citation? = null
    var latestRefs = listOf<Source>()
        private set(value) {
            latestCitation = null
            field = value
        }

    internal fun visibleRefs() =
        jsonList(latestRefs.map { latestCitation?.marker(it) ?: it.json() })

    val lines = mutableListOf<org.json.JSONObject>()
    internal var historyTrimmed = false
        private set

    private fun clearLines() {
        privateCue = false
        methodLines.clear()
        lines.clear()
        historyTrimmed = false
    }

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

    internal val quoteRequested
        get() = diagnostics?.quoteRequested ?: 0

    internal val quoteReady
        get() = diagnostics?.quoteReady ?: 0

    internal val quoteStatus
        get() = diagnostics?.quoteStatus?.name

    private fun warmQuote(
        log: TurnDiagnostics,
        pin: String,
        language: String,
        consent: List<String>,
    ) {
        if (pin.isBlank() || consent.isEmpty()) return
        val ticket = app.preparedVoice.reserveQuote() ?: return
        log.quoteStatus = ConnectionWarmup.IDLE
        log.quoteRequested = consent.size
        app.io.execute {
            val start = SystemClock.elapsedRealtime()
            val count =
                runCatching {
                        val quote = app.library.pinnedQuotes(pin, language)
                        app.preparedVoice.warmQuotes(
                            ticket,
                            consent,
                            quote,
                            parallel = secondQuote,
                            progress = { started, ready ->
                                val since = SystemClock.elapsedRealtime() - start
                                app.main.post {
                                    if (
                                        log === diagnostics &&
                                            phase == "active" &&
                                            log.quoteStatus == ConnectionWarmup.IDLE
                                    ) {
                                        log.quoteProgress(started, ready, since)
                                        app.update()
                                    }
                                }
                            },
                            render = agent::renderVoice,
                        )
                    }
                    .getOrDefault(0)
            val elapsed = SystemClock.elapsedRealtime() - start
            app.main.post {
                if (
                    log === diagnostics &&
                        phase == "active" &&
                        log.quoteStatus == ConnectionWarmup.IDLE
                ) {
                    log.quoteReady = count
                    log.quoteStatus =
                        if (count > 0) ConnectionWarmup.READY else ConnectionWarmup.FAILED
                    log.quoteMs = elapsed
                    app.update()
                }
            }
        }
    }

    private fun openRecording(session: String, worker: Capture): RecordingWriter {
        val bean = usingBean
        val quality = RecordingQuality()
        app.library.beginRecording(session, bean)
        return RecordingWriter(
            app.library.audioDir(session),
            { part -> app.library.segment(session, part) },
            { status, saved ->
                val stored =
                    try {
                        val report = runCatching {
                            quality.report().also {
                                if (bean) it.put("link", app.beanMonitor.report())
                            }.takeIf { it.getLong("samples") == saved }
                        }.getOrNull()
                        app.library.finishRecording(session, status, worker.health.bookmarks(saved), report)
                        status
                    } catch (_: Exception) {
                        "interrupted"
                    }
                app.main.post {
                    if (session == id) {
                        recording = stored
                        recordingSamples = saved
                        if (stored == "interrupted") app.message("recordingInterrupted")
                        app.update()
                    }
                }
            },
            quality,
        )
    }

    var recordOnly = false
        private set

    var usingBean = false
        private set

    // Local recording never constructs a transcript, reads a profile, or schedules an agent job.
    private fun startLocal(repair: Boolean, onSaving: () -> Unit, onClosed: () -> Unit) {
        if (app.owner.busy) {
            app.message("busy")
            onClosed()
            return
        }
        stopPreview()
        clearDiagnostics()
        app.preparedVoice.clear()
        clearLines()
        latestRefs = emptyList()
        cue = ""
        delay = null
        visibleTurn = 0
        endReason = ""
        val session = UUID.randomUUID().toString()
        id = session
        recordOnly = true
        phase = "connecting"
        recording = "writing"
        recordingSamples = 0
        val language = app.settings.getString("ui", "zh") ?: "zh"
        val title = if (language == "en") "Voice recording" else "纯录音"
        var writer: RecordingWriter? = null
        var interrupted = false
        val worker =
            Capture(
                app,
                object : CaptureEvents {
                    override fun ready() {
                        app.main.post {
                            if (id == session && phase == "connecting") {
                                phase = "active"
                                app.update()
                            }
                        }
                    }

                    override fun inputSummary(total: Long, zeroSamples: Long) {
                        if (total == zeroSamples) interrupted = true
                    }

                    override fun inputReopened(
                        reason: InputRecovery,
                        samplesRead: Long,
                        silentSamples: Long,
                    ) {
                        if (usingBean) app.message("beanGap")
                        interrupted = true
                        persistence.execute {
                            runCatching {
                                app.library.recordingGap(
                                    session,
                                    (samplesRead - silentSamples).coerceAtLeast(0),
                                    reason,
                                )
                            }
                        }
                    }

                    override fun onset() = error("unexpected decoder")

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) = error("unexpected decoder")
                },
                retain = { block, count ->
                    check(writer?.offer(block, count) == true) { "recordingFailed" }
                    recordingSamples += count
                },
            )
        capture = worker
        captureThread.execute {
            var issue = ""
            try {
                app.library.startSession(title, language, session, "", "recording", null)
                writer = openRecording(session, worker)
                if (repair) {
                    check(usingBean && app.settings.getBoolean("beanReconnect", true)) { "beanMode" }
                    val index = checkNotNull(writer).beginBeanArchive()
                    worker.runRetainedBean(recordOnly = true, consent = repair, index = index)
                    val link = app.beanMonitor.report()
                    if (index.failed || link.optBoolean("unknownTail") ||
                        link.optInt("remaining") > 0 || link.optInt("pending") > 0
                    ) interrupted = true
                } else worker.run(recordOnly = true, bean = usingBean)
            } catch (e: Throwable) {
                issue = if (e is SecurityException) "micDenied" else app.errorCode(e)
            } finally {
                app.main.post {
                    phase = "ending"
                    onSaving()
                    app.update()
                }
                runCatching {
                        writer?.finish(interrupted || issue.isNotEmpty() || endReason.isNotEmpty())
                    }
                    .onFailure { issue = "recordingFailed" }
                persistence.execute {
                    runCatching { app.library.archived(session) }
                        .onFailure { issue = "recordingFailed" }
                    app.main.post {
                        capture = null
                        if (recording == "writing") recording = "interrupted"
                        phase = "idle"
                        recordOnly = false
                        app.documentRevision++
                        if (issue.isNotEmpty()) app.notice = issue
                        else if (recording == "ready") app.notice = "localSaved"
                        onClosed()
                        if (recordingSamples > 0L)
                            app.reviews.finished(session, recording == "ready" && issue.isEmpty())
                        app.update()
                    }
                }
            }
        }
        app.update()
    }

    fun start(
        keepAudio: Boolean = false,
        quoteTickets: List<String> = emptyList(),
        denoise: Boolean = false,
        skipPersonal: Boolean = false,
        temporaryRole: String = "",
        localOnly: Boolean = false,
        bean: Boolean = false,
        repair: Boolean = false,
        onSaving: () -> Unit = {},
        onClosed: () -> Unit,
    ) {
        if (phase != "idle") return
        usingBean = bean
        if (localOnly) return startLocal(repair, onSaving, onClosed)
        if (!app.keys.configured()) {
            app.message("noKey")
            onClosed()
            return
        }
        if (app.owner.busy) {
            app.message("busy")
            onClosed()
            return
        }
        app.owner.clearMetrics()
        stopPreview()
        app.preparedVoice.startSession(skipPersonal)
        phase = "connecting"
        skipProfile = skipPersonal
        roleOverride = temporaryRole
        closing = onClosed
        saving = onSaving
        visibleTurn = 0
        id = UUID.randomUUID().toString()
        val session = id
        val topic = app.topic
        val lang = app.lang
        recording = if (keepAudio) "writing" else "off"
        recordingSamples = 0
        val pinAtStart = app.pinned
        val sceneAtStart = app.scene
        liveProject = app.library.live.frame.scope?.projectId
        val epoch = app.contextFence.version
        val consent = app.styleConsent.takeIf { app.styleOptIn && !app.contextFence.blocked }
        val initialized =
            persistence.submit<MeetingScope> {
                synchronized(app.library) {
                    val validConsent =
                        consent?.takeIf {
                            app.styleOptIn &&
                                app.styleConsent == it &&
                                app.contextFence.current(epoch) &&
                                !app.contextFence.blocked
                        }
                    app.library.startSession(
                        topic,
                        lang,
                        session,
                        pinAtStart,
                        sceneAtStart,
                        validConsent,
                        nativeStudy = true,
                        learningRole = temporaryRole.takeIf {
                            app.learningPort != null && !skipPersonal && app.contextFence.current(epoch) &&
                                !app.contextFence.blocked
                        },
                    )
                }
            }
        sessionScope = initialized
        reloadPreferences()
        privateCue = false
        if (app.learningPort != null && !skipPersonal && pinAtStart.isNotBlank()) {
            val version = app.library.experienceEpoch.get()
            val methods = LiveSkills()
            liveSkills = methods
            methods.prepare(app.io) {
                app.library.liveSkills(initialized.get(), sceneAtStart, lang, temporaryRole, version) {
                    app.contextFence.current(epoch) && !app.contextFence.blocked && !app.erasing
                }
            }
        }
        // The earlier delivery lab remains observation-only.
        if (app.deliveryLab && !skipPersonal && consent != null) {
            shadow = app.io.submit<DeliveryShadow?> {
                val scope = initialized.get()
                val requested = DeliveryScope(scope.project, sceneAtStart, lang)
                DeliveryShadow.prepare(app.library, requested) {
                    sessionScope === initialized &&
                        app.contextFence.current(epoch) && !app.contextFence.blocked
                }
            }
        }
        val voices = VoiceContext()
        val log = TurnDiagnostics(true, keepAudio)
        val floor =
            LiveFloor(
                log,
                retireBefore = { number ->
                    requests.keys
                        .filter { it < number }
                        .forEach { old ->
                            log[old]?.interrupt("REPLACED")
                            cancelRequest(old)
                        }
                },
                stopPlayer = {
                    interruptPlayback()
                    app.update()
                },
            )
        var lastSegment: AdjacentSpeech? = null
        log.deepSeekVoice = true
        diagnostics = log
        reportDeadline = Long.MAX_VALUE
        endReason = ""
        timings = JSONObject()
        transcript =
            CloudTranscript(
                app.library,
                session,
                persistence,
                corrections,
                Executor { action -> app.main.post(action) },
                agent::transcribe,
                {
                    // Stats are committed before the optional cloud summary. The UI may
                    // already have observed idle while the last transcript was draining.
                    app.main.post { app.usageChanged() }
                    app.retryArchive()
                },
                screening,
            )
        turn = 0
        playbackWindow = PlaybackWindow()
        sessionRefs = emptyList()
        val sourceAtStart = sourceEpoch
        if (!app.library.live.managed && (topic.isNotBlank() || pinAtStart.isNotBlank())) {
            retrieval.execute {
                val scope = runCatching { initialized.get() }.getOrNull() ?: return@execute
                val remembered = app.library.search(topic, topic, pinAtStart, meetingScope = scope)
                app.main.post {
                    if (session == id && sourceEpoch == sourceAtStart) sessionRefs = remembered
                }
            }
        }
        history.clear()
        clearLines()
        latestRefs = emptyList()
        cue = ""
        delay = null
        focus =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(
                    { change ->
                        if (change < 0 && session == id && phase != "idle") stop("focusLost")
                    },
                    app.main,
                )
                .build()
        if (audio.requestAudioFocus(focus!!) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            stop("focusLost")
            return
        }
        // Android can switch to the loudspeaker while the next packet is still
        // downloading. Cancel queued and playing answers without stopping capture.
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY &&
                        id == session && phase == "active") {
                        closeMemory()
                        floor.routeLost(turn)
                        app.message("routeLost")
                    }
                }
            }
        runCatching {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (android.os.Build.VERSION.SDK_INT >= 33)
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(receiver, filter)
            routeReceiver = receiver
        }
        runCatching {
            voiceFeatures.execute {
                overlapDetector.warm()
                runCatching { voiceEncoder.warm() }
            }
        }
        fun ui(action: () -> Unit) =
            app.main.post { if (id == session && phase != "idle") action() }
        var writer: RecordingWriter? = null
        var interrupted = false
        val cleaner = if (denoise) SpeechCleaner(app.assets) else null
        val early = EarlyTranscript(corrections, agent::transcribe)
        val worker =
            Capture(
                app,
                object : CaptureEvents {
                    override fun checkpoint(total: Long) {
                        persistence.execute {
                            runCatching { app.library.checkpoint(session, total) }
                                .onFailure { app.message("usageFailed") }
                        }
                    }

                    override fun inputSummary(total: Long, zeroSamples: Long) {
                        checkpoint(total)
                        if (total == zeroSamples) interrupted = true
                        ui { log.inputSummary(total, zeroSamples) }
                    }

                    override fun inputReopened(
                        reason: InputRecovery,
                        samplesRead: Long,
                        silentSamples: Long,
                    ) {
                        interrupted = true
                        if (keepAudio && writer != null)
                            persistence.execute {
                                runCatching {
                                    app.library.recordingGap(
                                        session,
                                        (samplesRead - silentSamples).coerceAtLeast(0L),
                                        reason,
                                    )
                                }
                            }
                        ui {
                            log.restart(reason, samplesRead, silentSamples)
                            transcript.inputReopened(reason, samplesRead, silentSamples)
                            app.message(if (bean) "beanGap" else "micRecovered")
                        }
                    }

                    override fun signalAfterReopen(sample: Long, waitMs: Long) {
                        ui { log.signalAfterReopen(sample, waitMs) }
                    }

                    override fun decoderGap(start: Long, count: Long) {
                        interrupted = true
                        persistence.execute {
                            runCatching { app.library.markStudyInterrupted(session) }
                                .onFailure { app.message("usageFailed") }
                        }
                        ui {
                            log.decoderGap(start, count)
                            app.message("decoderGap")
                        }
                    }

                    override fun ready() {
                        ui {
                            if (phase == "connecting") {
                                phase = "active"
                                if (
                                    sourceAtStart == sourceEpoch &&
                                        pinAtStart == app.pinned &&
                                        lang == app.lang
                                )
                                    warmQuote(log, pinAtStart, lang, quoteTickets)
                                val token = Generation()
                                preflight = token
                                app.io.execute {
                                    val start = SystemClock.elapsedRealtime()
                                    val status = agent.warmConnection(token)
                                    val elapsed = SystemClock.elapsedRealtime() - start
                                    app.main.post {
                                        if (preflight === token) {
                                            preflight = null
                                            log.connectionWarmup = status
                                            log.warmupMs = elapsed
                                        }
                                    }
                                }
                                app.update()
                            }
                        }
                    }

                    override fun onset() {
                        ui {
                            transcript.nextSpeech()
                            onSpeechOnset()
                        }
                    }

                    override fun sustainedSpeech() {
                        ui { if (phase == "active") floor.speaking(turn) }
                    }

                    override fun fragment(end: Long, pcm: ByteArray, range: LongRange) =
                        handleSegment(end, true, pcm, range, true)

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) = handleSegment(end, continued, pcm, range, false)

                    private fun handleSegment(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                        cut: Boolean,
                    ) {
                        val ticket = early.take(continued)
                        val cleaned = cleaner?.finish(pcm)
                        val edge = if (continued) null else shortTailEdge(range.first, pcm)
                        val abrupt = !continued && abruptAudioTail(pcm)
                        val interruptedSpeech = DigitalBreaks.damaged(pcm)
                        ui {
                            val finishedTurn = turn
                            val playbackText = playbackWindow.overlapping(end - pcm.size / 32, end)
                            // A reopened input can begin mid-word. A screened fragment
                            // remains visible but cannot authorize a reply, update the
                            // speaker bank, seed a future prompt or become an archived fact.
                            val clipped =
                                cut ||
                                    abrupt ||
                                    interruptedSpeech ||
                                    log.crossesInputGap(range, pcm)
                            val previousSegment = lastSegment.takeUnless { clipped }
                            val segment = AdjacentSpeech(end)
                            lastSegment = segment.takeUnless { clipped }
                            val beginMs = end - (range.last - range.first + 1) / 16
                            val canPrompt = !clipped && !continued && phase == "active"
                            val confirmedAt = SystemClock.elapsedRealtime()
                            val trace =
                                log.capture(
                                    finishedTurn,
                                    (range.last - range.first + 1).coerceAtLeast(0),
                                    0,
                                    continued,
                                    confirmedAt - end,
                                    range.first,
                                    end,
                                )
                            if (interruptedSpeech)
                                trace.metrics.mark(TurnStep.DIGITAL_BREAKS, confirmedAt)
                            if (abrupt) trace.metrics.mark(TurnStep.ABRUPT_TAIL, confirmedAt)
                            trace.transcribing()
                            val recent =
                                history
                                    .takeLast(4)
                                    .joinToString("\n") { it.optString("text") }
                                    .takeLast(1800)
                            // Compute speaker features while DeepSeek transcribes the clip.
                            // Keep both jobs off capture, ASR and the main thread. A late
                            // result must never delay a turn or train the speaker bank.
                            val ownerTicket = app.owner.matcher.ticket()
                            val probe = ownerTicket?.let { OwnerProbe() }
                            val checkOverlap = !clipped && pcm.size >= 2 * recordingRate
                            val overlap =
                                if (!checkOverlap) null
                                else
                                    runCatching {
                                            voiceFeatures.submit<OverlapEvidence?> {
                                                runCatching { overlapDetector.inspect(pcm) }
                                                    .getOrNull()
                                            }
                                        }
                                        .getOrNull()
                            val embedding =
                                if (clipped) null
                                else
                                    try {
                                        voiceFeatures.submit<FloatArray?> {
                                            if (
                                                checkOverlap &&
                                                    overlap
                                                        ?.get(0, TimeUnit.MILLISECONDS)
                                                        ?.detected != false
                                            )
                                                null
                                            else if (probe != null)
                                                probe.encode { voiceEncoder.encode(pcm) }
                                            else voiceEncoder.encode(pcm)
                                        }
                                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                                        null
                                    }
                            // Snapshot on the main thread. A later correction or profile change
                            // invalidates the combined answer, never the accepted transcript.
                            val memory = LiveTurn(app.library.live.frame, end, liveIndex)
                            val contextAtEnd = CueContext(memory)
                            var joint: CueRequest? = null
                            fun combine(text: String) =
                                canPrompt &&
                                    phase == "active" &&
                                    BudgetCheck.unknown !in text &&
                                    !ReplyReview.hasVeto(text)

                            var clearSpeaker = false
                            var attributed = Identity.UNKNOWN
                            var mixed = false
                            var sessionOnly = false
                            fun screen(candidate: String): Pair<FloatArray?, TurnAction> {
                                // No voice can match an empty bank. Let the first
                                // embedding run concurrently with the network request.
                                val compare = clearSpeaker && voices.hasReference()
                                val vector =
                                    if (compare)
                                        runCatching { embedding?.get(0, TimeUnit.MILLISECONDS) }
                                            .getOrNull()
                                    else null
                                val context =
                                    obj(
                                        "utterance" to candidate,
                                        "scene" to app.scene,
                                        "topic" to topic,
                                        "previous" to recent,
                                        "voiceHint" to voices.hint(vector),
                                    )
                                val leadIn = previousSegment?.before(beginMs).orEmpty()
                                TurnRouting.attach(context, leadIn)
                                val live =
                                    if (combine(candidate) && contextAtEnd.authorized()) {
                                        trace.metrics.queueCue()
                                        val data = contextAtEnd.lookup(candidate, trace.metrics)
                                        data.input.put("voiceHint", voices.hint(vector))
                                        TurnRouting.attach(data.input, leadIn)
                                        val offered =
                                            app.preparedVoice.candidates(
                                                data.input,
                                                data.refs,
                                                trace.metrics,
                                                language = lang,
                                            )
                                        if (
                                            !mixed && offered.isEmpty() && contextAtEnd.authorized()
                                        )
                                            replyAudio.suggest(data.input, lang, trace.metrics)
                                        val method = contextAtEnd.methods?.choose(
                                            data.input,
                                            trace.metrics,
                                            !mixed && !continued && !clipped && !sessionOnly &&
                                                playbackText.isEmpty() && offered.isEmpty() &&
                                                contextAtEnd.authorized(),
                                            (1850L - (SystemClock.elapsedRealtime() - end)) * 1_000_000L,
                                        )
                                        val result =
                                            app.contextFence.decide(
                                                contextAtEnd.consent,
                                                agent,
                                                data.input,
                                                lang,
                                                trace.metrics,
                                                offered,
                                                method,
                                                memory,
                                            )
                                        if (!contextAtEnd.authorized())
                                            return vector to TurnAction.PARTIAL
                                        if (result?.action == TurnAction.REPLY) {
                                            val checked =
                                                CueEvidence.review(
                                                    result.sentence,
                                                    data.input,
                                                    lang,
                                                    trace.metrics,
                                                    checkOnly = mixed || method != null,
                                                )
                                            if (checked != null) {
                                                method?.checked(checked)
                                                joint =
                                                    CueRequest(candidate, contextAtEnd.consent, memory)
                                                        .apply {
                                                            sentence = checked
                                                            this.method = method
                                                            citation =
                                                                Citation.select(
                                                                    data.input,
                                                                    data.refs,
                                                                    result.sentence,
                                                                    checked,
                                                                    lang,
                                                                    result.referenceIndex,
                                                                    result.preparedLine,
                                                                )
                                                            prepared = offered
                                                            foundAt = data.foundAt
                                                            refs = data.refs
                                                            personalInputs = data.sources
                                                            readyAt = SystemClock.elapsedRealtime()
                                                            trace.metrics.mark(
                                                                TurnStep.SENTENCE,
                                                                readyAt,
                                                            )
                                                        }
                                            } else {
                                                trace.metrics.mark(TurnStep.UNSUPPORTED)
                                                // Never create a second model request for a rejected method.
                                                if (method != null) return vector to TurnAction.NOTE
                                            }
                                        }
                                        result
                                    } else null
                                // Earlier screening may have completed during this call.
                                if (leadIn.isEmpty())
                                    TurnRouting.attach(
                                        context,
                                        previousSegment?.before(beginMs).orEmpty(),
                                    )
                                val action =
                                    TurnRouting.decide(
                                        agent,
                                        context,
                                        lang,
                                        trace.metrics,
                                        live,
                                        canPrompt && phase == "active",
                                        clipped || ReplyReview.lostTail(candidate, pcm),
                                    ) {
                                        ui { trace.review() }
                                    }
                                val observed =
                                    when {
                                        vector != null -> vector
                                        probe != null -> probe.sample(embedding)
                                        else ->
                                            runCatching { embedding?.get(0, TimeUnit.MILLISECONDS) }
                                                .getOrNull()
                                    }
                                return observed to action
                            }
                            transcript.appendRoom(
                                "",
                                pcm,
                                if (keepAudio) range else null,
                                classify@{ candidate ->
                                    if (PlaybackWindow.isEcho(candidate, playbackText))
                                        return@classify TurnAction.DROP
                                    ui {
                                        trace.transcribed()
                                        if (
                                            canPrompt &&
                                                contextAtEnd.authorized() &&
                                                phase == "active" &&
                                                floor.permits(finishedTurn) &&
                                                SystemClock.elapsedRealtime() - end <
                                                    staleAfterMs &&
                                                !combine(candidate) &&
                                                !ReplyReview.hasVeto(candidate)
                                        )
                                            requestFor(finishedTurn, candidate, memory).endedAt = end
                                        app.update()
                                    }
                                    val (vector, decision) = screen(candidate)
                                    val label =
                                        if (probe != null) {
                                            val eligible =
                                                clearSpeaker &&
                                                    decision != TurnAction.PARTIAL &&
                                                    decision != TurnAction.DROP &&
                                                    decision != TurnAction.BACKGROUND
                                            probe
                                                .check(
                                                    app.owner.matcher,
                                                    ownerTicket,
                                                    vector,
                                                    eligible,
                                                    trace.metrics,
                                                )
                                                .also { app.owner.observe(ownerTicket, it) }
                                        } else Identity.UNKNOWN
                                    attributed = if (OwnerPolicy.live) label else Identity.UNKNOWN
                                    val finalAction = ownerDecision(decision, attributed)
                                    segment.resolve(candidate, finalAction)
                                    if (clearSpeaker) voices.observe(vector, finalAction)
                                    finalAction
                                },
                                { error ->
                                    if (session == id) {
                                        if (error == "cloudAsrFailed") trace.transcriptionFailed()
                                        else trace.screenFailed(error == "filterTimeout")
                                        app.update()
                                    }
                                },
                                liveTurn = finishedTurn,
                                speakerClear = { clearSpeaker },
                                speaker = {
                                    if (ownerTicket == app.owner.matcher.ticket()) attributed
                                    else Identity.UNKNOWN
                                },
                                tailEdge = edge,
                                recent = recent,
                                onTailLoss = {
                                    if (id == session) {
                                        segment.resolve("", TurnAction.PARTIAL)
                                        if (lastSegment === segment) lastSegment = null
                                        history.removeAll { it.optInt("turn") == finishedTurn }
                                        lines
                                            .firstOrNull {
                                                it.optInt("turn") == finishedTurn &&
                                                    it.optString("role") == "room"
                                            }
                                            ?.put("asr", "partial")
                                        cancelRequest(finishedTurn)
                                        trace.withholdTail()
                                        app.update()
                                    }
                                },
                                cleaned = cleaned,
                                isolate = { text ->
                                    val evidence =
                                        if (overlap?.isDone == true)
                                            runCatching { overlap.get(0, TimeUnit.MILLISECONDS) }
                                                .getOrNull()
                                        else null
                                    if (checkOverlap) trace.metrics.overlap(evidence)
                                    val simultaneous = evidence?.detected == true
                                    MixedSpeech.withoutPlayback(text, playbackText) { room ->
                                            MixedSpeech.screen(
                                                room,
                                                topic,
                                                recent,
                                                app.scene,
                                                lang,
                                                agent,
                                                trace.metrics,
                                                simultaneous,
                                            )
                                        }
                                        .copy(sessionOnly = evidence?.sessionOnly == true)
                                        .also {
                                            mixed = it.mixed || simultaneous
                                            sessionOnly = it.sessionOnly
                                            clearSpeaker =
                                                evidence?.canIdentify == true &&
                                                    !mixed && !continued && !clipped &&
                                                    !sessionOnly && playbackText.isEmpty()
                                        }
                                },
                                early = ticket,
                                metrics = trace.metrics,
                            ) { accepted, cloudFinal, action ->
                                if (session != id) return@appendRoom
                                if (accepted.contains(BudgetCheck.unknown)) trace.amountUncertain()
                                trace.screened(
                                    action,
                                    accepted.length,
                                    cloudFinal,
                                    true,
                                    SystemClock.elapsedRealtime() - end,
                                )
                                if (
                                    action == TurnAction.REPLY ||
                                        action == TurnAction.NOTE ||
                                        action == TurnAction.PARTIAL
                                ) {
                                    floor.screened(finishedTurn, action)
                                    val line =
                                        obj(
                                            "text" to accepted,
                                            "role" to "room",
                                            "asr" to
                                                when {
                                                    action == TurnAction.PARTIAL -> "partial"
                                                    sessionOnly -> "overlap"
                                                    else -> "cloud"
                                                },
                                            "turn" to finishedTurn,
                                        )
                                    insertByTurn(lines, line, 120)
                                    if (
                                        action == TurnAction.REPLY &&
                                            canPrompt &&
                                            contextAtEnd.authorized() &&
                                            phase == "active"
                                    ) {
                                        if (!floor.permits(finishedTurn)) {
                                            trace.interrupt("REPLACED")
                                            cancelRequest(finishedTurn)
                                        } else if (
                                            SystemClock.elapsedRealtime() - end >= staleAfterMs
                                        ) {
                                            trace.interrupt("EXPIRED")
                                            cancelRequest(finishedTurn)
                                        } else {
                                            val request =
                                                joint
                                                    ?.takeIf {
                                                        contextAtEnd.current() &&
                                                            it.question == accepted
                                                    }
                                                    ?.also { requests[finishedTurn] = it }
                                                    ?: requestFor(finishedTurn, accepted, memory)
                                            request.selfAtApproval = {
                                                OwnerPolicy.live &&
                                                    app.owner.matcher.identify(
                                                        ownerTicket,
                                                        runCatching {
                                                                embedding?.get(
                                                                    0,
                                                                    TimeUnit.MILLISECONDS,
                                                                )
                                                            }
                                                            .getOrNull(),
                                                        clearSpeaker,
                                                    ) == Identity.SELF
                                            }
                                            request.endedAt = end
                                            request.sessionOnly = sessionOnly
                                            request.confirmedAt = confirmedAt
                                            request.approvedAt = SystemClock.elapsedRealtime()
                                            trace.metrics.mark(
                                                TurnStep.APPROVED,
                                                request.approvedAt,
                                            )
                                            deliver(finishedTurn, request)
                                        }
                                    } else {
                                        if (
                                            action == TurnAction.REPLY && !contextAtEnd.authorized()
                                        )
                                            trace.interrupt("REPLACED")
                                        cancelRequest(finishedTurn)
                                    }
                                    if (action != TurnAction.PARTIAL)
                                        insertByTurn(history, line, 10)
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
        worker.cleaner = cleaner
        worker.earlyTranscript = early
        worker.isPlaying = speech::isPlaying
        log.health = worker.health
        capture = worker
        captureThread.execute {
            var issue = ""
            try {
                initialized.get()
                if (keepAudio)
                    try {
                        writer = openRecording(session, worker)
                    } catch (_: Exception) {
                        ui {
                            recording = "interrupted"
                            app.message("recordingInterrupted")
                        }
                    }
                worker.run(bean = bean)
            } catch (e: Throwable) {
                issue = if (e is SecurityException) "micDenied" else app.errorCode(e)
            } finally {
                writer?.finish(interrupted || issue.isNotEmpty())
                ui {
                    if (issue.isNotEmpty()) {
                        endReason = issue
                        app.message(issue)
                    }
                    cleanup(interrupted)
                }
            }
        }
        app.update()
    }

    internal fun onSpeechOnset() {
        val previous = turn
        turn = nextSpeechTurn(previous, phase)
        if (phase != "active") return
        if (requests[previous]?.endedAt == 0L) cancelRequest(previous)
        app.update()
    }

    private fun insertByTurn(target: MutableList<JSONObject>, line: JSONObject, limit: Int) {
        val turnId = line.getInt("turn")
        val pos = target.indexOfLast { it.getInt("turn") <= turnId } + 1
        target.add(pos, line)
        if (target.size > limit) {
            val removed = target.removeAt(0)
            if (target === lines) {
                historyTrimmed = true
                methodLines.remove(removed)
            }
        }
    }

    private fun cancelRequest(turnId: Int) {
        val request = requests.remove(turnId) ?: return
        request.token.cancel()
    }

    private fun requestFor(turnId: Int, text: String, memory: LiveTurn): CueRequest {
        val existing = requests[turnId]
        return if (existing?.memory === memory && sameWording(existing.question, text)) existing
        else begin(turnId, text, memory)
    }

    private fun recall(
        text: String,
        previous: String,
        topic: String,
        pin: String,
        initial: List<Source>,
        scope: MeetingScope,
    ): List<Source> {
        val hits = app.library.search(text, topic, pin, meetingScope = scope)
        if (hits.isNotEmpty()) return hits
        if (previous.isNotBlank()) {
            val contextHits = app.library.search(previous, topic, pin, meetingScope = scope)
            if (contextHits.isNotEmpty()) return contextHits
        }
        return initial
    }

    private inner class CueContext(private val memory: LiveTurn) {
        private val previous =
            history.takeLast(8).joinToString("\n") { it.optString("text") }.takeLast(4500)
        private val priorTurn = history.lastOrNull()
        private val previousTurn = priorTurn?.optString("text").orEmpty()
        private val topic = app.topic
        private val pin = app.pinned
        private val initial = sessionRefs
        private val scope = sessionScope
        private val confirmedProfile = profile
        private val scene = app.scene
        val methods = liveSkills
        private val priorCue = if (privateCue) "" else cue
        private val revision = sourceEpoch
        val consent = app.contextFence.version

        fun authorized() = app.contextFence.current(consent) && memory.canSubmit()

        fun current() =
            authorized() &&
                revision == sourceEpoch &&
                confirmedProfile === profile &&
                history.lastOrNull() === priorTurn

        fun lookup(text: String, metrics: TurnMetrics?): Evidence {
            metrics?.mark(TurnStep.SEARCH_START)
            val currentDay = ChangedWeekday.current(text)
            // No conflicting pinned quote or old audio option for an explicit new date.
            val refs =
                if (currentDay != null || RecallIndex.suppressPrior(text)) emptyList()
                else if (memory.managed) memory.search(text)
                else if (scope?.isDone == true)
                    recall(
                        text,
                        previousTurn,
                        topic,
                        pin,
                        initial,
                        scope.get(0, TimeUnit.MILLISECONDS),
                    )
                else emptyList()
            val foundAt = SystemClock.elapsedRealtime()
            metrics?.mark(TurnStep.RETRIEVED, foundAt)
            val snapshot =
                if (
                    authorized() && !memory.managed &&
                        !app.contextFence.blocked &&
                        confirmedProfile?.isDone == true &&
                        confirmedProfile === profile
                )
                    runCatching { confirmedProfile?.get(0, TimeUnit.MILLISECONDS) }.getOrNull()
                else null
            metrics?.profile(snapshot?.styles?.size)
            return cueEvidence(
                text,
                scene,
                topic,
                if (RecallIndex.suppressPrior(text)) "" else previous,
                if (!memory.managed && currentDay == null && !RecallIndex.suppressPrior(text) &&
                    authorized()) priorCue else "",
                refs,
                foundAt,
                snapshot ?: PersonalContext(),
                metrics,
            )
        }
    }

    private fun begin(turnId: Int, text: String, memory: LiveTurn, retry: Boolean = false): CueRequest {
        val prior = requests.remove(turnId)
        prior?.token?.cancel()
        val context = CueContext(memory)
        val request = CueRequest(text, context.consent, memory).also { it.retry = retry }
        requests[turnId] = request
        val token = request.token
        val lang = app.lang
        val metrics = diagnostics?.get(turnId)?.metrics
        metrics?.queueCue()
        liveRequests.execute {
            if (token.cancelled) return@execute
            try {
                val (refs, foundAt, input, sources) = context.lookup(text, metrics)
                val candidates =
                    if (metrics == null || lang.isBlank()) emptyList()
                    else app.preparedVoice.candidates(input, refs, metrics, language = lang)
                if (retry) input.put("confirmedOpportunity", true)
                var referenceIndex: Int? = null
                fun offer(sentence: String, preparedLine: PreparedVoice.Line? = null) {
                    val checked =
                        CueEvidence.review(sentence, input, lang, metrics, checkOnly = true)
                    if (checked == null) {
                        metrics?.mark(TurnStep.UNSUPPORTED)
                        app.main.post {
                            if (requests[turnId] === request) {
                                request.unsupported = true
                                deliver(turnId, request)
                            }
                        }
                        return
                    }
                    val citation =
                        Citation.select(
                            input,
                            refs,
                            sentence,
                            checked,
                            lang,
                            referenceIndex,
                            preparedLine,
                        )
                    val readyAt = SystemClock.elapsedRealtime()
                    metrics?.mark(TurnStep.SENTENCE, readyAt)
                    app.main.post {
                        if (requests[turnId] === request && phase == "active") {
                            request.foundAt = foundAt
                            request.readyAt = readyAt
                            request.sentence = checked
                            request.citation = citation
                            request.prepared = candidates
                            request.refs = refs
                            request.personalInputs = sources
                            deliver(turnId, request)
                        }
                    }
                }
                if (token.cancelled || !context.authorized()) return@execute
                val rawAnswer =
                    app.contextFence.request(context.consent, token) {
                        memory.frame.send(token) {
                            if (!memory.canSubmit()) return@send null
                            agent.generate(
                                "cue",
                                input,
                                lang,
                                token,
                                metrics,
                                onReference = { referenceIndex = it },
                            )
                        }
                        // A complete-looking prefix can still end in a correction, an
                        // invalid reference or a broken stream. Publish only the final cue.
                    } ?: return@execute
                if (!memory.canSubmit()) return@execute
                val answer = PreparedVoice.resolve(rawAnswer, candidates)
                if (answer != "[WAIT]" && answer.isNotBlank()) {
                    val chosen =
                        candidates.indices
                            .firstOrNull { rawAnswer == "[P${it+1}]" }
                            ?.let { candidates[it] }
                    offer(answer, chosen)
                } else
                    app.main.post {
                        if (requests[turnId] === request) {
                            request.waiting = true
                            deliver(turnId, request)
                        }
                    }
            } catch (e: Exception) {
                if (!token.cancelled) metrics?.failed(TurnStage.CUE, e)
                app.main.post {
                    if (requests[turnId] === request) {
                        // A speculative call may fail before the floor decision. Keep it
                        // until approval so requestFor cannot issue the same call twice.
                        request.failed = true
                        deliver(turnId, request)
                    }
                }
            }
        }
        return request
    }

    private fun deliver(turnId: Int, request: CueRequest) {
        if (request.approvedAt == 0L || phase != "active") return
        if (!request.memory.canSubmit() || !app.contextFence.current(request.epoch) ||
            request.method?.current() == false ||
            request.selfAtApproval()) {
            diagnostics?.get(turnId)?.interrupt("REPLACED")
            cancelRequest(turnId)
            return
        }
        if (SystemClock.elapsedRealtime() - request.endedAt >= staleAfterMs) {
            diagnostics?.get(turnId)?.interrupt("EXPIRED")
            cancelRequest(turnId)
            return
        }
        if (request.failed) {
            diagnostics?.get(turnId)?.let {
                it.generationFailed(it.metrics.failure(TurnStage.CUE) == "TIMEOUT")
            }
            cancelRequest(turnId)
            app.update()
            return
        }
        if (request.unsupported) {
            diagnostics?.get(turnId)?.unsupported()
            cancelRequest(turnId)
            app.update()
            return
        }
        if (request.waiting) {
            // The speculative generator may have chosen WAIT before the final
            // relevance decision. Retry once, with current context, only for
            // approved questions. Replacement and stop still cancel the token.
            if (ReplyReview.retryAfterWait(request.question, request.retry)) {
                diagnostics?.get(turnId)?.retry()
                val next = begin(turnId, request.question, request.memory, retry = true)
                next.selfAtApproval = request.selfAtApproval
                next.sessionOnly = request.sessionOnly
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
        val changed = ChangedWeekday.current(request.question)
        val clarify = request.memory.clarification(
            request.question, app.lang, request.citation, request.refs, request.sentence,
        )
        val approved = changed?.answer(app.lang) ?: clarify ?: request.sentence
        val offers = if (changed == null && clarify == null) request.prepared else emptyList()
        val metrics = diagnostics?.get(turnId)?.metrics
        val clip = app.preparedVoice.match(approved, offers)
        val offer = clip?.line ?: offers.firstOrNull { it.answer == approved }
        if (offer != null && !offer.validFor(metrics)) {
            diagnostics?.get(turnId)?.interrupt("REPLACED")
            request.token.cancel()
            return
        }
        if (diagnostics?.keepPlaying(turnId, cue, approved, request.question) == true) {
            app.update()
            return
        }
        timings = JSONObject()
        diagnostics?.show(turnId, timings)
        timings.put("confirmedMs", request.confirmedAt - endTime)
        timings.put("retrievedMs", request.foundAt - endTime)
        timings.put("sentenceReadyMs", request.readyAt - endTime)
        timings.put("approvedMs", request.approvedAt - endTime)
        timings.put("shownMs", SystemClock.elapsedRealtime() - endTime)
        // This is the common approval point for joint, streamed, retried and prepared answers.
        // The change can supply the date only after a fresh decision to speak.
        if (!request.memory.canSubmit()) return
        visibleTurn = turnId
        val method = request.method.takeIf { clarify == null }
        privateCue = method != null
        cue = approved
        if (changed != null) diagnostics?.get(turnId)?.metrics?.mark(TurnStep.CORRECTED_DAY)
        val trial = shadow
        if (trial?.isDone == true && !request.sessionOnly && changed == null && metrics != null) {
            runCatching {
                trial.get(0, TimeUnit.MILLISECONDS)?.observe(request.question, metrics)
            }
        }
        latestRefs = request.refs
        latestCitation = if (changed == null && clarify == null) request.citation else null
        delay = null
        val advice = obj("role" to "coach", "text" to cue, "turn" to turnId)
        if (privateCue) methodLines.add(advice)
        insertByTurn(lines, advice, 120)
        if (!request.sessionOnly) {
            val evidence =
                request.personalInputs + request.refs.map { InputSource("doc", it.id, it.updated) }
            transcript.coach(turnId, cue, evidence, latestCitation, method, request.memory::current)
        }
        // A brief onset alone leaves a confirmed cue intact. Sustained speech, a
        // replacement cue, a revoked context or session end can take ownership away.
        playbackWindow.finished(SystemClock.elapsedRealtime())
        playbackStage("INTERRUPTED")
        recordedTurn = turnId
        playbackStage("QUEUED")
        val token = ++playbackId
        val epoch = request.epoch
        // Only volatile state and the original grants may be read from the audio thread.
        fun authorized() =
            playbackId == token && phase == "active" && app.contextFence.current(epoch) &&
                request.memory.current() && method?.current() != false && offer?.validFor(metrics) != false
        fun ownsPlayback() = authorized()
        val cueEnd = endTime
        timings.put("ttsSubmitMs", SystemClock.elapsedRealtime() - endTime)
        speech.speak(
            cue,
            { output ->
                val at = SystemClock.elapsedRealtime()
                app.main.post {
                    if (ownsPlayback()) {
                        method?.started { n ->
                            persistence.execute { runCatching { app.library.markSkillPlayed(n) } }
                        }
                        playbackStage("PLAYING")
                        playbackWindow.started(cue, at)
                        diagnostics?.get(turnId)?.started(output)
                        val elapsed = at - cueEnd
                        timings.put("ttsStartMs", elapsed)
                        delay = elapsed / 1000.0
                        app.update()
                    }
                }
            },
            metrics = metrics,
            expiresAt = cueEnd + (if (request.memory.managed) 2001L else staleAfterMs),
            authorized = ::authorized,
            claimPlayback = request.memory::claim,
            pickup =
                if (clip == null && offers.any { it.answer == approved }) {
                    { generation, until ->
                        app.preparedVoice.pickup(
                            approved,
                            offers,
                            generation,
                            minOf(until, cueEnd + 1900L),
                            metrics,
                        )
                    }
                } else null,
            prepared = clip,
            offer = offer,
            session = if (request.memory.managed) null else method?.voice ?: sessionVoice,
            replyAudio = if (method == null) replyAudio else null,
            onAudioReady = { submitted, ready ->
                app.main.post {
                    if (ownsPlayback()) {
                        timings.put("synthesisQueuedMs", submitted - cueEnd)
                        timings.put("audioReadyMs", ready - cueEnd)
                    }
                }
            },
        ) { error ->
            val completed = SystemClock.elapsedRealtime()
            app.main.post {
                if (ownsPlayback()) {
                    playbackWindow.finished(completed)
                    diagnostics?.get(turnId)?.finished(error)
                    playbackStage(
                        if (error == null && diagnostics?.get(turnId)?.result() == "PLAYED")
                            "PLAYED"
                        else "FAILED"
                    )
                    // The cue owns this feedback even after a later segment arrives.
                    if (error == null) timings.put("ttsFinishedMs", completed - cueEnd)
                    app.update()
                }
            }
        }
        app.update()
    }

    fun stop(reason: String = "") {
        if (phase == "idle" || phase == "ending") return
        endReason = reason
        phase = "ending"
        dropShadow()
        if (recordOnly) {
            capture?.stop()
            app.update()
            return
        }
        closeMemory()
        resetVoice()
        app.preparedVoice.clear()
        diagnostics?.let {
            if (it.quoteStatus == ConnectionWarmup.IDLE) it.quoteStatus = ConnectionWarmup.CANCELLED
        }
        cancelWarmup()
        playbackWindow.finished(SystemClock.elapsedRealtime())
        speech.stop()
        requests.keys.toList().forEach(::cancelRequest)
        capture?.stop()
        if (reason.isNotBlank()) app.message(reason)
        if (capture == null) cleanup() else app.update()
    }

    private fun dropShadow() {
        liveSkills?.close()
        liveSkills = null
        shadow?.cancel(false)
        shadow = null
    }

    private fun cancelWarmup() {
        preflight?.cancel() ?: return
        diagnostics?.connectionWarmup = ConnectionWarmup.CANCELLED
        preflight = null
    }

    private fun cleanup(inputInterrupted: Boolean = false) {
        dropShadow()
        cancelWarmup()
        phase = "ending"
        closeMemory()
        resetVoice()
        app.preparedVoice.clear()
        profile = null
        sessionScope = null
        roleOverride = ""
        skipProfile = false
        playbackStage("INTERRUPTED")
        playbackId++
        capture = null
        lines.removeAll { it.optString("asr") == "unscreened" }
        requests.keys.toList().forEach(::cancelRequest)
        routeReceiver?.let { runCatching { app.unregisterReceiver(it) } }
        routeReceiver = null
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        speech.stop()
        saving?.invoke()
        saving = null
        app.update()
        transcript.close(inputInterrupted || endReason.isNotBlank()) { saved ->
            // No new session can take ownership until the final local write. Remote
            // note generation remains independent and never holds the microphone.
            diagnostics?.end(endReason)
            phase = "idle"
            archiveDiagnostics()
            val closed = closing
            closing = null
            closed?.invoke()
            if (!saved) app.notice = "transcriptSaveFailed"
            app.update()
        }
    }
}

internal data class Evidence(
    val refs: List<Source>,
    val foundAt: Long,
    val input: JSONObject,
    val sources: List<InputSource>,
)

internal fun cueEvidence(
    text: String,
    scene: String,
    topic: String,
    previous: String,
    priorCue: String,
    refs: List<Source>,
    foundAt: Long,
    context: PersonalContext,
    metrics: TurnMetrics? = null,
): Evidence {
    val input =
        obj(
            "question" to text,
            "scene" to scene,
            "topic" to topic,
            "previous" to previous,
            "priorCue" to priorCue,
            "references" to jsonList(refs.map { it.json() }),
        )
    // Project-specific preferences and memories can themselves mention project facts.
    // Resolve scope before attaching any of them or keeping a trace of their use.
    if (CueEvidence.isolateProject(input)) {
        metrics?.mark(TurnStep.SCOPE_CONFLICT)
        PersonalContext().attach(input)
        return Evidence(emptyList(), foundAt, input, emptyList())
    }
    context.attach(input)
    val current = CalendarChange.sources(input, refs)
    if (current.size < refs.size) metrics?.mark(TurnStep.CALENDAR_SOURCE)
    return Evidence(current, foundAt, input, context.sources)
}
