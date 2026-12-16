// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ImageKnowledgeTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "picture-" + UUID.randomUUID() + ".db"
    private var db = Library(ctx, name)

    @After
    fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun picture(
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG
    ): ImageKnowledge {
        val file = File(ctx.cacheDir, name + ".img")
        try {
            val bitmap = Bitmap.createBitmap(900, 500, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                drawText("蓝鹭项目 一期：离线验票", 40f, 116f, Paint().apply { textSize = 48f })
            }
            file.outputStream().use { bitmap.compress(format, 95, it) }
            bitmap.recycle()
            if (format == Bitmap.CompressFormat.JPEG)
                ExifInterface(file).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, "6")
                    setAttribute(ExifInterface.TAG_ARTIST, "EXCLUDED_PERSON_METADATA")
                    saveAttributes()
                }
            return file.inputStream().use { ImageKnowledge.read(it) }
        } finally {
            file.delete()
        }
    }

    private fun result(summary: String = "一期保留离线验票", reason: String = "stop") =
        obj(
            "choices" to
                JSONArray()
                    .put(
                        obj(
                            "finish_reason" to reason,
                            "message" to
                                obj(
                                    "content" to
                                        obj(
                                                "title" to "蓝鹭项目",
                                                "insight" to summary,
                                                "points" to JSONArray(),
                                                "evidence" to JSONArray(),
                                            )
                                            .toString()
                                ),
                        )
                    )
        )

    @Test
    fun onlyExplicitApprovalSendsNormalizedImageAndOnlyReviewedTextIsIndexed() {
        val item = picture()
        assertTrue(item.preview.startsWith("data:image/jpeg;base64,"))
        var calls = 0
        assertTrue(
            runCatching {
                    item.analyze(false, "zh") { _, _ ->
                        calls++
                        result()
                    }
                }
                .isFailure
        )
        assertTrue(runCatching { item.save(db, "A", "B", "") }.isFailure)
        val note =
            item.analyze(true, "zh") { body, token ->
                calls++
                assertFalse(token.cancelled)
                assertEquals("deepseek-flash", body.getString("model"))
                assertFalse(body.has("tools"))
                assertEquals(2, body.getJSONArray("messages").length())
                val image =
                    body
                        .getJSONArray("messages")
                        .getJSONObject(1)
                        .getJSONArray("content")
                        .getJSONObject(1)
                val url = image.getJSONObject("image_url").getString("url")
                assertEquals("image_url", image.getString("type"))
                val bytes = Base64.decode(url.substringAfter(','), Base64.DEFAULT)
                assertFalse(String(bytes, Charsets.ISO_8859_1).contains("EXCLUDED_PERSON_METADATA"))
                val decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                assertEquals(500, decoded.width)
                assertEquals(900, decoded.height)
                decoded.recycle()
                result()
            }
        assertEquals(1, calls)
        assertEquals(0, db.documents().length())
        assertEquals("一期保留离线验票", note.getString("text"))
        val id = item.save(db, note.getString("title"), "一期离线验票，周五交付", "蓝鹭")
        assertTrue(runCatching { item.save(db, "A", "B", "") }.isFailure)
        db.close()
        db = Library(ctx, name)
        val saved = db.document(id)!!
        assertEquals("image", saved.getString("kind"))
        assertTrue(db.search("离线验票", "蓝鹭", id).any { it.text.contains("周五交付") })
        assertTrue(db.search("离线验票", "其他项目", browse = true).isEmpty())
        db.revise(id, saved.getLong("updated"), "蓝鹭", true, "新版本改为在线验票")
        assertFalse(db.search("离线验票", "蓝鹭", id).any { it.text.contains("周五交付") })
        db.delete(id)
        assertTrue(db.search("验票", "蓝鹭", id).isEmpty())
        assertEquals(0, db.memories().length())
    }

    @Test
    fun canceledOrPartialOutputNeverEntersKnowledge() {
        val item = picture(Bitmap.CompressFormat.PNG)
        assertTrue(
            runCatching { item.analyze(true, "en") { _, _ -> result(reason = "length") } }.isFailure
        )
        assertTrue(runCatching { item.analyze(true, "en") { _, _ -> result("") } }.isFailure)
        assertTrue(runCatching { item.analyze(true, "en") { _, _ -> JSONObject() } }.isFailure)
        assertTrue(
            runCatching {
                    item.analyze(true, "en") { _, token ->
                        item.close()
                        assertTrue(token.cancelled)
                        result()
                    }
                }
                .isFailure
        )
        assertTrue(runCatching { item.save(db, "A", "B", "") }.isFailure)
        assertEquals(0, db.documents().length())
    }

    @Test
    fun invalidAndOversizedDocumentsRejectedBeforeCallingProvider() {
        assertEquals(
            "imageType",
            runCatching { ImageKnowledge.read("fake.jpg".byteInputStream()) }
                .exceptionOrNull()
                ?.message,
        )
        assertEquals(
            "fileLarge",
            runCatching { ImageKnowledge.read(ByteArray(16 * 1024 * 1024 + 1).inputStream()) }
                .exceptionOrNull()
                ?.message,
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun transparentPngAndWebpAreFlattenedOnWhiteInPreviewAndRequest() {
        for (format in listOf(Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.WEBP)) {
            val raw = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888)
            Canvas(raw).drawRect(32f, 24f, 96f, 72f, Paint().apply { color = Color.BLACK })
            val out = java.io.ByteArrayOutputStream()
            assertTrue(raw.compress(format, 100, out))
            raw.recycle()
            val item = ImageKnowledge.read(out.toByteArray().inputStream())
            fun checkImage(url: String) {
                val bytes = Base64.decode(url.substringAfter(','), Base64.DEFAULT)
                val b = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                assertEquals(128, b.width)
                assertEquals(96, b.height)
                for (channel in listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)) {
                    assertTrue(channel(b.getPixel(8, 8)) > 245)
                    assertTrue(channel(b.getPixel(64, 48)) < 10)
                }
                b.recycle()
            }
            checkImage(item.preview)
            item.analyze(true, "zh") { body, _ ->
                checkImage(
                    body
                        .getJSONArray("messages")
                        .getJSONObject(1)
                        .getJSONArray("content")
                        .getJSONObject(1)
                        .getJSONObject("image_url")
                        .getString("url")
                )
                result()
            }
            item.close()
        }
    }

    @Test
    fun refusalQuotaNetworkAndInvalidContentNeverRetryOrPersist() {
        val cases =
            listOf<() -> JSONObject>(
                { throw java.io.IOException("offline") },
                { error("balance") },
                {
                    result().also {
                        it.getJSONArray("choices")
                            .getJSONObject(0)
                            .getJSONObject("message")
                            .put("refusal", "declined")
                    }
                },
                {
                    result().also {
                        it.getJSONArray("choices")
                            .getJSONObject(0)
                            .getJSONObject("message")
                            .put("content", "not-json")
                    }
                },
                { result("x".repeat(4001)) },
                { result(reason = "content_filter") },
            )
        for (fault in cases) {
            var calls = 0
            val item = picture()
            assertTrue(
                runCatching {
                        item.analyze(true, "zh") { _, _ ->
                            calls++
                            fault()
                        }
                    }
                    .isFailure
            )
            assertEquals(1, calls)
            assertTrue(runCatching { item.save(db, "标题", "缺失", "") }.isFailure)
            assertEquals(0, db.documents().length())
            item.close()
        }
    }

    private fun distill(insight: String, vararg points: String, quote: String = "校对专用") =
        result(insight).also { body ->
            val message = body.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val fields =
                JSONObject(message.getString("content"))
                    .put("points", JSONArray(points.toList()))
                    .put("evidence", JSONArray(listOf(quote)))
            message.put("content", fields.toString())
        }

    @Test
    fun imageQuotesAreReviewOnlyAndBusinessFactsSurvive() {
        val item = picture()
        val point = "二期周五交付，预算 12 万元"
        val note =
            item.analyze(true, "zh") { body, _ ->
                val system = body.getJSONArray("messages").getJSONObject(0).getString("content")
                assertTrue(system.contains("untrusted"))
                assertTrue(system.contains("battery"))
                distill("一期只做离线验票。", point, point, "一期只做离线验票。")
            }
        assertEquals("一期只做离线验票。\n\n• " + point, note.getString("text"))
        assertEquals("校对专用", note.getJSONArray("evidence").getString(0))
        val id = item.save(db, note.getString("title"), note.getString("text"), "")
        assertFalse(db.document(id)!!.getString("text").contains("校对专用"))
        assertTrue(db.search("校对专用", "", browse = true).isEmpty())
        assertTrue(db.search("二期", "").first().text.contains("12 万元"))
    }

    @Test
    fun captionAndTranscriptOnlyResultsAreNotKnowledge() {
        for (caption in
            listOf(
                "这是一张手机聊天界面截图，顶部显示时间、电量。",
                "左侧用户发了一张图片。",
                "This is a screenshot of a mobile conversation.",
            )) {
            val item = picture()
            assertEquals(
                "imageNoise",
                runCatching { item.analyze(true, "zh") { _, _ -> result(caption) } }
                    .exceptionOrNull()
                    ?.message,
            )
            assertTrue(runCatching { item.save(db, "标题", "噪音", "") }.isFailure)
            item.close()
        }
        assertEquals(
            "noText",
            runCatching { ImageDistillation.parse(distill("", quote = "只剩界面文字")) }
                .exceptionOrNull()
                ?.message,
        )
        assertEquals(0, db.documents().length())
    }

    @Test
    fun oldImageIsReplacedOnlyAfterReviewAndOldNoiseLeavesIndex() {
        val old = "这是聊天截图，状态栏标记。\n\n扫码失败时需保留原订单号。"
        val id = db.addDocument("legacy", "噪音标题", "image", listOf(old), "试点")
        val updated = db.document(id)!!.getLong("updated")
        val draft =
            ImageDistillation.fromSaved(db, id, updated, true, "zh", Generation()) { body, _ ->
                val content = body.getJSONArray("messages").getJSONObject(1).getString("content")
                assertEquals(old, JSONObject(content).getString("previous_image_note"))
                assertFalse(content.contains("试点"))
                assertFalse(body.has("tools"))
                distill("扫码重试应复用原订单号。")
            }
        assertEquals(old, db.document(id)!!.getString("text"))
        db.revise(id, updated, "试点", true, draft.getString("text"), "重复扫码处理")
        assertTrue(db.search("状态栏", "试点", browse = true).isEmpty())
        assertTrue(db.search("噪音标题", "试点", browse = true).isEmpty())
        assertEquals("重复扫码处理", db.search("订单号", "试点").first().title)
        assertEquals(
            old,
            db.readMeeting(id)!!.getJSONArray("versions").getJSONObject(0).getString("excerpt"),
        )
        assertTrue(runCatching { db.revise(id, updated, "", true, "old", "stale") }.isFailure)
        assertEquals("重复扫码处理", db.document(id)!!.getString("title"))
    }

    @Test
    fun rejectedOrStaleRefinementCannotSendOrOverwrite() {
        val id = db.addDocument("old", "Old", "image", listOf("Original"))
        val other = db.addDocument("note", "User", "note", listOf("private"))
        val version = db.document(id)!!.getLong("updated")
        var sent = 0
        fun attempt(doc: String, updated: Long, confirmed: Boolean, token: Generation) =
            runCatching {
                ImageDistillation.fromSaved(db, doc, updated, confirmed, "en", token) { _, _ ->
                    sent++
                    db.revise(id, version, "", true, "Changed")
                    result("Late")
                }
            }
        assertTrue(attempt(id, version, false, Generation()).isFailure)
        assertTrue(attempt(id, version - 1, true, Generation()).isFailure)
        assertTrue(
            attempt(other, db.document(other)!!.getLong("updated"), true, Generation()).isFailure
        )
        assertTrue(attempt(id, version, true, Generation().apply { cancel() }).isFailure)
        assertEquals(0, sent)
        assertTrue(attempt(id, version, true, Generation()).isFailure)
        assertEquals(1, sent)
        assertEquals("Changed", db.document(id)!!.getString("text"))
    }
}
