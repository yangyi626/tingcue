package io.tingcue.lite

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

open class TingCue : Application() {
    open val hasHermes = false

    open fun suggestStyle(sample: String, lang: String): String =
        agent.generate("style", obj("sample" to sample.take(1800)), lang)

    val styleOptIn
        get() = hasHermes && settings.getBoolean("styleOptIn", false)

    // Disabling and immediately re-enabling is a fresh opt-in. Do not
    // resurrect old results if a slow model or cleanup finishes afterwards.
    internal val styleConsent
        get() = settings.getLong("styleConsent", 0L)

    // Room audio can include other speakers. Only propose a draft for review.
    internal fun proposeStyle(meetingId: String = ""): Boolean =
        processStyle(
            library,
            styleConsent,
            meetingId,
            { epoch -> styleOptIn && styleConsent == epoch },
            { meeting.phase == "idle" },
            ::suggestStyle,
        )

    // Called on the main thread after the archive pass, including an empty
    // pass on restart. A second archive may finish while Hermes is still busy.
    private var styleBusy = false
    private var styleRequested = false

    private fun resumeStyles() {
        if (!styleOptIn || meeting.phase != "idle") return
        if (styleBusy) {
            styleRequested = true
            return
        }
        styleBusy = true
        styleRequested = false
        io.execute {
            var handled = false
            try {
                handled = keys.configured() && proposeStyle()
            } catch (_: Exception) {
                message("styleUnavailable")
            } finally {
                main.post {
                    styleBusy = false
                    if (handled) {
                        documentRevision++
                        update()
                    }
                    if (handled || styleRequested) resumeStyles()
                }
            }
        }
    }

    val library by lazy { Library(this) }
    val keys by lazy { Credentials(this) }
    val agent by lazy { Agent(keys) }
    val meeting by lazy { Meeting(this) }
    val io = Executors.newFixedThreadPool(3)
    val main = Handler(Looper.getMainLooper())
    private var archiving = false
    private var archiveRequested = false
    var listener: (() -> Unit)? = null
    var notice = ""
    var working = 0
    internal val preparedVoice = PreparedVoice()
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
                "noKey",
                "keyDenied",
                "balance",
                "busy",
                "provider",
                "noPrepNotes",
                "noText",
                "fileLarge",
                "fileType",
                "styleLong",
                "tooManyTasks",
                "duplicateStyle",
                "styleUnavailable",
                "stale",
                "invalid",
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
        if (!keys.configured()) return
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

    fun preparation(ticket: Long): org.json.JSONObject {
        // Capture all settings before a slow request. Register rejects a stale draft.
        val topic = this.topic
        val pinned = this.pinned
        val scene = this.scene
        val lang = this.lang
        val refs =
            if (topic.isBlank() && pinned.isBlank()) library.recent()
            else library.search(topic, topic, pinned)
        val draft = agent.preparation(topic, scene, lang, refs, library.preferencesFor(scene, lang))
        return preparedVoice.register(ticket, draft, refs)
    }
}

private val personalStyle =
    Regex(
        """我(?:更)?(?:习惯|希望|喜欢|倾向于).{0,28}(?:先说|先讲|先给|结论|开场|发言|回答|语气|表达|措辞)|\bI (?:prefer|like|usually)\b.{0,40}\b(?:speaking|answer|tone|lead with|start with|conclusion|brief|concise)\b""",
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

// The claim is durable even if the network drops. Never silently bill a second
// request for the same source. A later edit or opt-out invalidates the result.
internal fun processStyle(
    library: Library,
    consent: Long,
    meetingId: String = "",
    permitted: (Long) -> Boolean,
    idle: () -> Boolean,
    propose: (String, String) -> String,
): Boolean {
    if (!permitted(consent) || !idle()) return false
    val task = library.nextStyle(consent, meetingId) ?: return false
    synchronized(library) {
        if (!permitted(consent) || !idle() || !library.claimStyle(task)) return false
    }
    if (task.sample.isBlank() || !library.currentStyleSource(task) || !permitted(consent))
        return true
    val suggestion = propose(task.sample, task.lang)
    if (!StyleEvidence.grounded(task.sample, suggestion, task.lang)) return true
    synchronized(library) {
        if (permitted(consent) && library.currentStyleSource(task))
            library.saveCandidate(task.id, task.version, suggestion, consent)
    }
    return true
}
