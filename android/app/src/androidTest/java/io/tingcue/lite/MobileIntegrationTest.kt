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
                    { data ->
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
                    { accepted, _, action ->
                        if (action == TurnAction.NOTE || action == TurnAction.REPLY)
                            result.add(accepted)
                    },
                )
            append("项目预赛", byteArrayOf(1))
            append("", byteArrayOf(2))
            append("第三句", byteArrayOf(3))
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
    fun failedScreeningResolvesTheDraftAndKeepsItOutOfTheArchive() {
        val name = "qa-screening-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = java.util.concurrent.Executor { it.run() }
            val session = db.start("", "zh")
            val transcript = CloudTranscript(db, session, inline, inline, inline, { "" }, {})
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
    fun quietMandarinSurvivesTheMicrophoneGateAndFinalFlush() {
        val original =
            instrumentation.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val input = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val quiet = ShortArray(input.remaining()) { (input.get().toInt() / 20).toShort() }
        val partials = mutableListOf<String>()
        val turns = mutableListOf<String>()
        val capture =
            Capture(
                ctx,
                object : CaptureEvents {
                    override fun ready() {}

                    override fun onset() {}

                    override fun partial(text: String) {
                        partials.add(text)
                    }

                    override fun candidate(text: String) {}

                    override fun resume() {}

                    override fun final(
                        text: String,
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray?,
                        range: LongRange,
                    ) {
                        assertNull("Offline mode must not retain an upload buffer", pcm)
                        turns.add(text)
                    }
                },
            )
        val model = Capture.recognizer(ctx)
        try {
            fun replay(audio: ShortArray) {
                var offset = 0
                capture.process(model) { block ->
                    val n = minOf(block.size, audio.size - offset)
                    audio.copyInto(block, 0, offset, offset + n)
                    offset += n
                    n
                }
            }
            replay(ShortArray(32000))
            assertTrue(turns.isEmpty())
            replay(quiet)
            val text = turns.joinToString("")
            assertTrue("No incremental text before final", partials.isNotEmpty())
            assertTrue("Lost quiet words: $text", "预算" in text && "保留" in text && "功能" in text)
        } finally {
            model.release()
        }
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

                override fun partial(text: String) {}

                override fun candidate(text: String) {}

                override fun resume() {}

                override fun final(
                    text: String,
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray?,
                    range: LongRange,
                ) {
                    turns.add(requireNotNull(pcm))
                }
            }
        val capture = Capture(ctx, events, cloudAsr = true)
        val model = Capture.recognizer(ctx)
        try {
            fun replay(audio: ShortArray) {
                var offset = 0
                capture.process(model) { block ->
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
                    val samples =
                        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    (0 until samples.limit()).maxOf { kotlin.math.abs(samples.get(it).toInt()) }
                }
            assertEquals("Upload must preserve original microphone levels", peak, uploadedPeak)
        } finally {
            model.release()
        }
    }

    @Test
    fun bundledModelDecodesActualMandarinPcm() {
        val model = Capture.recognizer(ctx)
        val stream = model.createStream()
        try {
            val bytes =
                instrumentation.context.assets.open("budget-question.pcm").use { it.readBytes() }
            val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var interim = false
            while (shorts.hasRemaining()) {
                val samples = FloatArray(minOf(1280, shorts.remaining())) { shorts.get() / 32768f }
                stream.acceptWaveform(samples, 16000)
                while (model.isReady(stream)) model.decode(stream)
                if (shorts.remaining() > 1600 && model.getResult(stream).text.isNotBlank())
                    interim = true
            }
            stream.acceptWaveform(FloatArray(6400), 16000)
            stream.inputFinished()
            while (model.isReady(stream)) model.decode(stream)
            val text = model.getResult(stream).text
            assertTrue("No partial transcript", interim)
            assertTrue("Unexpected transcript: $text", text.contains("预算") || text.contains("功能"))
        } finally {
            stream.release()
            model.release()
        }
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
