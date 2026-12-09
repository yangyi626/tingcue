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
        } finally {
            keyFile.delete()
            keys.save("")
        }
    }

    @Test
    fun compareThirtyMobileCuesWhenRequested() {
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
                        "previous" to "",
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
            assertEquals(30, output.length())
        } finally {
            file.delete()
            keys.save("")
        }
    }
}
