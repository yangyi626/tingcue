// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import java.io.ByteArrayOutputStream
import java.util.UUID
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CloudOcrTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "ocr-${UUID.randomUUID()}.db"
    private val db = Library(ctx, name)

    @After
    fun clean() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun sheet(): Bitmap {
        val image = Bitmap.createBitmap(1200, 480, Bitmap.Config.ARGB_8888)
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 56f
            }
        Canvas(image).apply {
            drawColor(Color.WHITE)
            drawText("项目预算和交付时间", 60f, 116f, paint)
            drawText("本周五完成验收", 60f, 235f, paint)
            drawText("Budget 7500 USD", 60f, 350f, paint)
        }
        return image
    }

    private fun pdf(vararg types: String): ByteArray {
        PDFBoxResourceLoader.init(ctx)
        val bytes = ByteArrayOutputStream()
        PDDocument().use { pdf ->
            for (type in types) {
                val page = PDPage()
                pdf.addPage(page)
                PDPageContentStream(pdf, page).use { out ->
                    if (type == "cover" || type == "number") {
                        out.beginText()
                        out.setFont(PDType1Font.HELVETICA, 16f)
                        out.newLineAtOffset(48f, 50f)
                        out.showText(if (type == "cover") "Annual plan" else "2")
                        out.endText()
                    }
                    if (type == "scan" || type == "number") {
                        val image = sheet()
                        out.drawImage(
                            LosslessFactory.createFromImage(pdf, image),
                            56f,
                            410f,
                            500f,
                            200f,
                        )
                        image.recycle()
                    }
                }
            }
            pdf.save(bytes)
        }
        return bytes.toByteArray()
    }

    private val recognized = "项目预算和交付时间\n本周五完成验收\nBudget 7500 USD"

    private fun approved(send: (ByteArray, Generation) -> String): FileImport {
        lateinit var progress: FileImport
        progress =
            FileImport(send) {
                progress
                    .status()
                    ?.optString("ticket")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { progress.confirm(it, true) }
            }
        return progress
    }

    private fun checkContent(text: String) {
        assertTrue(text, "项目预算" in text)
        assertTrue(text, "交付时间" in text)
        assertTrue(text, "Budget" in text && "7500" in text && "USD" in text)
    }

    @Test
    fun imageRequiresConsentAndOnlyEditedTextIsSaved() {
        val jpg = ByteArrayOutputStream()
        val image = sheet()
        image.compress(Bitmap.CompressFormat.PNG, 100, jpg)
        image.recycle()
        val draft = ImageKnowledge.read(jpg.toByteArray().inputStream())
        assertEquals(
            "invalid",
            runCatching { draft.recognize(false) { _, _ -> error("sent") } }
                .exceptionOrNull()
                ?.message,
        )
        val preview =
            draft.recognize(true) { bytes, _ ->
                assertEquals(0xff, bytes.first().toInt() and 255)
                recognized
            }
        checkContent(preview.getString("text"))
        assertNull(db.document(draft.id))
        val id = draft.save(db, "验收", "周五交付", "蓝鹭")
        assertEquals("周五交付", db.document(id)!!.getString("text"))
        assertTrue(db.search("Budget", "").isEmpty())
        assertTrue(runCatching { draft.recognize(true) { _, _ -> recognized } }.isFailure)
    }

    @Test
    fun mixedDocumentRetainsOriginalPageAndOffset() {
        val bytes = pdf("cover", "number", "blank")
        val scanned = mutableListOf<Int>()
        lateinit var progress: FileImport
        progress = approved { bytes, _ ->
            assertTrue(bytes.size > 200)
            scanned.add(progress.page)
            if (progress.page == 2) recognized else ""
        }
        val id = db.importDocument(bytes, "mixed.pdf", null, progress)
        val body = db.document(id)!!.getString("text")
        assertTrue(body.startsWith("Annual plan"))
        assertEquals(listOf(2, 3), scanned)
        assertEquals("ocrPartial", progress.notice)
        checkContent(body)
        val hit = db.search("项目预算", "").first()
        assertEquals(2, hit.page)
        assertTrue(body.startsWith(hit.text, hit.offset))
        val repeat = FileImport { fail("duplicate OCR") }
        assertEquals(id, db.importDocument(bytes, "mixed.pdf", null, repeat))
        assertEquals("fileExists", repeat.notice)
    }

    @Test
    fun scanOnlyCanBeCitedByKnowledgeExtraction() {
        val progress = approved { _, _ -> recognized }
        val id = db.importDocument(pdf("scan"), "scan.pdf", "application/pdf", progress)
        assertEquals("ocrImported", progress.notice)
        val doc = db.document(id)!!
        val version = doc.getLong("updated")
        val statement = "Delivery plan"
        val items =
            FileInsights.extract(db, id, version, 0, true, "en", Generation()) { request, _ ->
                assertTrue(request.toString().contains("7500"))
                assertFalse(request.toString().contains("base64"))
                obj(
                    "choices" to
                        jsonList(
                            listOf(
                                obj(
                                    "finish_reason" to "stop",
                                    "message" to
                                        obj(
                                            "content" to
                                                """{"items":[{"statement":"$statement","quote":"7500","passage":1}]}"""
                                        ),
                                )
                            )
                        )
                )
            }
        assertEquals(1, items.items.getJSONObject(0).getInt("page"))
        FileInsights.save(db, id, version, items.items)
        assertEquals(id, db.search("Delivery", "").first().id)
    }

    @Test
    fun cancelAfterCoverDoesNotCommitAnyPages() {
        lateinit var progress: FileImport
        progress =
            FileImport({ _, _ -> error("sent before approval") }) {
                val status = progress.status()!!
                assertEquals("[2]", status.getJSONArray("pages").toString())
                assertTrue(runCatching { progress.confirm("wrong", true) }.isFailure)
                assertTrue(
                    runCatching { progress.confirm(status.getString("ticket"), false) }.isFailure
                )
                progress.cancel()
            }
        val err =
            runCatching { db.importDocument(pdf("cover", "scan"), "cancel.pdf", null, progress) }
                .exceptionOrNull()
        assertEquals("importCancelled", err?.message)
        assertEquals(0, db.visibleDocuments().length())
    }

    @Test
    fun blankDoesNotProduceANote() {
        val err =
            runCatching {
                    db.importDocument(pdf("blank"), "blank.pdf", null, approved { _, _ -> "" })
                }
                .exceptionOrNull()
        assertEquals("noText", err?.message)
        assertEquals(0, db.visibleDocuments().length())
    }

    @Test
    fun ocrRequestUploadsOnlyOneRenderedPageAndStripsLayout() {
        val credentials = Credentials(ctx, name)
        try {
            credentials.save("fixture")
            var calls = 0
            val http =
                okhttp3.OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        assertEquals(
                            "https://api.deepseek.com/v1/tools/ocr",
                            request.url.toString(),
                        )
                        assertEquals("Bearer fixture", request.header("Authorization"))
                        val form = request.body as okhttp3.MultipartBody
                        assertEquals(2, form.size)
                        assertEquals("image/jpeg", form.part(1).body.contentType().toString())
                        val buf = okio.Buffer()
                        form.part(0).body.writeTo(buf)
                        assertEquals("text_recognition", buf.readUtf8())
                        assertTrue(form.part(1).headers.toString().contains("page.jpg"))
                        calls++
                        val response =
                            """{"page_count":1,"pages":[{"index":0,"finish_reason":"stop","text":"<｜ref｜>text<｜/ref｜><｜box｜>[[52, 40, 948, 96]]<｜/box｜>预算 7500 USD [20]"}]}"""
                        okhttp3.Response.Builder()
                            .request(request)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200)
                            .message("ok")
                            .body(("\n\n" + response).toResponseBody())
                            .build()
                    }
                    .build()
            val id =
                db.importDocument(
                    pdf("cover", "scan"),
                    "private.pdf",
                    null,
                    approved(Agent(credentials, http)::recognizePage),
                )
            assertEquals(1, calls)
            val text = db.document(id)!!.getString("text")
            assertTrue(text.endsWith("预算 7500 USD [20]"))
            assertFalse(text.contains("box"))
        } finally {
            credentials.erase()
        }
    }

    @Test
    fun incompleteOrMismatchedPagesNeverCommit() {
        for (raw in
            listOf(
                """{"page_count":1,"pages":[{"index":0,"finish_reason":"length","text":"partial"}]}""",
                """{"page_count":1,"pages":[{"index":4,"finish_reason":"stop","text":"wrong"}]}""",
                """{"page_count":0,"pages":[]}""",
            )) {
            var calls = 0
            val progress = approved { _, _ ->
                if (++calls == 1) recognized else OcrResult.page(JSONObject(raw))
            }
            val err =
                runCatching { db.importDocument(pdf("scan", "scan"), "broken.pdf", null, progress) }
                    .exceptionOrNull()
            assertEquals("ocrIncomplete", err?.message)
            assertEquals(0, db.visibleDocuments().length())
        }
    }

    @Test
    fun cancellationDuringOcrDropsLateResultAndStopsNextSend() {
        var calls = 0
        lateinit var progress: FileImport
        progress = approved { _, token ->
            calls++
            progress.cancel()
            assertTrue(token.cancelled)
            recognized
        }
        val err =
            runCatching { db.importDocument(pdf("scan", "scan"), "cancel.pdf", null, progress) }
                .exceptionOrNull()
        assertEquals("importCancelled", err?.message)
        assertEquals(1, calls)
        assertEquals(0, db.visibleDocuments().length())
    }
}
