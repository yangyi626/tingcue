package io.tingcue.lite

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

class TingCue : Application() {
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
    var documentRevision = 0
    val settings
        get() = getSharedPreferences("settings", Context.MODE_PRIVATE)

    val lang
        get() = settings.getString("lang", "zh") ?: "zh"

    val cloudAsr
        get() = settings.getBoolean("cloudAsr", false)

    val speechLang
        get() = settings.getString("speechLang", "zh") ?: "zh"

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
                "stale",
                "invalid",
                "micDenied",
                "voiceFailed",
                "audioFailed",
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
                    library.addDocument(
                        p.id,
                        p.topic.ifBlank { if (p.lang == "en") "Meeting note" else "会议笔记" },
                        "meeting",
                        listOf(note),
                    )
                    library.archived(p.id)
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
                update()
            }
        }
    }

    fun preparation(): org.json.JSONObject {
        val refs =
            if (topic.isBlank() && pinned.isBlank()) library.recent()
            else library.search(topic, topic, pinned)
        return agent.preparation(topic, scene, lang, refs, library.preferences())
    }
}
