package io.tingcue.lite

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

open class TingCue : Application() {
    open val hasHermes = false
    internal open val learningPort: LearningPort? = null
    internal open val deliveryLab = false
    internal open fun analyzeDelivery(payload: String, authorize: () -> Boolean): String =
        error("styleUnavailable")

    open fun suggestStyle(sample: String, lang: String): String =
        agent.generate("style", obj("sample" to sample.take(1800)), lang)

    @Volatile internal var revokingLearning = false
    val styleOptIn
        get() = hasHermes && !revokingLearning && settings.getBoolean("styleOptIn", false)

    // Disabling and immediately re-enabling is a fresh opt-in. Do not
    // resurrect old results if a slow model or cleanup finishes afterwards.
    internal val styleConsent
        get() = settings.getLong("styleConsent", 0L)

    // Only a confirmed absence of a network is retryable. An ambiguous provider
    // failure after handing over a request must never cause another paid send.
    private fun connected(): Boolean {
        val network = getSystemService(ConnectivityManager::class.java)
        val active = network.activeNetwork ?: return false
        return network
            .getNetworkCapabilities(active)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false
    }

    internal open fun queuedStyle(sample: String, lang: String, authorize: () -> Boolean): String {
        check(authorize()) { "styleUnavailable" }
        return suggestStyle(sample, lang)
    }

    // A fast start/stop can leave the phase idle again before Python returns.
    // Capture one uninterrupted idle period for the whole attempt.
    @Volatile private var listeningEpoch = 0L
    @Volatile
    internal var startingMeeting = false
        set(value) {
            field = value
            if (value) {
                listeningEpoch++
                interruptReview()
                reviews.pause()
            }
        }

    internal fun styleWindow(): () -> Boolean {
        val epoch = listeningEpoch
        return { !startingMeeting && meeting.phase == "idle" && listeningEpoch == epoch }
    }

    internal fun proposeStyle(meetingId: String = ""): Boolean {
        val epoch = contextFence.version
        return processStyle(
            library,
            styleConsent,
            meetingId,
            { consent ->
                !erasing &&
                    !contextFence.blocked &&
                    contextFence.current(epoch) &&
                    styleOptIn &&
                    styleConsent == consent &&
                    !library.allowed("paused")
            },
            styleWindow(),
            online = ::connected,
            propose = ::queuedStyle,
        )
    }

    // Python unpack/import and model I/O must not consume a shared worker.
    private val styleWorker =
        Executors.newSingleThreadExecutor { job ->
            Thread(
                {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_BACKGROUND
                    )
                    job.run()
                },
                "tingcue-style",
            )
        }
    private val nativeReviews by lazy {
        learningPort?.let { HermesReviews(library, it, ::connected, agent::review) }
    }
    @Volatile internal var learningStored = false
    internal val nativeIndex by lazy { HermesIndex(library, learningPort) }
    @Volatile private var reviewInFlight: HermesReviews? = null
    internal fun interruptReview() { reviewInFlight?.cancel() }
    private var styleBusy = false
    private var styleRequested = false
    private val retryStyle = Runnable { resumeStyles() }

    // Only one worker or wakeup. Persist the deadline so a process restart
    // won't reset the cap. Never hold a SQLite lock while Hermes runs.
    internal fun resumeStyles() {
        main.removeCallbacks(retryStyle)
        if (
            erasing ||
                startingMeeting ||
                !hasHermes ||
                meeting.phase != "idle" ||
                contextFence.blocked
        )
            return
        if (styleBusy) {
            styleRequested = true
            return
        }
        styleBusy = true
        styleRequested = false
        val idle = styleWindow()
        val consent = styleConsent
        styleWorker.execute {
            var handled = false
            var wake: Long? = null
            try {
                val epoch = contextFence.version
                val available = { idle() && !erasing && contextFence.current(epoch) && !contextFence.blocked }
                if (available()) handled = nativeIndex.step(available)
                if (!handled && available() && keys.configured() && !library.allowed("paused")) {
                    if (styleOptIn) handled = proposeStyle()
                    if (!handled && deliveryLab && styleOptIn) {
                        handled = library.processDelivery(
                            consent,
                            { idle() && styleOptIn && styleConsent == consent && !erasing && contextFence.current(epoch) },
                            ::connected,
                            analyze = ::analyzeDelivery,
                        )
                    }
                    if (!handled && learningPort != null) {
                        val runner = nativeReviews
                        reviewInFlight = runner
                        try {
                            handled = runner?.step(available) == true
                        } finally {
                            reviewInFlight = null
                        }
                    }
                    if (!handled) wake = listOfNotNull(
                        if (styleOptIn) library.nextStyleRetry(styleConsent) else null,
                        if (learningPort != null && synchronized(library) { library.learningOptions().reflect }) library.reviewWake() else null,
                        if (deliveryLab && styleOptIn) library.nextDeliveryRetry(consent) else null,
                    ).minOrNull()
                }
            } catch (error: Exception) {
                handled = error is StyleAnalysisFailure
                main.post {
                    if (idle() && styleOptIn && consent == styleConsent) {
                        notice = "styleUnavailable"
                        update()
                    }
                }
            } finally {
                main.post {
                    styleBusy = false
                    if (handled && idle() && (learningPort != null || (styleOptIn && consent == styleConsent))) {
                        documentRevision++
                        update()
                    }
                    if (handled || styleRequested) resumeStyles()
                    else
                        wake?.let {
                            main.postDelayed(
                                retryStyle,
                                (it - System.currentTimeMillis()).coerceAtLeast(500L),
                            )
                        }
                }
            }
        }
    }

    internal val reviews by lazy { ReviewRunner(this) }
    val library by lazy {
        Library(this).also { db ->
            db.live.onChange = {
                preparedVoice.clear()
                val frame = db.live.frame
                main.post {
                    if (frame.current()) meeting.memoryChanged()
                }
            }
        }
    }
    internal val contextFence = ContextFence()
    internal val owner by lazy { EnrollmentController(this) }
    internal val eraseJournal by lazy { EraseJournal(library) }
    internal val diagnosticsArchive by lazy { DiagnosticArchive(library) }
    internal val sourceDeletion by lazy { SourceDeletion(library) }
    internal val eraseTickets by lazy { EraseTickets(library) }
    @Volatile internal var erasing = false
    internal val personal by lazy { PersonalStore(this, library) }
    internal val beanMonitor = BeanMonitor()
    val beanKey by lazy { Credentials(this, "bean") }
    val keys by lazy { Credentials(this) }
    val agent by lazy { Agent(keys) }
    val meeting by lazy { Meeting(this) }
    val io = Executors.newFixedThreadPool(3)
    val main = Handler(Looper.getMainLooper())
    private var archiving = false
    private var archiveRequested = false
    var listener: (() -> Unit)? = null
    var notice = ""
    internal var fileImport: FileImport? = null
    var working = 0
    internal val preparedVoice = PreparedVoice()
    // Main-thread only. Activity recreation must not reopen a file pending deletion.
    internal val removingAudio = mutableSetOf<String>()

    var usageRevision = 0L
        private set

    internal fun usageChanged() {
        usageRevision++
        update()
    }

    var documentRevision = 0
        set(value) {
            if (field != value) preparedVoice.clear()
            field = value
        }

    val settings
        get() = getSharedPreferences("settings", Context.MODE_PRIVATE)

    val lang
        get() = settings.getString("lang", "zh") ?: "zh"

    val scene
        get() = settings.getString("scene", "discussion") ?: "discussion"

    val topic
        get() = settings.getString("topic", "") ?: ""

    val pinned
        get() = settings.getString("pinned", "") ?: ""

    fun update() {
        if (Looper.myLooper() == Looper.getMainLooper()) listener?.invoke()
        else main.post { listener?.invoke() }
    }

    fun message(code: String) {
        main.post {
            notice = code
            update()
        }
    }

    fun errorCode(t: Throwable): String {
        val allowed =
            setOf(
                "imageType",
                "imageIncomplete",
                "imageNoise",
                "insightInvalid",
                "insightFormat",
                "CONFLICT",
                "DUPLICATE_MEMORY",
                "SOURCE_GONE",
                "MIC_DENIED",
                "KEYSTORE_UNAVAILABLE",
                "UNSUPPORTED",
                "LIMIT",
                "STALE",
                "BUSY",
                "NO_CONSENT",
                "UNSAFE_CONTENT",
                "CLEANUP_PENDING",
                "BUDGET",
                "INDEX_UNAVAILABLE",
                "CAPACITY",
                "SESSION_CAPACITY",
                "NO_SPACE",
                "noKey",
                "keyDenied",
                "balance",
                "busy",
                "provider",
                "noPrepNotes",
                "noText",
                "fileLarge",
                "fileType",
                "dataInvalid",
                "linkInvalid",
                "linkFailed",
                "noAudio",
                "mediaDuration",
                "mediaFailed",
                "noSpeech",
                "ocrFailed",
                "ocrIncomplete",
                "importCancelled",
                "styleLong",
                "tooManyTasks",
                "duplicateStyle",
                "styleUnavailable",
                "stale",
                "invalid",
                "beanPair",
                "beanOff",
                "beanScan",
                "beanLost",
                "beanMtu",
                "beanMode",
                "beanProtocol",
                "beanFirmware",
                "beanPermission",
                "micDenied",
                "micStalled",
                "voiceFailed",
                "audioFailed",
                "recordingFailed",
            )
        return t.message?.takeIf { it in allowed } ?: "operationFailed"
    }

    @Synchronized
    fun retryArchive() {
        if (erasing || !keys.configured()) return
        if (archiving) {
            archiveRequested = true
            return
        }
        archiving = true
        archiveRequested = false
        io.execute {
            try {
                for (p in library.pending()) {
                    if (p.text.isBlank()) {
                        library.archived(p.id)
                        continue
                    }
                    val segments =
                        p.text.chunked(12000).map {
                            agent.generate("note", obj("transcript" to it), p.lang)
                        }
                    val note = segments.joinToString("\n\n")
                    library.saveArchive(
                        p,
                        p.topic.ifBlank { if (p.lang == "en") "Meeting note" else "会议笔记" },
                        note,
                    )
                    main.post {
                        documentRevision++
                        update()
                    }
                }
            } catch (_: Exception) {
                message("archivePending")
            } finally {
                synchronized(this) {
                    archiving = false
                    if (archiveRequested) retryArchive()
                }
                main.post { resumeStyles() }
                update()
            }
        }
    }

    fun preparation(
        ticket: Long,
        skipPersonal: Boolean = false,
        revision: Long = contextFence.version,
    ): org.json.JSONObject {
        // Capture all settings before a slow request. Register rejects a stale draft.
        val topic = this.topic
        val pinned = this.pinned
        val scene = this.scene
        val lang = this.lang
        val frame = library.live.frame
        val index = if (frame.managed) library.live.prepare(frame, pinned, scene, lang) else null
        fun current() = frame.current() &&
            (!frame.managed || index?.valid(System.currentTimeMillis()) == true)
        val refs =
            if (frame.managed) {
                val live = index ?: error("stale")
                val now = System.currentTimeMillis()
                val items = when {
                    pinned.isNotBlank() -> live.pinned(now)
                    topic.isBlank() -> live.recent(now)
                    else -> live.preparation(now)
                }
                live.sources(items).ifEmpty { error("stale") }
            } else if (topic.isBlank() && pinned.isBlank()) library.recent()
            else library.search(topic, topic, pinned)
        val preferences =
            if (frame.managed) emptyList()
            else library.personalContext(scene, lang, topic, pinned, skip = skipPersonal).styles
        val draft =
            contextFence.request(revision) { token ->
                frame.send(token) {
                    check(current()) { "stale" }
                    agent.preparation(
                        topic,
                        scene,
                        lang,
                        refs,
                        if (!contextFence.blocked) preferences else emptyList(),
                        token,
                    )
                }
            } ?: error("stale")
        return preparedVoice.register(
            ticket, draft, refs, personalized = preferences.isNotEmpty(), language = lang,
            scene = scene, allowed = ::current
        )
    }
}

private val personalStyle =
    Regex(
        """我(?:在?(?:汇报|发言|回答|演讲)时)?(?:更)?(?:习惯|希望|喜欢|倾向于).{0,28}(?:先说|先讲|先给|结论|开场|发言|回答|语气|表达|措辞)|\bI (?:prefer|like|usually)\b.{0,40}\b(?:speaking|answer|tone|lead with|start with|conclusion|brief|concise)\b""",
        RegexOption.IGNORE_CASE,
    )

// Only a direct first-person statement is eligible. Do not copy adjacent
// project details or turn an example, a question or a quotation into a draft.
private val styleBoundary = Regex("""[。！!\n]|(?<=[?？])|[.](?=\s|$)""")
private val quotedStyle = Regex("""[“”「」『』"?？]|https?://|sk-|@""", RegexOption.IGNORE_CASE)

internal fun styleExample(transcript: String): String? =
    styleBoundary
        .splitToSequence(transcript)
        .map { it.trim() }
        .lastOrNull {
            it.length in 1..300 &&
                personalStyle.matchesAt(it, 0) &&
                !quotedStyle.containsMatchIn(it)
        }

private class StyleAnalysisFailure : Exception("styleUnavailable")

// Authorization runs at the transport boundary, after Python setup. No claim
// survives a pre-send interruption, and a previously issued request is final.
internal fun processStyle(
    library: Library,
    consent: Long,
    meetingId: String = "",
    permitted: (Long) -> Boolean,
    idle: () -> Boolean,
    online: () -> Boolean = { true },
    now: () -> Long = System::currentTimeMillis,
    propose: (String, String, () -> Boolean) -> String,
): Boolean {
    if (!permitted(consent) || !idle()) return false
    val task = library.nextStyle(consent, meetingId, now()) ?: return false
    var handled = false
    var issued = false
    var declined = false
    fun ready(send: Boolean): Boolean {
        if (handled || !idle() || !permitted(consent)) return false
        val available = online()
        synchronized(library) {
            if (handled || !idle() || !permitted(consent)) return false
            if (task.sample.isBlank() || library.styleSource(task.id) != task.turn) {
                handled = library.claimStyle(task)
                return false
            }
            if (!idle() || !permitted(consent)) return false
            if (!available) {
                handled = library.claimStyle(task, now())
                return false
            }
            if (!send) return true
            issued = library.claimStyle(task)
            handled = issued
            // The durable claim may have waited on disk. Reject late handoffs.
            return issued && idle() && permitted(consent)
        }
    }
    if (!ready(false)) return handled
    val suggestion =
        try {
            propose(task.sample, task.lang) {
                ready(true).also { if (!it && !issued) declined = true }
            }
        } catch (_: Exception) {
            synchronized(library) {
                if (declined || !idle() || !permitted(consent) || (!issued && handled))
                    return handled
                if (!issued) handled = library.claimStyle(task)
                if (!handled || !library.currentStyleSource(task) || !idle() || !permitted(consent))
                    return handled
                library.event("failed", task.id)
            }
            throw StyleAnalysisFailure()
        }
    if (!issued || !idle() || !StyleEvidence.grounded(task.sample, suggestion, task.lang))
        return handled
    synchronized(library) {
        if (idle() && permitted(consent) && library.currentStyleSource(task)) {
            library.transaction {
                if (!idle() || !permitted(consent)) return@transaction
                if (library.supportStyle(task, suggestion)) return@transaction
                library.saveCandidate(task.id, task.version, suggestion, consent)
                if (library.rows("SELECT changes()") { it.getLong(0) }.single() == 1L)
                    library.event("candidate", task.id, "style:${task.turn}:${task.revision}")
            }
        }
    }
    return true
}
