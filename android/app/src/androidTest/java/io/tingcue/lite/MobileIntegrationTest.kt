package io.tingcue.lite

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MobileIntegrationTest {
    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private val ctx
        get() = instrumentation.targetContext

    @Test
    fun knowledgeAndMemorySurviveRestart() {
        val name = "test-" + UUID.randomUUID() + ".db"
        val fact = "预算减半时保留蓝鹭离线验票，推迟推荐页。"
        val style = "我习惯先讲结论。"
        var library = Library(ctx, name)
        try {
            assertTrue(library.search("预算减半", "").isEmpty())
            library.addDocument("fixture", "周会", "file", listOf("第一段", fact))
            library.addDocument("fixture", "周会", "file", listOf(fact))
            library.editPreference("", style)
            library.close()
            library = Library(ctx, name)
            assertEquals(1, library.documents().length())
            val hit = library.search("预算减半保留什么功能？", "").first()
            assertEquals(2, hit.page)
            assertEquals(fact, hit.text)
            assertEquals(listOf(style), library.preferences())
            val id = library.start("试点", "zh")
            library.line(id, "room", "周五开会")
            library.line(id, "coach", "建议周六")
            library.finish(id)
            assertEquals("周五开会", library.pending().single().text)
            library.delete("fixture")
            assertTrue(library.search("预算", "").isEmpty())
            library.editPreference(style, "")
            assertTrue(library.preferences().isEmpty())
        } finally {
            library.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun recentDecisionSurvivesRepeatedOlderQuestions() {
        val name = "test-" + UUID.randomUUID() + ".db"
        val library = Library(ctx, name)
        try {
            val q = "预算减少一半你建议先保留什么功能"
            repeat(8) { library.addDocument("old-$it", "预算", "meeting", listOf("$q？会议 $it 尚未决定。")) }
            library.addDocument("decided", "试点", "meeting", listOf("本轮预算减半时保留离线验票功能。"))
            assertTrue(library.search(q, "预算").any { it.id == "decided" })
        } finally {
            library.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun importRealPdfAndUtf8Text() {
        PDFBoxResourceLoader.init(ctx)
        val name = "test-" + UUID.randomUUID() + ".db"
        val library = Library(ctx, name)
        try {
            val bytes = ByteArrayOutputStream()
            PDDocument().use { pdf ->
                for (text in listOf("Phase one", "Birch violet budget")) {
                    val page = PDPage()
                    pdf.addPage(page)
                    PDPageContentStream(pdf, page).use {
                        it.beginText()
                        it.setFont(PDType1Font.HELVETICA, 12f)
                        it.newLineAtOffset(25f, 600f)
                        it.showText(text)
                        it.endText()
                    }
                }
                pdf.save(bytes)
            }
            library.importDocument(bytes.toByteArray(), "Budget.pdf", "application/pdf")
            val hit = library.search("Birch violet", "").single()
            assertEquals(2, hit.page)
            assertTrue(hit.text.contains("Birch violet budget"))
            val data = "复核地点设在海棠门店".toByteArray()
            repeat(2) { library.importDocument(data, "复核.txt", "text/plain") }
            assertEquals(2, library.documents().length())
            assertEquals("复核.txt", library.search("海棠", "").first().title)
        } finally {
            library.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun archiveUsesCorrectedRowsInOrderAndKeepsOfflineDrafts() {
        val name = "qa-asr-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val jobs = mutableListOf<Runnable>()
            val inline = java.util.concurrent.Executor { it.run() }
            val session = db.start("", "zh")
            var archives = 0
            val result = mutableListOf<String?>()
            val transcript =
                CloudTranscript(
                    db,
                    session,
                    inline,
                    java.util.concurrent.Executor { jobs.add(it) },
                    inline,
                    { data, _ ->
                        when (data[0].toInt()) {
                            1 -> "项目预算减半"
                            2 -> "保留验票功能"
                            else -> throw java.io.IOException("timeout")
                        }
                    },
                    { archives++ },
                )
            fun append(text: String, data: ByteArray?) =
                transcript.appendRoom(
                    text,
                    data,
                    null,
                    { if (it == "旁桌聊天") TurnAction.BACKGROUND else TurnAction.NOTE },
                    { fail("Unexpected screening failure") },
                    resolved = { accepted, _, action ->
                        if (action == TurnAction.NOTE || action == TurnAction.REPLY)
                            result.add(accepted)
                    },
                )
            append("项目预赛", byteArrayOf(1, 0))
            append("", byteArrayOf(2, 0))
            append("第三句", byteArrayOf(3, 0))
            append("仅本机", null)
            append("旁桌聊天", null)
            append("嗯嗯", null)
            transcript.close()
            jobs.drop(3).reversed().forEach { it.run() }
            jobs[2].run()
            jobs[1].run()
            assertTrue(db.pending().isEmpty())
            jobs[0].run()
            assertEquals(1, archives)
            assertEquals(listOf("项目预算减半", "保留验票功能", "第三句", "仅本机"), result)
            assertEquals("项目预算减半\n保留验票功能\n第三句\n仅本机", db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun earlyTransportFailureRetriesTheFullTurnOnlyOnce() {
        val name = "qa-early-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = java.util.concurrent.Executor { it.run() }
            val session = db.start("", "zh")
            val pcm = byteArrayOf(1, 0, 2, 0, 4, 0)
            var calls = 0
            var reports = 0
            val log = TurnDiagnostics(true, false)
            val transcript =
                CloudTranscript(
                    db,
                    session,
                    inline,
                    inline,
                    inline,
                    { raw, _ ->
                        calls++
                        assertArrayEquals(pcm, raw)
                        if (calls == 2) throw java.net.SocketException("connection reset")
                        "决定周五交初稿"
                    },
                    {},
                )
            fun runOne(i: Int, failure: Exception): org.json.JSONObject {
                val call = okhttp3.OkHttpClient().newCall(
                    okhttp3.Request.Builder().url("https://example.invalid/").build()
                )
                val early = EarlyTranscript(inline) { _, token ->
                    token.timing.callStart(call)
                    throw failure
                }
                early.frame(3200, 48000, true) { pcm }
                val ticket = requireNotNull(early.take(false))
                assertFalse(ticket.canRetry(failure, ticket.queued + 1201))
                val trace = log.capture(i, 16000, 0, false, 420)
                transcript.appendRoom(
                    "",
                    pcm,
                    null,
                    { TurnAction.NOTE },
                    { reports++ },
                    ticket,
                    trace.metrics,
                ) { value, cloud, action ->
                    trace.screened(action, value.length, cloud, true, 1000)
                }
                return trace.json()
            }
            val ok = runOne(1, java.net.SocketException("private endpoint"))
            assertEquals(2, ok.getJSONObject("requests").getInt("asr"))
            assertEquals("NETWORK", ok.getJSONObject("failures").getString("earlyAsr"))
            assertFalse(ok.toString().contains("private"))
            assertEquals(0, reports)
            val failed = runOne(2, java.io.EOFException())
            assertEquals(2, failed.getJSONObject("requests").getInt("asr"))
            assertEquals("NETWORK", failed.getJSONObject("failures").getString("asr"))
            for ((idx, code) in listOf("balance", "keyDenied", "busy").withIndex()) {
                assertEquals(
                    1,
                    runOne(3 + idx, java.io.IOException(code))
                        .getJSONObject("requests")
                        .getInt("asr"),
                )
            }
            assertEquals(2, calls)
            assertEquals(4, reports)
            transcript.close()
            assertEquals("决定周五交初稿", db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun cloudFailuresStayWithTheirTurnAndDoNotBlockTheNext() {
        val name = "qa-failure-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val session = db.start("", "zh")
            val inline = java.util.concurrent.Executor { it.run() }
            var saturated = true
            val network =
                java.util.concurrent.Executor {
                    if (saturated) throw java.util.concurrent.RejectedExecutionException()
                    it.run()
                }
            val transcript =
                CloudTranscript(
                    db,
                    session,
                    inline,
                    network,
                    inline,
                    { raw, _ ->
                        when (raw.first().toInt()) {
                            2 -> throw java.net.UnknownHostException("private")
                            3 -> ""
                            4 -> "private"
                            else -> "已决定周五提交"
                        }
                    },
                    {},
                )
            val report = TurnDiagnostics(true, false)
            fun runTurn(i: Int): org.json.JSONObject {
                val trace = report.capture(i, 16000, 0, false, 420)
                trace.transcribing()
                transcript.appendRoom(
                    "",
                    byteArrayOf(i.toByte(), 0),
                    null,
                    {
                        trace.transcribed()
                        if (it == "private") throw java.net.SocketTimeoutException("private")
                        TurnAction.NOTE
                    },
                    {
                        if (it == "cloudAsrFailed") trace.transcriptionFailed()
                        else trace.screenFailed(it == "filterTimeout")
                    },
                    metrics = trace.metrics,
                ) { text, corrected, decision ->
                    trace.screened(decision, text.length, corrected, false, 500)
                }
                return trace.json()
            }
            val full = runTurn(1)
            assertEquals("ASR_FAILED", full.getString("result"))
            assertEquals("QUEUE_FULL", full.getJSONObject("failures").getString("asr"))
            assertEquals(0, full.getJSONObject("requests").length())
            saturated = false
            val offline = runTurn(2)
            assertEquals("ASR_FAILED", offline.getString("result"))
            assertEquals("NETWORK", offline.getJSONObject("failures").getString("asr"))
            assertEquals(1, offline.getJSONObject("requests").getInt("asr"))
            assertEquals("NO_TEXT", runTurn(3).getString("result"))
            val timeout = runTurn(4)
            assertEquals("SCREEN_TIMEOUT", timeout.getString("result"))
            assertEquals("TIMEOUT", timeout.getJSONObject("failures").getString("screen"))
            val recovered = runTurn(5)
            assertEquals("NOTE", recovered.getString("result"))
            assertEquals(0, recovered.getJSONObject("failures").length())
            transcript.close()
            assertEquals("已决定周五提交", db.pending().single().text)
            assertFalse(report.report().toString().contains("private"))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun slowScreeningDoesNotBlockRecognitionOrApproveDisputedMoney() {
        val name = "qa-ordered-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val worker = java.util.concurrent.Executor { it.run() }
            val screens = mutableListOf<Runnable>()
            val meeting = db.start("", "zh")
            var calls = 0
            val transcript =
                CloudTranscript(
                    db,
                    meeting,
                    worker,
                    worker,
                    worker,
                    { _, _ ->
                        when (++calls) {
                            1 -> "预算只有2万，保留什么？"
                            2 -> "预算只有一半，保留什么？"
                            else -> "已改到周五"
                        }
                    },
                    {},
                    java.util.concurrent.Executor { screens.add(it) },
                )
            val results = mutableListOf<String>()
            val verdicts = mutableListOf<Int>()
            repeat(2) { index ->
                transcript.appendRoom(
                    "",
                    byteArrayOf(2, 0),
                    null,
                    { TurnAction.NOTE },
                    { fail("network") },
                    liveTurn = index,
                ) { text, _, _ ->
                    verdicts.add(index)
                    results.add(text)
                }
            }
            assertEquals(3, calls)
            transcript.close()
            screens[1].run()
            assertEquals(listOf("已改到周五"), results)
            assertTrue(db.pending().isEmpty())
            assertEquals(listOf(1), verdicts)
            screens[0].run()
            assertEquals(listOf(1, 0), verdicts)
            assertTrue(results.last().contains(BudgetCheck.unknown))
            assertEquals("已改到周五", results.first())
            assertEquals(results.reversed().joinToString("\n"), db.pending().single().text)
            assertFalse(db.pending().single().text.contains("2万"))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun reopenedInputKeepsTheFragmentVisibleButOutOfTheArchive() {
        val name = "qa-gap-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = java.util.concurrent.Executor { it.run() }
            val session = db.start("", "zh")
            val log = TurnDiagnostics(true, true)
            log.restart(InputRecovery.DIGITAL_SILENCE, 3320L * 16, 3000L * 16)
            val clipped = log.crossesInputGap(3160L * 16 until 5040L * 16)
            assertTrue(clipped)
            assertFalse(log.crossesInputGap(0L until 3160L * 16))
            assertFalse(log.crossesInputGap(5100L * 16 until 8010L * 16))
            assertEquals(TurnAction.DROP, TurnAction.DROP.afterInputGap(clipped))
            assertEquals(TurnAction.BACKGROUND, TurnAction.BACKGROUND.afterInputGap(clipped))
            assertEquals(TurnAction.PARTIAL, TurnAction.NOTE.afterInputGap(clipped))
            // Reopen at 2400 ms. The retained pre-roll started one block later,
            // and the transcriber lost the entire condition before the question.
            val reopened = TurnDiagnostics(true, true)
            reopened.restart(InputRecovery.DIGITAL_SILENCE, 2400L * 16, 2000L * 16)
            val missedLead = reopened.crossesInputGap(2440L * 16 until 5080L * 16)
            assertTrue(missedLead)
            assertFalse(reopened.crossesInputGap(0L until 2400L * 16))
            assertFalse(reopened.crossesInputGap(2560L * 16 until 5200L * 16))
            assertFalse(reopened.crossesInputGap(2440L * 16 until 2440L * 16))
            val bank = VoiceContext()
            bank.observe(floatArrayOf(1f), TurnAction.PARTIAL)
            assertFalse(bank.hasReference())
            val transcript =
                CloudTranscript(db, session, inline, inline, inline, { _, _ -> "" }, {})
            val resolved = mutableListOf<Pair<String, TurnAction>>()
            fun append(n: Int, text: String, loss: Boolean) {
                transcript.appendRoom(
                    text,
                    null,
                    null,
                    { TurnAction.REPLY.afterInputGap(loss) },
                    { fail() },
                    liveTurn = n,
                ) { value, _, action ->
                    resolved.add(value to action)
                }
            }
            append(1, "偏保留什么功能？", clipped)
            append(2, "你建议先保留什么功能？", missedLead)
            append(3, "周五几点交稿？", false)
            transcript.close()
            assertEquals(
                listOf(
                    "偏保留什么功能？" to TurnAction.PARTIAL,
                    "你建议先保留什么功能？" to TurnAction.PARTIAL,
                    "周五几点交稿？" to TurnAction.REPLY,
                ),
                resolved,
            )
            assertEquals("周五几点交稿？", db.pending().single().text)
            log.decoderGap(1000, 10000)
            assertTrue(log.crossesInputGap(11000L..12500L))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun failedScreeningResolvesTheDraftAndKeepsItOutOfTheArchive() {
        val name = "qa-screening-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = java.util.concurrent.Executor { it.run() }
            val session = db.start("", "zh")
            val transcript =
                CloudTranscript(db, session, inline, inline, inline, { _, _ -> "" }, {})
            var failure: String? = null
            val resolved = mutableListOf<TurnAction>()
            fun append(text: String, classify: (String) -> TurnAction) =
                transcript.appendRoom(text, null, null, classify, { failure = it }) { _, _, action
                    ->
                    resolved.add(action)
                }
            append("网络超时") { throw java.net.SocketTimeoutException() }
            assertEquals("filterTimeout", failure)
            append("第一句") { throw java.io.IOException("keyDenied") }
            append("嗯") { error("Filler does not require classification") }
            append("已决定周五提交") { TurnAction.NOTE }
            transcript.close()
            assertEquals("keyDenied", failure)
            assertEquals(
                listOf(TurnAction.DROP, TurnAction.DROP, TurnAction.DROP, TurnAction.NOTE),
                resolved,
            )
            assertEquals("已决定周五提交", db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun speakerHintsNeedEvidenceAndResetBetweenMeetings() {
        val context = VoiceContext()
        val v = floatArrayOf(1f, 0f)
        assertEquals("unknown", context.hint(v))
        context.observe(v, TurnAction.DROP)
        assertEquals("unknown", context.hint(v))
        context.observe(v, TurnAction.BACKGROUND)
        assertEquals("similar_to_recent_background_voice", context.hint(v))
        context.observe(v, TurnAction.NOTE)
        assertEquals("unknown", context.hint(v))
        assertEquals("unknown", VoiceContext().hint(v))
        val bytes =
            instrumentation.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val encoder = VoiceEncoder(ctx.assets)
        assertNull(encoder.encode(bytes.copyOf(6000)))
        val sample = requireNotNull(encoder.encode(bytes))
        val fresh = VoiceContext()
        fresh.observe(sample, TurnAction.REPLY)
        assertEquals("similar_to_recent_meeting_voice", fresh.hint(encoder.encode(bytes)))
    }

    @Test
    fun cloudGateRejectsContinuousHumAndKeepsUnamplifiedSpeech() {
        val data = instrumentation.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val source = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val speech = ShortArray(source.remaining()) { (source.get().toInt() / 8).toShort() }
        val hum =
            ShortArray(16000 * 8) {
                (390 * kotlin.math.sin(2 * Math.PI * 180 * it / 16000)).toInt().toShort()
            }
        val turns = mutableListOf<ByteArray>()
        val events =
            object : CaptureEvents {
                override fun ready() {}

                override fun onset() {}

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    turns.add(pcm)
                }
            }
        val capture = Capture(ctx, events)
        fun replay(audio: ShortArray) {
            var offset = 0
            capture.process { block ->
                val n = minOf(block.size, audio.size - offset)
                audio.copyInto(block, 0, offset, offset + n)
                offset += n
                n
            }
        }
        replay(hum)
        assertTrue("Steady hum triggered cloud upload", turns.isEmpty())
        replay(speech + ShortArray(16000))
        assertTrue("Quiet question was missed", turns.isNotEmpty())
        val peak = speech.maxOf { kotlin.math.abs(it.toInt()) }
        val uploadedPeak =
            turns.maxOf { pcm ->
                val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                (0 until samples.limit()).maxOf { kotlin.math.abs(samples.get(it).toInt()) }
            }
        assertEquals("Upload must preserve original microphone levels", peak, uploadedPeak)
    }

    @Test
    fun uncertainAmountStillAllowsAClarifyingQuestion() {
        val file = File(ctx.cacheDir, "qa-uncertain-key")
        assumeTrue("Optional on-device real provider test", file.isFile)
        val keys = Credentials(ctx, "qa-uncertain")
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            val question = BudgetCheck.checked("计算万这接有一个案子你觉得应该保留什么功", "预算只有1万了，你觉得应该保留什么功能？")
            val choice =
                agent.generate(
                    "relevance",
                    obj("utterance" to question, "topic" to "预算", "previous" to ""),
                    "zh",
                )
            assertEquals("REPLY", choice)
            val answer =
                agent.generate(
                    "cue",
                    obj(
                        "question" to question,
                        "scene" to "discussion",
                        "topic" to "预算",
                        "references" to
                            jsonList(listOf(Source("fixture", "试点", "预算减半时保留蓝鹭离线验票。", 1, 0).json())),
                    ),
                    "zh",
                )
            assertTrue(
                answer,
                answer.contains("预算") || answer.contains("金额") || answer.contains("经费"),
            )
            assertFalse(answer, Regex("减半|一半|[0-9万亿]|验票").containsMatchIn(answer))
            android.util.Log.i("BudgetTest", "$choice $answer")
        } finally {
            file.delete()
            keys.save("")
        }
    }

    @Test
    fun realDeepSeekUsesLocalFactAndPreferenceWhenTestKeyProvided() {
        val keyFile = File(ctx.cacheDir, "qa-model-key")
        assumeTrue("Optional on-device real provider test", keyFile.isFile)
        val keys = Credentials(ctx, "qa-model")
        try {
            keys.save(keyFile.readText().trim())
            keyFile.delete()
            val fact = Source("fixture", "试点", "预算减半时保留蓝鹭离线验票，推迟推荐页。", 1, 0)
            val answer =
                Agent(keys)
                    .generate(
                        "cue",
                        obj(
                            "question" to "预算减半先保什么？",
                            "scene" to "briefing",
                            "preferences" to jsonList(listOf("用「我的建议是」开头。")),
                            "references" to jsonList(listOf(fact.json())),
                        ),
                        "zh",
                    )
            assertTrue(answer, answer.contains("离线验票"))
            assertTrue(answer, answer.contains("我的建议是"))
            val agent = Agent(keys)
            val checks =
                listOf(
                    "今晚外卖要不要点奶茶？" to "DROP|BACKGROUND",
                    "欢迎来到直播间，点关注领优惠券" to "BACKGROUND",
                    "先给离线验票留预算" to "NOTE",
                    "减半。" to "NOTE",
                    "小王，请你汇报本轮预算。" to "NOTE",
                    "预算减半，你建议先保留哪个功能？" to "REPLY",
                )
            for ((utterance, expected) in checks) {
                val context =
                    obj("topic" to "验票项目预算", "previous" to "本次试点预算要削减多少？", "utterance" to utterance)
                val action = agent.generate("relevance", context, "zh")
                assertTrue("$utterance -> $action", action in expected.split('|'))
            }
        } finally {
            keyFile.delete()
            keys.save("")
        }
    }

    @Test
    fun compareMobileCuesWhenRequested() {
        val file = File(ctx.cacheDir, "qa-comparison-key")
        assumeTrue("Optional mobile model comparison", file.isFile)
        val keys = Credentials(ctx, "qa-comparison")
        val output = org.json.JSONArray()
        try {
            keys.save(file.readText().trim())
            file.delete()
            val fixtures =
                org.json.JSONArray(
                    instrumentation.context.assets.open("cue-cases.json").bufferedReader().use {
                        it.readText()
                    }
                )
            val agent = Agent(keys)
            for (i in 0 until fixtures.length()) {
                val f = fixtures.getJSONObject(i)
                val refs =
                    if (f.getString("note").isEmpty()) emptyList()
                    else listOf(Source("fixture", "Meeting note", f.getString("note"), 1, 0).json())
                val input =
                    obj(
                        "question" to f.getString("question"),
                        "scene" to f.getString("scene"),
                        "previous" to f.optString("previous"),
                        "references" to jsonList(refs),
                        "preferences" to
                            jsonList(listOf(f.getString("style")).filter { it.isNotBlank() }),
                    )
                val start = android.os.SystemClock.elapsedRealtime()
                val reply =
                    runCatching { agent.generate("cue", input, f.getString("lang")) }
                        .getOrDefault("")
                output.put(
                    obj(
                        "id" to f.getInt("id"),
                        "reply" to reply,
                        "elapsedMs" to android.os.SystemClock.elapsedRealtime() - start,
                    )
                )
            }
            File(ctx.cacheDir, "qa-comparison-results.json").writeText(output.toString())
            assertEquals(fixtures.length(), output.length())
            for (i in 0 until fixtures.length()) {
                val f = fixtures.getJSONObject(i)
                if (!f.has("previous")) continue
                val reply = output.getJSONObject(i).getString("reply")
                val spoken = reply.split(Regex("[。！？!?]")).first()
                val forbidden = f.optJSONArray("forbidden")
                if (forbidden != null) {
                    for (term in 0 until forbidden.length()) {
                        assertFalse(
                            "Unsupported detail in $reply",
                            reply.contains(forbidden.getString(term)),
                        )
                    }
                }
                val expected = f.getString("expected").split('|')
                assertTrue("Case ${f.getInt("id")}: $reply", expected.any { spoken.contains(it) })
            }
        } finally {
            file.delete()
            keys.save("")
        }
    }
}
