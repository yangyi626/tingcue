// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class FileInsightsTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "distill-" + UUID.randomUUID() + ".db"
    private var db = Library(ctx, name)

    @After
    fun clean() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun version(id: String) = db.document(id)!!.getLong("updated")

    private fun response(statement: String, quote: String, passage: Int = 1) =
        obj(
            "choices" to
                jsonList(
                    listOf(
                        obj(
                            "finish_reason" to "stop",
                            "message" to
                                obj(
                                    "content" to
                                        obj(
                                                "items" to
                                                    jsonList(
                                                        listOf(
                                                            obj(
                                                                "statement" to statement,
                                                                "quote" to quote,
                                                                "passage" to passage,
                                                            )
                                                        )
                                                    )
                                            )
                                            .toString()
                                ),
                        )
                    )
                )
        )

    @Test
    fun pdfKeepsOriginalPagesAndCitationsThroughRevisionAndRemoval() {
        val quote = "项目在周五进行弱网演练。"
        val original = "封面\n\n第二页\n" + quote
        val id = db.addDocument("pdf", "计划.pdf", "file", listOf("封面", "第二页\n" + quote), "青岚")
        val rev = version(id)
        val draft =
            FileInsights.extract(db, id, rev, 0, true, "zh", Generation()) { body, _ ->
                val source = body.getJSONArray("messages").getJSONObject(1).getString("content")
                assertTrue(source.contains(quote))
                assertFalse(source.contains("计划.pdf"))
                assertFalse(body.has("tools"))
                response("容灾演习安排在周五。", quote, 2)
            }
        assertEquals(0, db.readMeeting(id)!!.getJSONArray("insights").length())
        assertTrue(db.search("容灾演习", "青岚").isEmpty())
        val draftItem = draft.items.getJSONObject(0)
        assertEquals(2, draftItem.getInt("page"))
        assertTrue(original.startsWith(quote, draftItem.getInt("offset")))
        draftItem.put("statement", "容灾演习定于周五。")
        FileInsights.save(db, id, rev, draft.items)
        db.close()
        db = Library(ctx, name)
        val v2 = version(id)
        assertTrue(v2 > rev)
        val doc = db.readMeeting(id)!!
        assertEquals(original, doc.getString("text"))
        assertEquals(2, doc.getJSONArray("insights").getJSONObject(0).getInt("page"))
        val found = db.search("容灾演习", "青岚").first()
        assertEquals(2, found.page)
        assertTrue(original.startsWith(found.text, found.offset))
        assertEquals("容灾演习定于周五。", found.json().getString("takeaways"))
        assertEquals(found, db.search("", "青岚", id).first())
        assertTrue(db.search("容灾演习", "其他", browse = true).isEmpty())
        assertTrue(runCatching { FileInsights.save(db, id, rev, JSONArray()) }.isFailure)
        draftItem.put("quote", "伪造内容")
        assertTrue(runCatching { FileInsights.save(db, id, v2, draft.items) }.isFailure)
        assertEquals(found, db.search("容灾演习", "青岚").first())
        FileInsights.save(db, id, v2, JSONArray())
        assertTrue(db.search("容灾演习", "青岚").isEmpty())
        assertEquals(2, db.search("弱网", "青岚").first().page)
        assertEquals(original, db.document(id)!!.getString("text"))
    }

    @Test
    fun markdownAndTxtAreGroundedAndFollowSourceLifecycle() {
        for (ext in listOf("md", "txt")) {
            val body = "# $ext\n先确认库存再发货。"
            val id = db.importDocument(body.toByteArray(), "demo." + ext, "text/plain")
            val rev = version(id)
            val edited =
                FileInsights.extract(db, id, rev, 0, true, "en", Generation()) { req, _ ->
                    assertTrue(
                        req.getJSONArray("messages")
                            .getJSONObject(0)
                            .getString("content")
                            .contains("English")
                    )
                    response("Check inventory before shipping.", "先确认库存再发货。")
                }
            FileInsights.save(db, id, rev, edited.items)
            assertEquals(id, db.search("inventory", "").first().id)
            assertEquals("Check inventory before shipping.", db.recent().first().takeaways)
            db.revise(id, version(id), "", false, null)
            assertTrue(db.search("inventory", "").isEmpty())
            assertEquals(id, db.search("inventory", "", browse = true).first().id)
            db.delete(id)
            assertTrue(db.search("inventory", "", browse = true).isEmpty())
            assertTrue(db.readRows("SELECT 1 FROM file_insights") { true }.isEmpty())
        }
    }

    @Test
    fun requiresConsentAndMatchingUnambiguousVerbatimEvidence() {
        val id = db.importDocument("repeat repeat. Total 70.".toByteArray(), "a.txt", "text/plain")
        val rev = version(id)
        var calls = 0
        fun run(quote: String, ok: Boolean = true, v: Long = rev, t: Generation = Generation()) =
            runCatching {
                FileInsights.extract(db, id, v, 0, ok, "en", t) { _, _ ->
                    calls++
                    response("Bill total", quote)
                }
            }
        assertTrue(run("Total", false).isFailure)
        assertTrue(run("Total", v = rev + 1).isFailure)
        assertTrue(run("Total", t = Generation().apply { cancel() }).isFailure)
        assertEquals(0, calls)
        assertTrue(run("repeat").isFailure)
        assertTrue(run("Total 90.").isFailure)
        assertTrue(db.search("Bill", "").isEmpty())
        val token = Generation()
        assertTrue(
            runCatching {
                    FileInsights.extract(db, id, rev, 0, true, "en", token) { _, _ ->
                        token.cancel()
                        response("Bill total", "Total 70.")
                    }
                }
                .isFailure
        )
        assertEquals(0, db.readMeeting(id)!!.getJSONArray("insights").length())
    }

    @Test
    fun longDocumentsSendEveryPassageAndFailClosedOnSourceChange() {
        val id =
            db.addDocument("long", "manual.pdf", "file", (1..73).map { "Field entry No. $it." })
        val rev = version(id)
        val batches = db.readMeeting(id)!!.getInt("insightBatches")
        assertEquals(3, batches)
        var sent = 0
        for (i in 0 until batches) {
            val items =
                FileInsights.extract(db, id, rev, i, true, "en", Generation()) { body, _ ->
                    val list =
                        JSONObject(
                                body.getJSONArray("messages").getJSONObject(1).getString("content")
                            )
                            .getJSONArray("passages")
                    sent += list.length()
                    response(
                        "Last field",
                        list.getJSONObject(list.length() - 1).getString("text"),
                        list.length(),
                    )
                }
            assertEquals(sent, items.items.getJSONObject(0).getInt("page"))
        }
        assertEquals(73, sent)
        assertTrue(
            runCatching {
                    FileInsights.extract(db, id, rev, 0, true, "en", Generation()) { _, _ ->
                        db.delete(id)
                        response("First", "Field entry No. 1.")
                    }
                }
                .isFailure
        )
    }

    @Test
    fun wrappedPdfExcerptRetainsExactWhitespaceAndPage() {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx)
        val out = java.io.ByteArrayOutputStream()
        com.tom_roush.pdfbox.pdmodel.PDDocument().use { pdf ->
            for (lines in listOf(listOf("Cover"), listOf("Stage two", "Total 75 USD."))) {
                val page = com.tom_roush.pdfbox.pdmodel.PDPage()
                pdf.addPage(page)
                com.tom_roush.pdfbox.pdmodel.PDPageContentStream(pdf, page).use { content ->
                    content.beginText()
                    content.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 12f)
                    content.newLineAtOffset(25f, 600f)
                    lines.forEach {
                        content.showText(it)
                        content.newLineAtOffset(0f, -18f)
                    }
                    content.endText()
                }
            }
            pdf.save(out)
        }
        val id = db.importDocument(out.toByteArray(), "stages.pdf", "application/pdf")
        val draft =
            FileInsights.extract(db, id, version(id), 0, true, "en", Generation()) { _, _ ->
                response("Budget for stage two is 75 USD.", "Stage two Total 75 USD.", 2)
            }
        val hit = draft.items.getJSONObject(0)
        assertEquals(2, hit.getInt("page"))
        assertTrue(hit.getString("quote").contains('\n'))
        assertTrue(
            db.document(id)!!
                .getString("text")
                .startsWith(hit.getString("quote"), hit.getInt("offset"))
        )
        FileInsights.save(db, id, version(id), draft.items)
        assertEquals(2, db.search("budget", "").first().page)
    }

    private fun rows(vararg items: JSONObject) =
        obj(
            "choices" to
                jsonList(
                    listOf(
                        obj(
                            "finish_reason" to "stop",
                            "message" to
                                obj(
                                    "content" to
                                        obj("items" to JSONArray(items.toList())).toString()
                                ),
                        )
                    )
                )
        )

    @Test
    fun oneUnmatchedMarkdownQuoteDoesNotDiscardOtherResults() {
        val text = "# 试点记录\n周五完成验收。\n必须支持**离线**验票。"
        val id = db.importDocument(text.toByteArray(), "试点.md", "text/markdown")
        val draft =
            FileInsights.extract(db, id, version(id), 0, true, "zh", Generation()) { _, _ ->
                rows(
                    obj("statement" to "验收安排在周五。", "passage" to 1, "quote" to "周五完成验收。"),
                    obj("statement" to "支持离线验票。", "passage" to 1, "quote" to "必须支持离线验票。"),
                )
            }
        assertEquals(1, draft.skipped)
        assertEquals(1, draft.items.length())
        assertEquals("周五完成验收。", draft.items.getJSONObject(0).getString("quote"))
        assertEquals(0, db.readMeeting(id)!!.getJSONArray("insights").length())
    }

    @Test
    fun selectedMarkdownExcerptKeepsExactFormattingAndPosition() {
        val body = "# 标题\n" + "前文。".repeat(87) + "\n\n**验收日期**为周五，预算为 75 元。"
        val id = db.importDocument(body.toByteArray(), "plan.md", null)
        val rev = version(id)
        val result =
            FileInsights.extract(db, id, rev, 0, true, "zh", Generation()) { req, _ ->
                val content = req.getJSONArray("messages").getJSONObject(1).getString("content")
                val parts = JSONObject(content).getJSONArray("passages")
                assertTrue(parts.length() > 1)
                val source = parts.getJSONObject(parts.length() - 1)
                assertTrue(source.getString("text").contains("**验收日期**"))
                rows(
                    obj("statement" to "预算为 75 元。", "passage" to source.getInt("passage")),
                    obj("statement" to "错误来源", "passage" to 999),
                    obj("statement" to "预算为 75 元。", "passage" to 1),
                    obj("statement" to "无效", "passage" to 1.5),
                )
            }
        assertEquals(2, result.skipped)
        val hit = result.items.getJSONObject(0)
        assertTrue(hit.getString("quote").contains("**验收日期**"))
        assertTrue(body.startsWith(hit.getString("quote"), hit.getInt("offset")))
        FileInsights.save(db, id, rev, result.items)
        assertEquals(1, db.readMeeting(id)!!.getJSONArray("insights").length())
        assertEquals(body, db.document(id)!!.getString("text"))
    }

    @Test
    fun truncatedAnswerNeverReplacesReviewedInsights() {
        val id = db.importDocument("总额 75 元".toByteArray(), "memo.txt", null)
        val result =
            FileInsights.extract(db, id, version(id), 0, true, "zh", Generation()) { _, _ ->
                rows(obj("statement" to "总额为 75 元。", "passage" to 1))
            }
        FileInsights.save(db, id, version(id), result.items)
        val error =
            runCatching {
                    FileInsights.extract(db, id, version(id), 0, true, "zh", Generation()) { _, _ ->
                        rows().also {
                            it.getJSONArray("choices")
                                .getJSONObject(0)
                                .put("finish_reason", "length")
                        }
                    }
                }
                .exceptionOrNull()
        assertEquals("insightFormat", error?.message)
        assertEquals(1, db.readMeeting(id)!!.getJSONArray("insights").length())
    }
}
