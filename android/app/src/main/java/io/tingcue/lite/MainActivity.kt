package io.tingcue.lite

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.webkit.*
import android.widget.EditText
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
        web.setOnApplyWindowInsetsListener { view, i ->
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
        setContentView(web)
        web.loadUrl("$origin/index.html")
        PDFBoxResourceLoader.init(applicationContext)
        tc.listener = {
            if (!isDestroyed)
                web.evaluateJavascript("window.dispatchEvent(new Event('tingcue-update'))", null)
        }
        tc.retryArchive()
    }

    private val playback = RecordingPlayback { tc.message("recordingFailed") }
    private var keepNextAudio = false

    override fun onStop() {
        playback.stop()
        tc.meeting.stopPreview()
        super.onStop()
    }

    override fun onDestroy() {
        tc.listener = null
        web.removeJavascriptInterface("TingCueNative")
        web.destroy()
        super.onDestroy()
    }

    private fun state(): JSONObject {
        val m = tc.meeting
        return obj(
            "phase" to m.phase,
            "listening" to m.listeningStatus(),
            "turnStatus" to m.turnStatus(),
            "recording" to m.recording,
            "recordingSamples" to m.recordingSamples,
            "partial" to m.partial,
            "cue" to m.cue,
            "delay" to m.delay,
            "refs" to jsonList(m.latestRefs.map { it.json() }),
            "lines" to jsonList(m.lines),
            "notice" to tc.notice,
            "key" to tc.keys.configured(),
            "ui" to tc.settings.getString("ui", "zh"),
            "lang" to tc.lang,
            "speechLang" to tc.speechLang,
            "cloudAsr" to tc.cloudAsr,
            "topic" to tc.topic,
            "scene" to tc.scene,
            "pinned" to tc.pinned,
            "revision" to tc.documentRevision,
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
                            report?.put(
                                "version",
                                packageManager.getPackageInfo(packageName, 0).versionName,
                            )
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
                            val edit = tc.settings.edit()
                            if (args.has("ui"))
                                edit.putString(
                                    "ui",
                                    if (args.getString("ui") == "en") "en" else "zh",
                                )
                            if (tc.meeting.phase == "idle") {
                                if (args.has("cloudAsr"))
                                    edit.putBoolean("cloudAsr", args.getBoolean("cloudAsr"))
                                if (args.optString("speechLang") in setOf("zh", "en"))
                                    edit.putString("speechLang", args.getString("speechLang"))
                                for (k in listOf("topic", "pinned", "lang", "scene")) if (
                                    args.has(k)
                                )
                                    edit.putString(k, args.getString(k).take(180))
                            }
                            edit.apply()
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
                            keepNextAudio = args.optBoolean("keepAudio", false)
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
                        "list" -> background(id) { tc.library.visibleDocuments() }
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
                                    tc.library.search(args.optString("q"), "").map { it.json() }
                                )
                            }
                        "delete" -> {
                            if (playback.id == args.getString("id")) playback.stop()
                            background(id) {
                                val doc = args.getString("id")
                                tc.library.delete(doc)
                                tc.main.post {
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
                        "prefs" -> background(id) { jsonList(tc.library.preferences()) }
                        "pref" ->
                            background(id) {
                                tc.library.editPreference(
                                    args.optString("old"),
                                    args.optString("text"),
                                )
                                jsonList(tc.library.preferences())
                            }
                        "suggest" ->
                            background(id) {
                                tc.agent.generate(
                                    "style",
                                    obj("sample" to args.getString("sample").take(2200)),
                                    tc.lang,
                                )
                            }
                        "prepare" -> background(id) { tc.preparation() }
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
                Intent(this, ListeningService::class.java).putExtra("keepAudio", keepNextAudio)
            )
            keepNextAudio = false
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
        val input =
            EditText(this).apply {
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                hint = "DeepSeek API Key"
            }
        val dialog =
            AlertDialog.Builder(this)
                .setTitle(if (en) "DeepSeek API key" else "配置 DeepSeek 密钥")
                .setView(input)
                .setPositiveButton(if (en) "Save" else "保存") { _, _ ->
                    val value = input.text.toString().trim()
                    if (value.isNotBlank())
                        runCatching {
                                tc.keys.save(value)
                                tc.retryArchive()
                                tc.update()
                            }
                            .onFailure { tc.message("operationFailed") }
                }
                .setNegativeButton(android.R.string.cancel, null)
        if (tc.keys.configured())
            dialog.setNeutralButton(if (en) "Remove key" else "移除密钥") { _, _ ->
                tc.keys.save("")
                tc.update()
            }
        dialog.show().window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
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
