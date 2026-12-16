// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** Owned by the application, so closing the reader or rotating does not lose progress. */
internal class ReviewRunner(private val app: TingCue) {
    val store by lazy { RecordingReview(app.library) }
    private var active: Pair<String, Generation>? = null
    var latest: String? = null
    private var revision = 0L
    private val defaults
        get() = JSONObject(app.settings.getString("recordingReview", "{}") ?: "{}")

    fun state() =
        obj(
            "revision" to revision,
            "current" to active?.first,
            "latest" to latest,
            "auto" to defaults.optBoolean("auto"),
            "defaults" to RecordingReview.options(defaults, app.lang),
        )

    fun changed() {
        revision++
        app.update()
    }

    fun configure(args: JSONObject) {
        check(app.meeting.phase == "idle" && !app.startingMeeting) { "BUSY" }
        if (args.optBoolean("auto")) {
            check(args.optBoolean("confirmed")) { "invalid" }
            check(app.keys.configured()) { "noKey" }
        }
        val next = RecordingReview.options(args, app.lang).put("auto", args.optBoolean("auto"))
        app.settings.edit().putString("recordingReview", next.toString()).apply()
        changed()
    }

    fun reset() {
        pause()
        app.settings.edit().remove("recordingReview").apply()
        latest = null
        changed()
    }

    fun pause(id: String? = null) {
        val current = active ?: return
        if (id == null || current.first == id) current.second.cancel()
    }

    fun finished(id: String, ready: Boolean) {
        latest = id
        if (ready && defaults.optBoolean("auto") && app.keys.configured()) {
            runCatching { start(id, "", defaults, true) }
                .onFailure { app.message(app.errorCode(it)) }
        }
        changed()
    }

    fun start(id: String, resume: String, args: JSONObject, confirmed: Boolean) {
        check(confirmed && id.isNotBlank()) { "invalid" }
        check(
            active == null &&
                !app.erasing &&
                app.working == 0 &&
                !app.owner.busy &&
                app.meeting.phase == "idle" &&
                !app.startingMeeting &&
                id !in app.removingAudio
        ) {
            "BUSY"
        }
        check(app.keys.configured()) { "noKey" }
        val token = Generation()
        active = id to token
        val options = RecordingReview.options(args, app.lang)
        val idle = app.styleWindow()
        fun checkIdle() {
            if (!idle() || app.erasing) token.cancel()
            check(!token.cancelled) { "importCancelled" }
        }
        changed()
        app.io.execute {
            try {
                store.process(
                    id,
                    resume,
                    options,
                    token,
                    recognize = { part, t ->
                        checkIdle()
                        val bytes = MediaTranscript.decodeRecording(part, ::checkIdle)
                        try {
                            checkIdle()
                            app.agent.transcribeMedia(bytes, t)
                        } finally {
                            bytes.fill(0)
                        }
                    },
                    analyze = { body, t ->
                        checkIdle()
                        app.agent.readKnowledge(body, t)
                    },
                    update = { app.main.post { changed() } },
                    code = app::errorCode,
                )
            } catch (e: Exception) {
                if (!token.cancelled) app.message(app.errorCode(e))
            } finally {
                app.main.post {
                    active = null
                    changed()
                }
            }
        }
    }
}
