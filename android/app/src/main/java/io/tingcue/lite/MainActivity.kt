package io.tingcue.lite

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.*
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.json.JSONObject

class MainActivity : Activity() {
    private val tc
        get() = application as TingCue

    private lateinit var web: WebView
    private var previewReport: String? = null
    private var savingReport: String? = null
    private val origin = "https://app.tingcue.local"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
        }
        // Apply system bar insets to the container. WebView paints its content over its own
        // padding.
        val frame =
            android.widget.FrameLayout(this).apply {
                setBackgroundColor(android.graphics.Color.rgb(237, 246, 255))
                addView(web)
            }
        window.decorView.systemUiVisibility =
            android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        frame.setOnApplyWindowInsetsListener { view, i ->
            view.setPadding(
                i.systemWindowInsetLeft,
                i.systemWindowInsetTop,
                i.systemWindowInsetRight,
                i.systemWindowInsetBottom,
            )
            i
        }
        web.webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                    request.url.host != "app.tingcue.local"

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse {
                    val uri = request.url
                    val path = uri.path.orEmpty().removePrefix("/").ifBlank { "index.html" }
                    if (
                        uri.scheme == "https" &&
                            uri.host == "app.tingcue.local" &&
                            !path.contains("..") &&
                            Regex("[a-zA-Z0-9._/\\-]+").matches(path)
                    ) {
                        val mime =
                            when (path.substringAfterLast('.')) {
                                "css" -> "text/css"
                                "js" -> "application/javascript"
                                "html" -> "text/html"
                                else -> "application/octet-stream"
                            }
                        try {
                            return WebResourceResponse(mime, "UTF-8", assets.open("web/$path"))
                        } catch (_: Exception) {}
                    }
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        404,
                        "Missing",
                        emptyMap(),
                        ByteArrayInputStream(byteArrayOf()),
                    )
                }
            }
        web.addJavascriptInterface(Bridge(), "TingCueNative")
        setContentView(frame)
        web.loadUrl("$origin/index.html")
        PDFBoxResourceLoader.init(applicationContext)
        tc.listener = {
            if (!isDestroyed)
                web.evaluateJavascript("window.dispatchEvent(new Event('tingcue-update'))", null)
        }
        tc.retryArchive()
    }

    private val waveVersion = java.util.concurrent.atomic.AtomicLong()
    private val playback = RecordingPlayback { tc.message("recordingFailed") }
    private var denoiseNext = false
    private var keepNextAudio = false
    private var quoteTickets = emptyArray<String>()

    override fun onStop() {
        playback.stop()
        tc.meeting.stopPreview()
        super.onStop()
    }

    override fun onDestroy() {
        waveVersion.incrementAndGet()
        tc.listener = null
        web.removeJavascriptInterface("TingCueNative")
        web.destroy()
        super.onDestroy()
    }

    private val appVersion by lazy { packageManager.getPackageInfo(packageName, 0).versionName }

    private fun state(): JSONObject {
        val m = tc.meeting
        return obj(
            "version" to appVersion,
            "voiceDraftId" to tc.preparedVoice.readyId(),
            "prepId" to tc.preparedVoice.currentId(),
            "phase" to m.phase,
            "listening" to m.listeningStatus(),
            "turnStatus" to m.turnStatus(),
            "quoteStatus" to m.quoteStatus,
            "quoteRequested" to m.quoteRequested,
            "quoteReady" to m.quoteReady,
            "recording" to m.recording,
            "recordingSamples" to m.recordingSamples,
            "cue" to m.cue,
            "delay" to m.delay,
            "refs" to jsonList(m.latestRefs.map { it.json() }),
            "lines" to jsonList(m.lines),
            "notice" to tc.notice,
            "key" to tc.keys.configured(),
            "ui" to tc.settings.getString("ui", "zh"),
            "lang" to tc.lang,
            "topic" to tc.topic,
            "scene" to tc.scene,
            "pinned" to tc.pinned,
            "revision" to tc.documentRevision,
            "hermes" to tc.hasHermes,
            "styleOptIn" to tc.styleOptIn,
            "working" to tc.working,
        )
    }

    private fun reply(id: Int, value: Any? = null, error: String? = null) {
        if (!isDestroyed)
            web.evaluateJavascript(
                "window.tingcueReply?.(" +
                    obj("id" to id, "value" to value, "error" to error).toString() +
                    ")",
                null,
            )
    }

    private fun background(id: Int, job: () -> Any?) {
        tc.io.execute {
            try {
                val value = job()
                tc.main.post { reply(id, value) }
            } catch (e: Exception) {
                tc.main.post { reply(id, error = tc.errorCode(e)) }
            }
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun call(id: Int, method: String, payload: String) {
            tc.main.post {
                if (isDestroyed) return@post
                try {
                    val args = JSONObject(payload)
                    when (method) {
                        "state" -> reply(id, state())
                        "diagnostics" -> {
                            check(tc.meeting.phase == "idle") { "invalid" }
                            val report = tc.meeting.diagnosticsReport()
                            report?.put("version", appVersion)
                            // Freeze precisely the redacted snapshot that was previewed.
                            previewReport = report?.toString(2)
                            reply(id, report)
                        }
                        "clearDiagnostics" -> {
                            tc.meeting.clearDiagnostics()
                            previewReport = null
                            reply(id)
                        }
                        "exportDiagnostics" -> {
                            check(tc.meeting.phase == "idle" && savingReport == null) { "invalid" }
                            savingReport = previewReport ?: error("invalid")
                            try {
                                startActivityForResult(
                                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                        addCategory(Intent.CATEGORY_OPENABLE)
                                        type = "application/json"
                                        putExtra(Intent.EXTRA_TITLE, "TingCue-diagnostics.json")
                                    },
                                    16,
                                )
                            } catch (e: Exception) {
                                savingReport = null
                                throw e
                            }
                            reply(id)
                        }
                        "settings" -> {
                            var clearBefore: Long? = null
                            val edit = tc.settings.edit()
                            if (args.has("ui"))
                                edit.putString(
                                    "ui",
                                    if (args.getString("ui") == "en") "en" else "zh",
                                )
                            if (tc.meeting.phase == "idle") {
                                if (tc.hasHermes && args.has("styleOptIn")) {
                                    val enabled = args.getBoolean("styleOptIn")
                                    edit.putBoolean("styleOptIn", enabled)
                                    if (!enabled) {
                                        val next = tc.styleConsent + 1
                                        edit.putLong("styleConsent", next)
                                        clearBefore = next
                                    }
                                }
                                val scopeKeys = listOf("topic", "pinned", "lang", "scene")
                                if (
                                    scopeKeys.any {
                                        args.has(it) &&
                                            args.getString(it) != tc.settings.getString(it, "")
                                    }
                                )
                                    tc.preparedVoice.clear()
                                for (k in scopeKeys) if (args.has(k))
                                    edit.putString(k, args.getString(k).take(180))
                            }
                            edit.apply()
                            clearBefore?.let { before ->
                                tc.io.execute { tc.library.clearCandidates(before) }
                            }
                            reply(id, state())
                            tc.update()
                        }
                        "key" -> {
                            keyDialog()
                            reply(id)
                        }
                        "dismiss" -> {
                            tc.notice = ""
                            reply(id)
                            tc.update()
                        }
                        "previewVoice" -> {
                            tc.meeting.preview()
                            reply(id)
                        }
                        "start" -> {
                            waveVersion.incrementAndGet()
                            denoiseNext = args.optBoolean("denoise", false)
                            keepNextAudio = args.optBoolean("keepAudio", false)
                            val selected = args.optJSONArray("quoteTickets")
                            quoteTickets =
                                if (selected != null && selected.length() in 1..2)
                                    Array(selected.length()) {
                                        selected
                                            .optString(it)
                                            .takeIf { v -> v.length == 44 }
                                            .orEmpty()
                                    }
                                else emptyArray()
                            if (!tc.keys.configured()) error("noKey")
                            if (
                                checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                                    PackageManager.PERMISSION_GRANTED
                            ) {
                                val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                                if (Build.VERSION.SDK_INT >= 33)
                                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                                requestPermissions(perms.toTypedArray(), 12)
                            } else launchListening()
                            reply(id)
                        }
                        "stop" -> {
                            tc.meeting.stop()
                            reply(id)
                        }
                        "extractTasks" -> {
                            val text = args.getString("text").trim()
                            val input = TaskExtraction.input(text, java.time.LocalDate.now())
                            val lang = tc.lang
                            background(id) {
                                check(tc.keys.configured()) { "noKey" }
                                TaskExtraction.parse(
                                    tc.agent.generate("extractTasks", input, lang),
                                    input,
                                )
                            }
                        }
                        "orderTasks" ->
                            background(id) { tc.library.orderTasks(args.getJSONArray("ids")) }
                        "addTasks" ->
                            background(id) { tc.library.addTasks(args.getJSONArray("tasks")) }
                        "tasks" -> background(id) { tc.library.tasks() }
                        "changeTask" -> background(id) { tc.library.changeTask(args) }
                        "list" -> background(id) { tc.library.visibleDocuments(tc.pinned, tc.lang) }
                        "renameMeeting" ->
                            background(id) {
                                tc.library.renameMeeting(
                                    args.getString("id"),
                                    args.getString("title"),
                                )
                                tc.main.post {
                                    tc.documentRevision++
                                    tc.update()
                                }
                                true
                            }
                        "recordingWaveform" -> {
                            val preview = args.optBoolean("preview")
                            val ticket =
                                if (preview) waveVersion.get() else waveVersion.incrementAndGet()
                            background(id) {
                                val parts = tc.library.parts(args.getString("id"))
                                runCatching {
                                        RecordingWaveform.load(parts, preview) {
                                            ticket != waveVersion.get()
                                        }
                                    }
                                    .getOrNull()
                            }
                        }
                        "closeWaveform" -> {
                            waveVersion.incrementAndGet()
                            reply(id)
                        }
                        "playRecording" -> {
                            check(tc.meeting.phase == "idle")
                            val meeting = args.getString("id")
                            playback.play(meeting, tc.library.parts(meeting), args.getLong("ms"))
                            reply(id)
                        }
                        "playbackState" -> reply(id, playback.state())
                        "stopRecordingPlayback" -> {
                            playback.stop()
                            reply(id)
                        }
                        "deleteRecording" -> {
                            val meeting = args.getString("id")
                            if (playback.id == meeting) playback.stop()
                            background(id) {
                                tc.library.deleteAudio(meeting)
                                tc.main.post {
                                    tc.documentRevision++
                                    tc.update()
                                }
                                true
                            }
                        }
                        "read" -> background(id) { tc.library.readMeeting(args.getString("id")) }
                        "search" ->
                            background(id) {
                                jsonList(
                                    tc.library
                                        .search(
                                            args.optString("q"),
                                            args.optString("project"),
                                            browse = true,
                                        )
                                        .map { it.json() }
                                )
                            }
                        "revise" ->
                            background(id) {
                                val doc = args.getString("id")
                                val enabled = args.getBoolean("enabled")
                                tc.library.revise(
                                    doc,
                                    args.getLong("updated"),
                                    args.getString("project"),
                                    enabled,
                                    if (args.has("text")) args.getString("text") else null,
                                )
                                tc.main.post {
                                    if (!enabled && doc == tc.pinned)
                                        tc.settings.edit().remove("pinned").apply()
                                    tc.meeting.invalidateSource(doc)
                                    tc.documentRevision++
                                    tc.update()
                                }
                                true
                            }
                        "delete" -> {
                            if (playback.id == args.getString("id")) playback.stop()
                            background(id) {
                                val doc = args.getString("id")
                                tc.library.delete(doc)
                                tc.main.post {
                                    tc.meeting.invalidateSource(doc)
                                    if (doc == tc.pinned)
                                        tc.settings.edit().remove("pinned").apply()
                                    tc.documentRevision++
                                    tc.update()
                                }
                                true
                            }
                        }
                        "saveNote" ->
                            background(id) {
                                val doc = UUID.randomUUID().toString()
                                tc.library.addDocument(
                                    doc,
                                    args.getString("title"),
                                    "note",
                                    listOf(args.getString("text")),
                                )
                                tc.main.post {
                                    tc.documentRevision++
                                    tc.update()
                                }
                                doc
                            }
                        "import" -> {
                            startActivityForResult(
                                Intent(Intent.ACTION_OPEN_DOCUMENT)
                                    .setType("*/*")
                                    .putExtra(
                                        Intent.EXTRA_MIME_TYPES,
                                        arrayOf("text/plain", "application/pdf"),
                                    )
                                    .addCategory(Intent.CATEGORY_OPENABLE),
                                15,
                            )
                            reply(id)
                        }
                        "candidates" ->
                            background(id) {
                                if (tc.styleOptIn) tc.library.candidates(tc.styleConsent)
                                else org.json.JSONArray()
                            }
                        "dismissCandidate" ->
                            background(id) {
                                tc.library.dismissCandidate(args.getString("id"))
                                tc.library.candidates(tc.styleConsent)
                            }
                        "prefs" ->
                            background(id) {
                                if (args.optBoolean("details")) tc.library.preferenceDetails()
                                else jsonList(tc.library.preferences())
                            }
                        "pref" ->
                            background(id) {
                                tc.library.editPreference(
                                    args.optString("old"),
                                    args.optString("text"),
                                    args.optString("candidate"),
                                    args.optString("scene"),
                                    args.optString("lang"),
                                    if (tc.styleOptIn) tc.styleConsent else -1L,
                                )
                                tc.main.post {
                                    tc.preparedVoice.clear()
                                    tc.meeting.reloadPreferences()
                                    tc.update()
                                }
                                if (args.optBoolean("details")) tc.library.preferenceDetails()
                                else jsonList(tc.library.preferences())
                            }
                        "suggest" ->
                            background(id) { tc.suggestStyle(args.getString("sample"), tc.lang) }
                        "prepare" -> {
                            check(tc.meeting.phase == "idle") { "invalid" }
                            val ticket = tc.preparedVoice.clear()
                            tc.update()
                            background(id) { tc.preparation(ticket).also { tc.update() } }
                        }
                        "confirmVoice" -> {
                            check(tc.meeting.phase == "idle") { "invalid" }
                            val draft = args.getString("draftId")
                            background(id) {
                                tc.preparedVoice.confirm(draft, tc.agent::renderVoice)
                                tc.update()
                                true
                            }
                        }
                        "clearVoice" -> {
                            check(tc.meeting.phase == "idle") { "invalid" }
                            tc.preparedVoice.clear()
                            tc.update()
                            reply(id)
                        }
                        "retry" -> {
                            tc.retryArchive()
                            reply(id)
                        }
                        "pending" ->
                            background(id) { tc.library.pending().count { it.text.isNotBlank() } }
                        else -> reply(id, error = "invalid")
                    }
                } catch (e: Exception) {
                    reply(id, error = tc.errorCode(e))
                }
            }
        }
    }

    private fun launchListening() {
        previewReport = null
        if (tc.meeting.phase == "idle") {
            tc.notice = ""
            playback.stop()
            startForegroundService(
                Intent(this, ListeningService::class.java)
                    .putExtra("denoise", denoiseNext)
                    .putExtra("keepAudio", keepNextAudio)
                    .putExtra("quoteTickets", quoteTickets)
            )
            denoiseNext = false
            keepNextAudio = false
            quoteTickets = emptyArray()
        }
    }

    override fun onRequestPermissionsResult(
        code: Int,
        permissions: Array<out String>,
        results: IntArray,
    ) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (
            code == 12 &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
        )
            launchListening()
        else if (code == 12) tc.message("micDenied")
    }

    private fun keyDialog() {
        val en = tc.settings.getString("ui", "zh") == "en"
        showKeySheet(en, tc.keys.configured()) { value ->
            runCatching {
                    tc.preparedVoice.clear()
                    tc.keys.save(value)
                    if (value.isNotBlank()) tc.retryArchive()
                    tc.update()
                }
                .onFailure { tc.message("operationFailed") }
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Handle hardware back for embedded dialogs")
    override fun onBackPressed() {
        web.evaluateJavascript(
            """(() => {
                const panels = document.querySelectorAll('dialog.tcSheet[open]');
                if (!panels.length) return false;
                panels[panels.length - 1].querySelector('.sheetClose').click();
                return true;
            })()"""
        ) { handled ->
            if (handled != "true" && !isFinishing && !isDestroyed) super.onBackPressed()
        }
    }

    @Deprecated("System file chooser")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == 16) {
            val snapshot = savingReport
            savingReport = null
            if (result != RESULT_OK) return
            val target = data?.data
            if (target?.scheme != "content" || snapshot == null) {
                tc.message("operationFailed")
                return
            }
            tc.io.execute {
                try {
                    requireNotNull(contentResolver.openOutputStream(target, "wt")).use {
                        it.write(snapshot.toByteArray(Charsets.UTF_8))
                    }
                    tc.message("diagnosticsSaved")
                } catch (_: Exception) {
                    tc.message("operationFailed")
                }
            }
            return
        }
        val uri = data?.data ?: return
        if (request != 15 || result != RESULT_OK) return
        tc.working++
        tc.update()
        tc.io.execute {
            try {
                importFile(uri)
                tc.main.post {
                    tc.documentRevision++
                    tc.notice = "imported"
                }
            } catch (e: Exception) {
                tc.message(tc.errorCode(e))
            } finally {
                tc.main.post {
                    tc.working--
                    tc.update()
                }
            }
        }
    }

    private fun importFile(uri: Uri) {
        val name =
            contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Document"
        val bytes =
            contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    require(out.size() + n <= 16 * 1024 * 1024) { "fileLarge" }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: error("fileType")
        tc.library.importDocument(bytes, name, contentResolver.getType(uri))
    }
}
