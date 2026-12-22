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
    private var ownerPermission: Pair<Int, JSONObject>? = null
    private var imageRequest: Int? = null
    private var imageDraft: ImageKnowledge? = null
    private var fetching: Generation? = null
    private var refinement: Pair<String, Generation>? = null

    private fun cancelRefinement() {
        refinement?.second?.cancel()
        refinement = null
    }

    private var avatarRequest: Int? = null
    private var previewReport: DiagnosticArchive.Handle? = null
    private var savingReport: DiagnosticArchive.Handle? = null
    private var reportRequest = 0L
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
        PDFBoxResourceLoader.init(applicationContext)
        openLibrary()
    }

    private var ready = false

    private fun openLibrary() {
        tc.io.execute {
            var interrupted: EraseJournal.Job? = null
            val opened =
                runCatching {
                        interrupted = tc.eraseJournal.pending()
                        if (interrupted==null && tc.hasHermes)
                            tc.learningStored = tc.library.openStudy(tc.learningPort!=null)
                        if (interrupted == null && tc.styleConsent > 0)
                            tc.library.clearCandidates(tc.styleConsent)
                    }
                    .isSuccess
            tc.main.post {
                if (isDestroyed || isFinishing) return@post
                if (!opened) {
                    val en = tc.settings.getString("ui", "zh") == "en"
                    android.app.AlertDialog.Builder(this)
                        .setTitle(if (en) "Cannot open library" else "暂时无法打开知识库")
                        .setMessage(
                            if (en)
                                "Free up storage and retry. If this continues, keep your app data and contact support before reinstalling."
                            else "请检查手机剩余空间后重试。如果问题持续，请保留应用和数据，先联系支持。"
                        )
                        .setPositiveButton(if (en) "Retry" else "重试") { _, _ -> openLibrary() }
                        .setNegativeButton(if (en) "Close" else "退出") { _, _ -> finish() }
                        .setCancelable(false)
                        .show()
                    return@post
                }
                interrupted?.let {
                    resumeErase(it)
                    return@post
                }
                ready = true
                tc.erasing = false
                web.visibility = android.view.View.VISIBLE
                tc.listener = {
                    if (!isDestroyed)
                        web.evaluateJavascript(
                            "window.dispatchEvent(new Event('tingcue-update'))",
                            null,
                        )
                }
                web.loadUrl("$origin/index.html")
                tc.owner
                tc.meeting.pruneDiagnostics()
                tc.retryArchive()
                if(tc.learningStored || tc.learningPort!=null) tc.resumeStyles()
            }
        }
    }

    private val waveVersion = java.util.concurrent.atomic.AtomicLong()
    private val playback = RecordingPlayback { tc.message("recordingFailed") }
    private var testingBean = false
    private var testingMic = false
    @Volatile private var cancelBeanTest = false

    private fun beginBeanTest() {
        if (tc.erasing || tc.meeting.phase != "idle" || tc.startingMeeting || cancelBeanTest) {
            testingBean = false
            tc.update()
            return
        }
        val mic = testingMic
        tc.beanMonitor.begin(if (mic) "mic" else "tone")
        kotlin.concurrent.thread(name = "TingCue-bean-check") {
            val result =
                try {
                    val code = tc.beanKey.read()
                    if (mic)
                        checkBeanMic(applicationContext, code, tc.beanMonitor) { cancelBeanTest }
                    else testBean(applicationContext, code, tc.beanMonitor) { cancelBeanTest }
                } catch (e: Exception) {
                    tc.errorCode(e)
                }
            tc.main.post {
                testingBean = false
                if (cancelBeanTest || tc.erasing) tc.beanMonitor.clear()
                else {
                    tc.beanMonitor.finish(result)
                    BeanHistory(tc.settings).save(tc.beanMonitor, result)
                }
                if (!isDestroyed && !cancelBeanTest && !tc.erasing) tc.message(result)
                else tc.update()
            }
        }
    }

    private var beanNext = false
    private var repairNext = false
    private var awaitingInputPermission = false

    private fun inputPermissions(): List<String> =
        when {
            !beanNext -> listOf(Manifest.permission.RECORD_AUDIO)
            Build.VERSION.SDK_INT >= 31 ->
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private var denoiseNext = false
    private var localOnly = false
    private var keepNextAudio = false
    private var role = ""
    private var skipPersonal = false
    private var quoteTickets = emptyArray<String>()

    override fun onResume() {
        super.onResume()
        if (ready && !tc.erasing) tc.meeting.pruneDiagnostics()
    }

    override fun onStop() {
        if (testingBean && testingMic) cancelBeanTest = true
        if (ready) tc.owner.cancel()
        ownerPermission?.let { reply(it.first, error = "MIC_DENIED") }
        ownerPermission = null
        playback.stop()
        tc.meeting.stopPreview()
        super.onStop()
    }

    override fun onDestroy() {
        cancelBeanTest = true
        waveVersion.incrementAndGet()
        fetching?.cancel()
        tc.fileImport?.cancel()
        tc.listener = null
        cancelRefinement()
        imageDraft?.close()
        web.removeJavascriptInterface("TingCueNative")
        web.destroy()
        super.onDestroy()
    }

    private val appVersion by lazy { packageManager.getPackageInfo(packageName, 0).versionName }

    private fun state(): JSONObject {
        val m = tc.meeting
        return obj(
            "version" to appVersion,
            "memoryContract" to obj("schemaVersion" to MemoryContract.VERSION,
                "operations" to jsonList(if (tc.library.memory.enabled)
                    listOf("memory.manage","memory.review") else listOf("memory.manage"))),
            "memoryEpoch" to tc.library.memory.generation.get(),
            "personal" to true,
            "twinCenter" to true,
            "sourceDeletion" to true,
            "diagnosticHistory" to true,
            "styleReview" to true,
            "deliveryLab" to tc.deliveryLab,
            "learningLab" to (tc.learningPort!=null),
            "learningStored" to tc.learningStored,
            "imageImport" to true,
            "cloudOcr" to true,
            "scan" to tc.fileImport?.status(),
            "imageRefine" to true,
            "fileInsights" to true,
            "knowledgeHub" to true,
            "owner" to true,
            "meetingId" to m.meetingId,
            "recordOnly" to m.recordOnly,
            "beanPaired" to tc.beanKey.configured(),
            "beanManager" to true,
            "beanReconnect" to tc.settings.getBoolean("beanReconnect", true),
            "testingMic" to (testingBean && testingMic),
            "testingBean" to testingBean,
            "usingBean" to (m.phase != "idle" && m.usingBean),
            "organizer" to tc.reviews.state(),
            "cueTurn" to m.visibleTurn,
            "cueStatus" to m.cueStatus(),
            "cueIssue" to m.cueIssue(),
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
            "refs" to m.visibleRefs(),
            "lines" to jsonList(m.lines),
            "historyTrimmed" to m.historyTrimmed,
            "notice" to tc.notice.ifEmpty { m.turnNotice() },
            "key" to tc.keys.configured(),
            "ui" to tc.settings.getString("ui", "zh"),
            "lang" to tc.lang,
            "topic" to tc.topic,
            "scene" to tc.scene,
            "pinned" to tc.pinned,
            "revision" to tc.documentRevision,
            "usageRevision" to tc.usageRevision,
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

    private fun removeAudio(id: Int, doc: String, wholeMeeting: Boolean, job: () -> Any?) {
        tc.reviews.pause(doc)
        check(tc.removingAudio.add(doc)) { "BUSY" }
        if (playback.id == doc) playback.stop()
        waveVersion.incrementAndGet()
        val remove = {
            try {
                job()
            } finally {
                tc.main.post {
                    tc.removingAudio.remove(doc)
                    if (tc.reviews.latest == doc) tc.reviews.latest = null
                    tc.reviews.changed()
                }
            }
        }
        if (wholeMeeting) editContext(id, job = remove) else background(id, remove)
    }

    private fun evidence(id: Int, args: JSONObject) {
        val memory = tc.library.memory
        fun current(c: ProjectMemory.Citation) = !isDestroyed && !isFinishing &&
            !tc.erasing && c.generation == memory.generation.get()
        tc.io.execute {
            val c = runCatching { memory.citation(args) }.getOrNull()
            tc.main.post {
                if (c == null || !current(c)) {
                    reply(id,false)
                    return@post
                }
                val en = tc.settings.getString("ui","zh") == "en"
                val dialog = android.app.AlertDialog.Builder(this)
                    .setTitle(if (en) "Source excerpt" else "原文依据")
                    .setMessage(c.quote)
                    .setPositiveButton(if (en) "OK" else "确定") { _, _ ->
                        background(id) { memory.shown(c) }
                    }
                    .setOnCancelListener { reply(id,false) }
                if (c.audio != null) dialog.setNeutralButton(if (en) "Listen" else "回听") { _, _ ->
                    tc.io.execute {
                        val checked = runCatching { memory.citation(args) }.getOrNull()
                        val range = c.audio
                        val parts = if (checked == c) runCatching {
                            tc.library.parts(range.recordingId)
                        }.getOrNull() else null
                        tc.main.post {
                            if (parts.isNullOrEmpty() || !current(c) || tc.meeting.phase != "idle" ||
                                tc.startingMeeting || range.recordingId in tc.removingAudio) reply(id,false)
                            else {
                                playback.play(range.recordingId,parts,(range.startSample+15)/16,
                                    range.endSample/16) { current(c) && range.recordingId !in tc.removingAudio }
                                background(id) { memory.shown(c) }
                            }
                        }
                    }
                }
                val opened = dialog.show()
                fun watch() {
                    if (!opened.isShowing) return
                    if (!current(c)) opened.cancel() else tc.main.postDelayed({ watch() },100)
                }
                watch()
            }
        }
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

    // Drop pending playback and snapshots synchronously, before io can be queued behind other work.
    private fun editContext(id: Int, revoke: String? = null, job: () -> Any?) {
        tc.contextFence.begin()
        tc.interruptReview()
        tc.preparedVoice.clear()
        tc.meeting.reloadPreferences()
        if (revoke == "paused") tc.owner.matcher.clear()
        tc.update()
        background(id) {
            var success = false
            try {
                job().also { success = true }
            } finally {
                tc.main.post {
                    tc.contextFence.finish(revoke, success)
                    if (!tc.contextFence.blocked) tc.resumeStyles()
                    if (
                        success &&
                            !tc.contextFence.blocked &&
                            (revoke == "paused" || tc.owner.matcher.ticket() == null)
                    )
                        tc.owner.reset()
                    tc.documentRevision++
                    tc.meeting.reloadPreferences()
                    tc.update()
                }
            }
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun call(id: Int, method: String, payload: String) {
            tc.main.post {
                if (isDestroyed) return@post
                try {
                    check(!tc.erasing || method == "state") { "BUSY" }
                    val args = JSONObject(payload)
                    when (method) {
                        "state" -> reply(id, state())
                        "turn.saved" -> {
                            val meeting = args.getString("meeting")
                            val revision = tc.documentRevision
                            val after = args.getLong("after")
                            fun current() =
                                !tc.erasing &&
                                    meeting.isNotBlank() &&
                                    meeting == tc.meeting.meetingId &&
                                    revision == tc.documentRevision
                            check(current()) { "STALE" }
                            tc.io.execute {
                                val page = runCatching { tc.library.savedTurns(meeting, after) }
                                tc.main.post {
                                    if (!current()) reply(id, error = "STALE")
                                    else
                                        page.fold(
                                            { reply(id, it) },
                                            { reply(id, error = tc.errorCode(it)) },
                                        )
                                }
                            }
                        }
                        "turn.correct" ->
                            editContext(id) {
                                val meeting = args.getString("meeting")
                                val n = args.getLong("n")
                                // Read the committed text, including for idempotent retries. Post
                                // in
                                // database order so concurrent revisions cannot restore stale
                                // words.
                                synchronized(tc.library) {
                                    tc.library.correctSpeaker(args)
                                    val saved =
                                        tc.library
                                            .rows(
                                                """SELECT body,EXISTS(SELECT 1 FROM docs WHERE id=turns.meeting AND enabled=1)
                                            FROM turns WHERE meeting=? AND n=? AND role='room'""",
                                                meeting,
                                                n.toString(),
                                            ) {
                                                it.getText(0) to (it.getLong(1) == 1L)
                                            }
                                            .singleOrNull() ?: error("SOURCE_GONE")
                                    tc.main.post {
                                        if (!saved.second && tc.pinned == meeting)
                                            tc.settings.edit().remove("pinned").apply()
                                        tc.meeting.sourceCorrected(meeting, n, saved.first)
                                    }
                                    true
                                }
                            }
                        "turn.learn" -> {
                            // Bind the user's request to the permissions at dispatch, not
                            // those of a later opt-in while it waits on the I/O executor.
                            val consent = tc.styleConsent
                            val version = tc.contextFence.version
                            check(tc.styleOptIn && !tc.contextFence.blocked) { "BUSY" }
                            background(id) {
                                check(tc.keys.configured()) { "noKey" }
                                val queued =
                                    synchronized(tc.library) {
                                        check(
                                            tc.styleOptIn &&
                                                tc.styleConsent == consent &&
                                                tc.contextFence.current(version) &&
                                                !tc.contextFence.blocked &&
                                                tc.meeting.phase == "idle" &&
                                                !tc.library.allowed("paused")
                                        ) {
                                            "BUSY"
                                        }
                                        tc.library.queueConfirmedTurn(
                                            args.getString("meeting"),
                                            args.getLong("n"),
                                            args.getLong("revision"),
                                            consent,
                                        )
                                    }
                                if (queued) tc.main.post { tc.resumeStyles() }
                                queued
                            }
                        }
                        "hermes.board", "hermes.preview", "hermes.queue",
                        "hermes.search", "hermes.rebuild", "hermes.mirror" ->
                            background(id) { tc.hermesCall(method,args) }
                        "hermes.review", "hermes.feedback", "hermes.options",
                        "hermes.withdraw", "hermes.reset" -> {
                            val revoke = when(method) {
                                "hermes.feedback" -> args.optString("rating")=="wrong"
                                "hermes.review" -> args.optString("action") in setOf("forget","pause")
                                else -> true
                            }
                            if(revoke) editContext(id) { tc.hermesCall(method,args) }
                            else background(id) { tc.hermesCall(method,args) }
                        }
                        "experience.list", "experience.preview", "experience.queue",
                        "experience.trail", "experience.choices", "experience.feedback",
                        "experience.review", "experience.cancel" ->
                            background(id) { tc.experienceCall(method, args) }
                        "memory.board" -> {
                            val memory = tc.library.memory
                            tc.io.execute {
                                val gen = memory.generation.get()
                                val board = runCatching { memory.board() }.getOrNull()
                                tc.main.post {
                                    if (board == null || gen != memory.generation.get() || tc.erasing)
                                        reply(id, error = "STALE")
                                    else reply(id, board)
                                }
                            }
                        }
                        "memory.evidence" -> evidence(id,args)
                        "memory.create", "memory.rename", "memory.enable", "memory.select",
                        "memory.review", "memory.extract", "memory.revoke", "memory.move" -> {
                            check(!tc.startingMeeting && tc.meeting.phase == "idle" ||
                                method == "memory.revoke" ||
                                method == "memory.enable" && args.opt("enabled") == false ||
                                method == "memory.review" && args.opt("action") in setOf("disable","revoke")) { "BUSY" }
                            playback.stop()
                            editContext(id) { tc.library.memory.command(method,args) }
                        }
                        "memory.list" -> background(id) { tc.library.memories() }
                        "memory.apply" ->
                            editContext(id) {
                                synchronized(tc.library) {
                                    if (args.optString("action") == "accept")
                                        check(tc.styleOptIn) { "STALE" }
                                    tc.library.applyMemory(
                                        args,
                                        if (tc.styleOptIn) tc.styleConsent else -1L,
                                    )
                                }
                            }
                        "learning.summary" ->
                            background(id) {
                                tc.library.learningSummary(
                                    if (tc.styleOptIn) tc.styleConsent else -1L
                                )
                            }
                        "learning.history" ->
                            background(id) {
                                tc.library.history(
                                    args.optLong("before", Long.MAX_VALUE),
                                    if (tc.styleOptIn) tc.styleConsent else -1L,
                                )
                            }
                        "owner.status" -> background(id) { tc.owner.status() }
                        "owner.start" -> {
                            check(args.optBoolean("localOnly") && ownerPermission == null) {
                                "BUSY"
                            }
                            if (
                                checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                                    PackageManager.PERMISSION_GRANTED
                            ) {
                                ownerPermission = id to args
                                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 17)
                            } else beginEnrollment(id, args)
                        }
                        "owner.cancel" -> {
                            tc.owner.cancel(args.getString("opId"))
                            reply(id, true)
                        }
                        "owner.commit" -> background(id) { tc.owner.commit(args.getString("opId")) }
                        "owner.erasePreview" ->
                            background(id) { tc.eraseTickets.preview("voiceHistory") }
                        "owner.delete",
                        "owner.pause",
                        "owner.resume" -> {
                            if (method == "owner.delete") check(args.optBoolean("confirmed"))
                            if (method == "owner.delete" && args.optBoolean("clearHistory")) {
                                erase(id, args.put("scope", "voiceHistory"))
                            } else {
                                if (method != "owner.resume") tc.owner.matcher.clear()
                                background(id) { tc.owner.change(method.substringAfter(".")) }
                            }
                        }
                        "personal.get" -> background(id) { tc.personal.get() }
                        "personal.center" ->
                            background(id) {
                                tc.library.twinCenter(
                                    if (tc.styleOptIn) tc.styleConsent else -1L,
                                    tc.deliveryLab,
                                )
                            }
                        "personal.rateCue" -> background(id) { tc.library.rateCue(args) }
                        "personal.stats" -> background(id) { tc.library.usage() }
                        "personal.storage" ->
                            background(id) {
                                val storage = tc.personal.storage()
                                if (args.has("scope"))
                                    storage.put(
                                        "erase",
                                        tc.eraseTickets.preview(args.getString("scope")),
                                    )
                                storage
                            }
                        "personal.erase" -> {
                            require(
                                args.getString("scope") in setOf("profile", "all", "recordings")
                            )
                            erase(id, args)
                        }
                        "personal.save",
                        "personal.consent" -> {
                            val feature = args.optString("feature")
                            val revoke =
                                feature.takeIf {
                                    method == "personal.consent" &&
                                        args.getBoolean("enabled") == (it == "paused")
                                }
                            editContext(id, revoke) {
                                tc.personal.save(args, method == "personal.consent")
                            }
                        }
                        "personal.avatar" -> {
                            check(avatarRequest == null) { "BUSY" }
                            startActivityForResult(
                                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                    type = "image/*"
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                                },
                                19,
                            )
                            avatarRequest = id
                        }
                        "tip.visible" -> {
                            val m = tc.meeting
                            val meeting = args.getString("meeting")
                            val turn = args.getInt("turn")
                            if (
                                m.meetingId == meeting &&
                                    m.visibleTurn == turn &&
                                    turn > 0 &&
                                    m.cue.isNotBlank() &&
                                    web.isShown
                            )
                                background(id) {
                                    tc.library.tipVisible(meeting, turn)
                                    tc.main.post {
                                        if (m.phase == "idle" || m.meetingId != meeting)
                                            tc.usageChanged()
                                    }
                                    true
                                }
                            else reply(id, false)
                        }
                        "diagnostics.list",
                        "diagnostics",
                        "clearDiagnostics" -> {
                            check(tc.meeting.phase == "idle") { "BUSY" }
                            val fetch = method == "diagnostics"
                            val clear = method == "clearDiagnostics"
                            if (clear || fetch) {
                                reportRequest++
                                previewReport = null
                            }
                            val ticket = reportRequest
                            if (clear) {
                                tc.meeting.clearDiagnostics()
                                savingReport = null
                            }
                            tc.meeting.runDiagnosticJob {
                                val result = runCatching {
                                    when {
                                        clear -> {
                                            tc.diagnosticsArchive.clear()
                                            true
                                        }
                                        fetch ->
                                            tc.diagnosticsArchive.preview(args.optString("batch"))
                                        else -> tc.diagnosticsArchive.list()
                                    }
                                }
                                tc.main.post {
                                    if (result.isFailure) reply(id, error = "operationFailed")
                                    else if (fetch) {
                                        if (
                                            ticket != reportRequest ||
                                                tc.erasing ||
                                                tc.meeting.phase != "idle"
                                        ) {
                                            reply(id, error = "STALE")
                                        } else {
                                            val snapshot =
                                                result.getOrNull() as? DiagnosticArchive.Preview
                                            val value =
                                                snapshot?.let {
                                                    runCatching { JSONObject(it.json) }.getOrNull()
                                                }
                                            if (value != null) previewReport = snapshot.handle
                                            reply(id, value)
                                        }
                                    } else reply(id, result.getOrNull())
                                }
                            }
                        }
                        "exportDiagnostics" -> {
                            check(tc.meeting.phase == "idle" && savingReport == null) { "BUSY" }
                            savingReport =
                                previewReport?.takeIf { it.batch == args.optString("batch") }
                                    ?: error("STALE")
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
                            if (
                                tc.hasHermes &&
                                    args.has("styleOptIn") &&
                                    (tc.meeting.phase == "idle" || !args.getBoolean("styleOptIn"))
                            ) {
                                check(!tc.revokingLearning) { "BUSY" }
                                val enabled = args.getBoolean("styleOptIn")
                                edit.putBoolean("styleOptIn", enabled)
                                if (!enabled) {
                                    val next = tc.styleConsent + 1
                                    edit.putLong("styleConsent", next)
                                    clearBefore = next
                                }
                            }
                            if (tc.meeting.phase == "idle") {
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
                            if (clearBefore != null) {
                                // Persist the revocation before acknowledging it. A crash during
                                // cleanup is recovered from this same epoch on the next open.
                                tc.revokingLearning = true
                                val before = clearBefore
                                tc.io.execute {
                                    val saved = runCatching { edit.commit() }.getOrDefault(false)
                                    val cleared =
                                        runCatching {
                                                tc.library.clearCandidates(before, record = true)
                                            }
                                            .isSuccess
                                    tc.main.post {
                                        tc.revokingLearning = false
                                        tc.documentRevision++
                                        if (saved && cleared) reply(id, state())
                                        else reply(id, error = "operationFailed")
                                        tc.update()
                                    }
                                }
                                tc.update()
                                return@post
                            }
                            edit.apply()
                            reply(id, state())
                            tc.update()
                        }
                        "bean.status" -> reply(id, tc.beanMonitor.snapshot().also {
                            if (it.optString("state") == "idle" && tc.beanKey.configured())
                                it.put("history", BeanHistory(tc.settings).read())
                        })
                        "bean.clearHistory" -> {
                            check(tc.meeting.phase == "idle" && !testingBean && !tc.startingMeeting) { "BUSY" }
                            BeanHistory(tc.settings).clear()
                            tc.beanMonitor.clear()
                            reply(id)
                        }
                        "bean.reconnect" -> {
                            check(
                                tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting &&
                                    !testingBean &&
                                    !awaitingInputPermission
                            ) {
                                "BUSY"
                            }
                            tc.settings
                                .edit()
                                .putBoolean("beanReconnect", args.getBoolean("enabled"))
                                .apply()
                            reply(id)
                            tc.update()
                        }
                        "bean.cancel" -> {
                            if (testingBean) cancelBeanTest = true
                            reply(id)
                        }
                        "testBean",
                        "bean.mic" -> {
                            check(
                                !testingBean &&
                                    !awaitingInputPermission &&
                                    tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting
                            ) {
                                "BUSY"
                            }
                            check(tc.beanKey.configured()) { "beanPair" }
                            beanNext = true
                            testingMic = method == "bean.mic"
                            testingBean = true
                            cancelBeanTest = false
                            tc.beanMonitor.clear()
                            tc.notice = ""
                            try {
                                val perms = inputPermissions()
                                if (perms.isEmpty()) beginBeanTest()
                                else requestPermissions(perms.toTypedArray(), 18)
                            } catch (e: Exception) {
                                testingBean = false
                                throw e
                            }
                            reply(id)
                            tc.update()
                        }
                        "beanKey" -> {
                            check(!testingBean) { "BUSY" }
                            check(
                                tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting &&
                                    !awaitingInputPermission
                            ) {
                                "BUSY"
                            }
                            showKeySheet(
                                tc.settings.getString("ui", "zh") == "en",
                                tc.beanKey.configured(),
                                bean = true,
                            ) { value ->
                                if (!tc.erasing && tc.meeting.phase == "idle") {
                                    runCatching {
                                            tc.beanKey.save(value)
                                            BeanHistory(tc.settings).clear()
                                            tc.beanMonitor.clear()
                                        }
                                        .onFailure { tc.message("beanPair") }
                                    tc.update()
                                }
                            }
                            reply(id)
                        }
                        "key" -> {
                            check(tc.meeting.phase == "idle") { "BUSY" }
                            keyDialog()
                            reply(id)
                        }
                        "dismiss" -> {
                            if (tc.notice.isEmpty()) tc.meeting.dismissTurnNotice()
                            else tc.notice = ""
                            reply(id)
                            tc.update()
                        }
                        "previewVoice" -> {
                            check(
                                !tc.owner.busy && !tc.startingMeeting && ownerPermission == null
                            ) {
                                "BUSY"
                            }
                            tc.meeting.preview()
                            reply(id)
                        }
                        "start" -> {
                            check(
                                !testingBean &&
                                    !awaitingInputPermission &&
                                    tc.meeting.phase == "idle"
                            ) {
                                "BUSY"
                            }
                            beanNext = args.optBoolean("bean")
                            if (beanNext) check(tc.beanKey.configured()) { "beanPair" }
                            fetching?.cancel()
                            tc.fileImport?.cancel()
                            cancelRefinement()
                            imageDraft?.close()
                            imageDraft = null
                            check(
                                !tc.owner.busy && !tc.startingMeeting && ownerPermission == null
                            ) {
                                "BUSY"
                            }
                            waveVersion.incrementAndGet()
                            role = args.optString("temporaryRole").trim().take(120)
                            skipPersonal = args.optBoolean("skipPersonal")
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
                            localOnly = args.optBoolean("recordOnly", false)
                            repairNext = args.optBoolean("repair", false)
                            check(!repairNext || (beanNext && localOnly && tc.settings.getBoolean("beanReconnect", true))) { "beanMode" }
                            if (!localOnly && !tc.keys.configured()) error("noKey")
                            val perms = inputPermissions().toMutableList()
                            if (perms.isNotEmpty()) {
                                if (Build.VERSION.SDK_INT >= 33)
                                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                                awaitingInputPermission = true
                                try {
                                    requestPermissions(perms.toTypedArray(), 12)
                                } catch (e: Exception) {
                                    awaitingInputPermission = false
                                    throw e
                                }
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
                            val meeting = args.getString("id")
                            check(meeting !in tc.removingAudio) { "BUSY" }
                            val preview = args.optBoolean("preview")
                            val ticket =
                                if (preview) waveVersion.get() else waveVersion.incrementAndGet()
                            tc.io.execute {
                                val wave =
                                    runCatching {
                                            RecordingWaveform.load(
                                                tc.library.parts(meeting),
                                                preview,
                                            ) {
                                                ticket != waveVersion.get()
                                            }
                                        }
                                        .getOrNull()
                                tc.main.post {
                                    reply(id, wave.takeIf { ticket == waveVersion.get() })
                                }
                            }
                        }
                        "closeWaveform" -> {
                            waveVersion.incrementAndGet()
                            reply(id)
                        }
                        "playRecording" -> {
                            check(
                                !tc.owner.busy && !tc.startingMeeting && ownerPermission == null
                            ) {
                                "BUSY"
                            }
                            check(tc.meeting.phase == "idle")
                            val meeting = args.getString("id")
                            check(meeting !in tc.removingAudio) { "BUSY" }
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
                            removeAudio(id, meeting, wholeMeeting = false) {
                                tc.library.deleteAudio(meeting)
                                tc.main.post {
                                    tc.meeting.audioRemoved(meeting)
                                    tc.documentRevision++
                                    tc.update()
                                }
                                true
                            }
                        }
                        "read" ->
                            background(id) {
                                tc.library
                                    .readMeeting(args.getString("id"))
                                    ?.put(
                                        "personalPaused",
                                        tc.contextFence.blocked || tc.library.allowed("paused"),
                                    )
                            }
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
                            editContext(id) {
                                val doc = args.getString("id")
                                val enabled = args.getBoolean("enabled")
                                tc.library.revise(
                                    doc,
                                    args.getLong("updated"),
                                    args.getString("project"),
                                    enabled,
                                    if (args.has("text")) args.getString("text") else null,
                                    if (args.has("imageTitle")) args.getString("imageTitle")
                                    else null,
                                )
                                tc.main.post {
                                    if (!enabled && doc == tc.pinned)
                                        tc.settings.edit().remove("pinned").apply()
                                    tc.meeting.invalidateSource(doc)
                                }
                                true
                            }
                        "delete.preview" ->
                            background(id) {
                                tc.sourceDeletion.preview(args.getString("id"), tc.pinned)
                            }
                        "delete" -> {
                            val doc = args.getString("id")
                            check(
                                args.optBoolean("confirmed") && args.optString("token").isNotEmpty()
                            ) {
                                "STALE"
                            }
                            removeAudio(id, doc, wholeMeeting = true) {
                                val complete =
                                    tc.sourceDeletion.remove(
                                        doc,
                                        args.getString("token"),
                                        tc.pinned,
                                    )
                                tc.main.post {
                                    if (doc == tc.meeting.meetingId) {
                                        previewReport = null
                                        savingReport = null
                                    }
                                    tc.meeting.sourceRemoved(doc)
                                    tc.meeting.sourceRemoved("rec-" + doc)
                                    if (doc == tc.pinned || tc.pinned == "rec-" + doc)
                                        tc.settings.edit().remove("pinned").apply()
                                    if (!complete) tc.message("recordingFailed")
                                }
                                obj("audioPending" to !complete)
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
                        "file.insights.save" -> {
                            check(
                                tc.meeting.phase == "idle" && !tc.startingMeeting && !tc.owner.busy
                            ) {
                                "BUSY"
                            }
                            val doc = args.getString("id")
                            editContext(id) {
                                FileInsights.save(
                                        tc.library,
                                        doc,
                                        args.getLong("updated"),
                                        args.getJSONArray("items"),
                                    )
                                    .also { tc.main.post { tc.meeting.invalidateSource(doc) } }
                            }
                        }
                        "file.insights.cancel",
                        "image.refine.cancel" -> {
                            if (refinement?.first == args.getString("ticket")) cancelRefinement()
                            reply(id, true)
                        }
                        "file.insights.extract",
                        "image.refine" -> {
                            check(
                                tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting &&
                                    !tc.owner.busy &&
                                    refinement == null
                            ) {
                                "BUSY"
                            }
                            check(tc.keys.configured()) { "noKey" }
                            val token = Generation()
                            val lang = tc.lang
                            refinement = args.getString("ticket") to token
                            background(id) {
                                try {
                                    if (method == "file.insights.extract")
                                        FileInsights.extract(
                                                tc.library,
                                                args.getString("id"),
                                                args.getLong("updated"),
                                                args.getInt("batch"),
                                                args.getBoolean("confirmed"),
                                                lang,
                                                token,
                                                tc.agent::readKnowledge,
                                            )
                                            .toJson()
                                    else
                                        ImageDistillation.fromSaved(
                                            tc.library,
                                            args.getString("id"),
                                            args.getLong("updated"),
                                            args.getBoolean("confirmed"),
                                            lang,
                                            token,
                                            tc.agent::readKnowledge,
                                        )
                                } finally {
                                    tc.main.post {
                                        if (refinement?.second === token) refinement = null
                                    }
                                }
                            }
                        }
                        "image.pick" -> {
                            check(
                                imageRequest == null &&
                                    tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting &&
                                    !tc.owner.busy
                            ) {
                                "BUSY"
                            }
                            startActivityForResult(
                                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                    type = "image/*"
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    putExtra(
                                        Intent.EXTRA_MIME_TYPES,
                                        arrayOf("image/jpeg", "image/png", "image/webp"),
                                    )
                                },
                                20,
                            )
                            imageRequest = id
                        }
                        "image.discard" -> {
                            if (imageDraft?.id == args.getString("ticket")) {
                                imageDraft?.close()
                                imageDraft = null
                            }
                            reply(id, true)
                        }
                        "image.ocr",
                        "image.analyze",
                        "image.save" -> {
                            check(
                                tc.meeting.phase == "idle" && !tc.startingMeeting && !tc.owner.busy
                            ) {
                                "BUSY"
                            }
                            val draft =
                                imageDraft?.takeIf { it.id == args.getString("ticket") }
                                    ?: error("STALE")
                            if (method == "image.ocr") {
                                check(tc.keys.configured()) { "noKey" }
                                background(id) {
                                    draft.recognize(
                                        args.optBoolean("confirmed"),
                                        tc.agent::recognizePage,
                                    )
                                }
                            } else if (method == "image.analyze") {
                                check(tc.keys.configured()) { "noKey" }
                                background(id) {
                                    draft.analyze(
                                        args.getBoolean("confirmed"),
                                        tc.lang,
                                        tc.agent::readKnowledge,
                                    )
                                }
                            } else {
                                background(id) {
                                    draft
                                        .save(
                                            tc.library,
                                            args.getString("title"),
                                            args.getString("text"),
                                            args.optString("project"),
                                        )
                                        .also {
                                            tc.main.post {
                                                if (imageDraft === draft) imageDraft = null
                                                tc.documentRevision++
                                                tc.update()
                                            }
                                        }
                                }
                            }
                        }
                        "import.confirm" -> {
                            val progress = tc.fileImport ?: error("STALE")
                            check(tc.keys.configured()) { "noKey" }
                            check(
                                tc.meeting.phase == "idle" && !tc.startingMeeting && !tc.owner.busy
                            ) {
                                "BUSY"
                            }
                            progress.confirm(args.getString("ticket"), args.optBoolean("confirmed"))
                            reply(id)
                        }
                        "import.cancel" -> {
                            fetching?.cancel()
                            tc.fileImport?.cancel()
                            tc.update()
                            reply(id)
                        }
                        "review.list" -> background(id) { tc.reviews.store.list() }
                        "review.defaults" -> {
                            tc.reviews.configure(args)
                            reply(id, true)
                        }
                        "review.start" -> {
                            tc.reviews.start(
                                args.getString("id"),
                                args.optString("ticket"),
                                args,
                                args.optBoolean("confirmed"),
                            )
                            reply(id, true)
                        }
                        "review.pause" -> {
                            tc.reviews.pause(args.getString("id"))
                            reply(id, true)
                        }
                        "review.draft" ->
                            background(id) {
                                tc.reviews.store.draft(
                                    args.getString("id"),
                                    args.getString("ticket"),
                                )
                            }
                        "review.discard" ->
                            background(id) {
                                check(args.optBoolean("confirmed")) { "invalid" }
                                tc.reviews.store
                                    .discard(args.getString("id"), args.getString("ticket"))
                                    .also { tc.main.post { tc.reviews.changed() } }
                            }
                        "review.save" -> {
                            check(
                                tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting &&
                                    args.optBoolean("confirmed")
                            ) {
                                "BUSY"
                            }
                            editContext(id) {
                                tc.reviews.store
                                    .save(args.getString("id"), args.getString("ticket"), args)
                                    .also { tc.main.post { tc.reviews.changed() } }
                            }
                        }
                        "knowledge.graph" -> background(id) { FileInsights.graph(tc.library) }
                        "link.cancel" -> {
                            fetching?.cancel()
                            reply(id)
                        }
                        "link.import" -> {
                            check(
                                tc.working == 0 &&
                                    tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting &&
                                    fetching == null
                            ) {
                                "BUSY"
                            }
                            check(args.optBoolean("confirmed")) { "invalid" }
                            val url = args.getString("url")
                            val project = args.optString("project")
                            val token = Generation()
                            fetching = token
                            tc.working++
                            tc.update()
                            background(id) {
                                try {
                                    val article =
                                        try {
                                            WebArticle.fetch(url, token)
                                        } catch (e: Exception) {
                                            error(
                                                if (token.cancelled) "importCancelled"
                                                else if (
                                                    e.message in listOf("noText", "linkInvalid")
                                                )
                                                    e.message!!
                                                else "linkFailed"
                                            )
                                        }
                                    check(!token.cancelled) { "importCancelled" }
                                    val doc = "web-" + Library.fileId(article.text.toByteArray())
                                    tc.library.addDocument(
                                        doc,
                                        article.title,
                                        "file",
                                        listOf(article.text),
                                        project,
                                    )
                                } finally {
                                    tc.main.post {
                                        fetching = null
                                        tc.working--
                                        tc.documentRevision++
                                        tc.update()
                                    }
                                }
                            }
                        }
                        "media.pick",
                        "import" -> {
                            check(
                                tc.fileImport == null &&
                                    tc.meeting.phase == "idle" &&
                                    !tc.startingMeeting
                            ) {
                                "BUSY"
                            }
                            startActivityForResult(
                                Intent(Intent.ACTION_OPEN_DOCUMENT)
                                    .setType("*/*")
                                    .putExtra(
                                        Intent.EXTRA_MIME_TYPES,
                                        if (args.optBoolean("data"))
                                            (dataTypes +
                                                    setOf(
                                                        "text/plain",
                                                        "application/octet-stream",
                                                        "application/vnd.ms-excel",
                                                    ))
                                                .toTypedArray()
                                        else if (method == "media.pick")
                                            arrayOf("video/*", "audio/*")
                                        else
                                            arrayOf(
                                                *dataTypes.toTypedArray(),
                                                "text/plain",
                                                "application/pdf",
                                                "application/octet-stream",
                                                *markdownTypes.toTypedArray(),
                                            ),
                                    )
                                    .addCategory(Intent.CATEGORY_OPENABLE),
                                if (method == "media.pick") 21 else 15,
                            )
                            reply(id)
                        }
                        "candidates" ->
                            background(id) {
                                if (tc.styleOptIn) tc.library.reviewableStyles(tc.styleConsent)
                                else org.json.JSONArray()
                            }
                        "dismissCandidate" ->
                            background(id) {
                                check(tc.styleOptIn) { "STALE" }
                                val result = tc.library.ignoreStyle(args, tc.styleConsent)
                                tc.main.post {
                                    tc.documentRevision++
                                    tc.update()
                                }
                                result
                            }
                        "pref.check" ->
                            background(id) {
                                jsonList(tc.library.styleConflicts(args).map { it.describe() })
                            }
                        "pref.control" -> editContext(id) { tc.library.controlPreference(args) }
                        "prefs" ->
                            background(id) {
                                if (args.optBoolean("details")) tc.library.preferenceDetails()
                                else jsonList(tc.library.preferences())
                            }
                        "pref" ->
                            editContext(id) {
                                tc.library.updatePreference(
                                    args,
                                    if (tc.styleOptIn) tc.styleConsent else -1L,
                                )
                                if (args.optBoolean("details")) tc.library.preferenceDetails()
                                else jsonList(tc.library.preferences())
                            }
                        "suggest" ->
                            background(id) { tc.suggestStyle(args.getString("sample"), tc.lang) }
                        "prepare" -> {
                            check(tc.meeting.phase == "idle") { "invalid" }
                            val ticket = tc.preparedVoice.clear()
                            val revision = tc.contextFence.version
                            tc.update()
                            background(id) {
                                tc.preparation(ticket, args.optBoolean("skipPersonal"), revision)
                                    .also { tc.update() }
                            }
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

    private fun erase(id: Int, args: JSONObject) {
        val scope = args.getString("scope")
        check(
            args.getBoolean("confirmed") &&
                !testingBean &&
                tc.meeting.phase == "idle" &&
                !tc.startingMeeting &&
                !tc.revokingLearning &&
                tc.working == 0 &&
                !tc.owner.busy &&
                ownerPermission == null
        ) {
            "BUSY"
        }
        tc.erasing = true
        tc.interruptReview()
        tc.reviews.reset()
        cancelRefinement()
        playback.stop()
        waveVersion.incrementAndGet()
        tc.meeting.stopPreview()
        tc.io.execute {
            var accepted = false
            val result = runCatching {
                tc.eraseJournal.begin(
                    tc.eraseTickets,
                    scope,
                    args.getString("token"),
                    tc.styleConsent + 1,
                )
                accepted = true
                tc.finishErase()
            }
            tc.main.post {
                if (accepted) {
                    previewReport = null
                    savingReport = null
                    if (scope == "recordings") tc.meeting.audioRemoved()
                    if (scope != "recordings") {
                        role = ""
                        quoteTickets = emptyArray()
                        tc.meeting.clearPersonalCache()
                    }
                }
                if (accepted && result.isFailure) {
                    // A partial erase must not expose the previous profile or start another job.
                    if (!isDestroyed && !isFinishing) openLibrary()
                    return@post
                }
                if (accepted && scope == "all") return@post
                tc.erasing = false
                if (accepted) tc.documentRevision++
                if (accepted && tc.hasHermes) tc.resumeStyles()
                result.fold({ reply(id, true) }, { reply(id, error = tc.errorCode(it)) })
                tc.update()
            }
        }
    }

    private fun resumeErase(job: EraseJournal.Job) {
        ready = false
        tc.erasing = true
        tc.listener = null
        web.visibility = android.view.View.INVISIBLE
        val en = tc.settings.getString("ui", "zh") == "en"
        val scope =
            when (job.scope) {
                "recordings" -> if (en) "Recordings" else "全部录音"
                "voiceHistory" -> if (en) "Voice profile and speaker history" else "声纹与历史标注"
                "profile" -> if (en) "Personal profile" else "个人档案"
                else -> if (en) "All local data" else "全部本机数据"
            }
        val remaining =
            when (job.step) {
                EraseJournal.Step.RECORDINGS -> if (en) "Recording files" else "录音文件"
                EraseJournal.Step.CONSENT -> if (en) "Learning permissions" else "学习授权"
                EraseJournal.Step.VOICE -> if (en) "Voice profile" else "声纹与密钥"
                EraseJournal.Step.SPEAKER_HISTORY ->
                    if (en) "Speaker labels and learned preferences" else "发言人标注与衍生习惯"
                EraseJournal.Step.PROFILE -> if (en) "Profile and memory" else "个人档案和记忆"
                EraseJournal.Step.AVATAR -> if (en) "Profile photo" else "头像文件"
                EraseJournal.Step.CREDENTIALS -> if (en) "Model credentials" else "模型密钥"
                EraseJournal.Step.APP_DATA -> if (en) "App data" else "应用数据"
            }
        android.app.AlertDialog.Builder(this)
            .setTitle(if (en) "Cleanup unfinished" else "清理尚未完成")
            .setMessage(
                if (en) "Scope: $scope. Resume from $remaining. Free up space if needed."
                else "原清理范围为$scope。将从“$remaining”继续，空间不足时请先释放空间。"
            )
            .setCancelable(false)
            .setNegativeButton(if (en) "Close" else "退出") { _, _ -> finish() }
            .setPositiveButton(if (en) "Resume cleanup" else "继续清理") { _, _ ->
                tc.io.execute {
                    val result = runCatching { tc.finishErase() }
                    tc.main.post {
                        if (isDestroyed || isFinishing) return@post
                        if (result.isSuccess && job.scope == "all") return@post
                        if (result.isSuccess && job.scope != "recordings")
                            tc.meeting.clearPersonalCache()
                        openLibrary()
                    }
                }
            }
            .show()
    }

    private fun beginEnrollment(id: Int, args: JSONObject) {
        check(playback.id == null && !tc.startingMeeting && !isFinishing && !isDestroyed) { "BUSY" }
        tc.owner.start(args.getString("opId"), args.getInt("segment"))
        reply(id, true)
    }

    private fun launchListening() {
        if (tc.erasing || tc.owner.busy || tc.startingMeeting) {
            tc.message("busy")
            return
        }
        reportRequest++
        previewReport = null
        savingReport = null
        if (tc.meeting.phase == "idle") {
            tc.notice = ""
            playback.stop()
            tc.startingMeeting = true
            try {
                startForegroundService(
                    Intent(this, ListeningService::class.java)
                        .putExtra("skipPersonal", skipPersonal)
                        .putExtra("role", role)
                        .putExtra("bean", beanNext)
                        .putExtra("repair", repairNext)
                        .putExtra("denoise", denoiseNext)
                        .putExtra("recordOnly", localOnly)
                        .putExtra("keepAudio", keepNextAudio)
                        .putExtra("quoteTickets", quoteTickets)
                )
            } catch (e: Exception) {
                tc.startingMeeting = false
                tc.resumeStyles()
                throw e
            }
            role = ""
            skipPersonal = false
            denoiseNext = false
            localOnly = false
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
        if (code == 17) {
            val (id, args) = ownerPermission ?: return
            ownerPermission = null
            if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED)
                reply(id, error = "MIC_DENIED")
            else
                try {
                    beginEnrollment(id, args)
                } catch (e: Exception) {
                    reply(id, error = tc.errorCode(e))
                }
            return
        }
        if (code == 18 && testingBean) {
            if (inputPermissions().isEmpty()) beginBeanTest()
            else {
                testingBean = false
                tc.message("beanPermission")
            }
            return
        }
        if (code == 12 && awaitingInputPermission) {
            awaitingInputPermission = false
            if (inputPermissions().isEmpty()) launchListening()
            else tc.message(if (beanNext) "beanPermission" else "micDenied")
        }
    }

    private fun keyDialog() {
        val en = tc.settings.getString("ui", "zh") == "en"
        showKeySheet(en, tc.keys.configured()) { value ->
            runCatching {
                    tc.preparedVoice.clear()
                    tc.reviews.reset()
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
        if (request == 20) {
            val id = imageRequest ?: return
            val uri = data?.data
            if (result != RESULT_OK || uri == null) {
                imageRequest = null
                reply(id)
                return
            }
            tc.io.execute {
                val draft = runCatching {
                    require(uri.scheme == "content") { "imageType" }
                    contentResolver.openInputStream(uri)?.use { ImageKnowledge.read(it) }
                        ?: error("imageType")
                }
                tc.main.post {
                    imageRequest = null
                    if (isDestroyed || isFinishing || tc.erasing) {
                        draft.getOrNull()?.close()
                        return@post
                    }
                    draft.fold(
                        { item ->
                            imageDraft?.close()
                            imageDraft = item
                            reply(id, obj("ticket" to item.id, "preview" to item.preview))
                        },
                        { err -> reply(id, error = tc.errorCode(err)) },
                    )
                }
            }
            return
        }
        if (request == 19) {
            val id = avatarRequest ?: return
            avatarRequest = null
            val uri = data?.data
            if (result != RESULT_OK || uri == null) reply(id)
            else background(id) { tc.personal.crop(uri) }
            return
        }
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
                    val payload = tc.diagnosticsArchive.export(snapshot)
                    requireNotNull(contentResolver.openOutputStream(target, "wt")).use {
                        check(
                            !tc.erasing &&
                                tc.diagnosticsArchive.preview(snapshot.batch)?.handle == snapshot
                        )
                        it.write(payload)
                    }
                    tc.message("diagnosticsSaved")
                } catch (_: Exception) {
                    tc.message("operationFailed")
                }
            }
            return
        }
        val uri = data?.data ?: return
        if (request !in listOf(15, 21) || result != RESULT_OK) return
        if (
            tc.fileImport != null || tc.meeting.phase != "idle" || tc.startingMeeting || tc.erasing
        ) {
            tc.message("BUSY")
            return
        }
        val progress = FileImport(tc.agent::recognizePage) { tc.update() }
        tc.fileImport = progress
        tc.notice = ""
        tc.working++
        tc.update()
        tc.io.execute {
            try {
                if (request == 21) importMedia(uri, progress) else importFile(uri, progress)
                tc.main.post {
                    tc.documentRevision++
                    tc.notice = progress.notice
                }
            } catch (e: Exception) {
                tc.message(tc.errorCode(e))
            } finally {
                tc.main.post {
                    tc.fileImport = null
                    tc.working--
                    tc.update()
                }
            }
        }
    }

    private fun importMedia(uri: Uri, progress: FileImport) {
        require(uri.scheme == "content") { "mediaFailed" }
        val name =
            contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Media"
        val text =
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { fd ->
                    MediaTranscript.read(
                        fd.fileDescriptor,
                        fd.startOffset,
                        fd.declaredLength,
                        progress,
                        tc.agent::transcribeMedia,
                    )
                } ?: error("mediaFailed")
            } catch (e: Exception) {
                if (tc.errorCode(e) == "operationFailed") error("mediaFailed")
                throw e
            }
        progress.beforeSave()
        val doc = "media-" + Library.fileId(text.toByteArray())
        if (tc.library.document(doc) != null) progress.notice = "fileExists"
        else tc.library.addDocument(doc, name, "file", listOf(text))
    }

    private fun importFile(uri: Uri, progress: FileImport) {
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
        tc.library.importDocument(bytes, name, contentResolver.getType(uri), progress)
    }
}
