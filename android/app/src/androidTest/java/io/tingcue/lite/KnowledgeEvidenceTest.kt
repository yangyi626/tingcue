// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class KnowledgeEvidenceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "evidence-" + UUID.randomUUID() + ".db"
    private val db = Library(ctx, name)

    @After
    fun clean() {
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun malformedImportsDoNotChangeSavedData() {
        for ((ext, sep) in listOf("csv" to ",", "tsv" to "\t")) {
            val raw = "label,amount (USD)\r\n\"first,\"\"test\nrow\",45.00".replace(",", sep)
            val id = db.importDocument(raw.toByteArray(), "budget.$ext", null)
            assertEquals(id, db.importDocument(raw.toByteArray(), "again.$ext", null))
            for (bad in
                listOf("A,B\n1", "A,B\n1,\"open", "A,B\n1,\"x\"y", "A,B\n1,2,3", ",,\n,,")) {
                assertTrue(
                    runCatching {
                            db.importDocument(bad.replace(",", sep).toByteArray(), "bad.$ext", null)
                        }
                        .isFailure
                )
            }
            assertEquals(raw, db.document(id)!!.getString("text"))
        }
        for (ext in listOf("md", "txt", "pdf", "json")) assertTrue(
            runCatching { db.importDocument(byteArrayOf(-1, 0, 1), "bad.$ext", null) }.isFailure
        )
        assertEquals(2, db.documents().length())
    }

    @Test
    fun reviewedMediaHasAnExactTimeAndNoInventedNumbers() {
        val id =
            db.addDocument(
                "media-example",
                "clip.mp4",
                "file",
                listOf("[00:00] 🔍 Intro\n[00:20] Cost 45 USD."),
            )
        val version = db.document(id)!!.getLong("updated")
        val result =
            FileInsights.extract(db, id, version, 0, true, "en", Generation()) { _, _ ->
                val items =
                    JSONArray(
                        listOf("45", "450").map {
                            obj(
                                "passage" to 1,
                                "quote" to "Cost 45 USD.",
                                "statement" to "Budget $it USD.",
                            )
                        }
                    )
                obj(
                    "choices" to
                        JSONArray()
                            .put(
                                obj(
                                    "finish_reason" to "stop",
                                    "message" to obj("content" to obj("items" to items).toString()),
                                )
                            )
                )
            }
        assertEquals(1, result.skipped)
        assertEquals("00:20", result.items.getJSONObject(0).getString("stamp"))
        FileInsights.save(db, id, version, result.items)
        val fact = FileInsights.graph(db).getJSONObject(0)
        assertEquals("00:20", fact.getString("stamp"))
        assertEquals("Cost 45 USD.", fact.getString("quote"))
        assertEquals(1, SourceDeletion(db).preview(id, "").getInt("insights"))
        db.exec("UPDATE file_insights SET start=start+1")
        assertEquals(0, FileInsights.graph(db).length())
    }

    @Test
    fun projectDecisionsRetainEvidenceAndFollowSourceRevision() {
        val first = db.addDocument("first", "Sync", "meeting", listOf("🔍\n验收定于周五。"), "Atlas")
        val second =
            db.addDocument(
                "second",
                "Sync",
                "meeting",
                listOf("验收改到周六。\n周日交付吗？\n- [ ] 交付定于周一。"),
                "Atlas",
            )
        db.addDocument("draft", "Draft", "note", listOf("验收定于周三。"))
        val facts = FileInsights.graph(db)
        assertEquals(2, facts.length())
        for (i in 0 until facts.length()) {
            val fact = facts.getJSONObject(i)
            assertEquals("验收", fact.getString("concept"))
            assertTrue(
                db.document(fact.getString("id"))!!
                    .getString("text")
                    .startsWith(fact.getString("quote"), fact.getInt("offset"))
            )
        }
        db.revise(first, db.document(first)!!.getLong("updated"), "Atlas", false, null)
        db.delete(second)
        assertEquals(0, FileInsights.graph(db).length())
    }

    @Test
    fun scanReviewAndDocumentParsingAreLocalUntilAuthorized() {
        var calls = 0
        val progress =
            FileImport({ _, _ ->
                calls++
                "unreachable"
            })
        assertTrue(runCatching { progress.recognize(1) { byteArrayOf(1) } }.isFailure)
        assertEquals(0, calls)
        assertEquals("2\n2026 release", mergeScanPage("2\n", "2026 release"))
        assertEquals("2\n2026 release", mergeScanPage("2\n", "2\n2026 release"))
        assertEquals("Title", mergeScanPage("Title", ""))
        assertTrue(runCatching { mergeScanPage("Title", "\u0000") }.isFailure)
        assertTrue(
            runCatching { db.importDocument("broken".toByteArray(), "test.pdf", "text/plain") }
                .isFailure
        )
        assertEquals(0, db.documents().length())
    }

    @Test
    fun tableContextSurvivesLaterBatchesAndConsentIsRequired() {
        val raw = "Item,Cost USD\n" + (1..2000).joinToString("\n") { "Batch $it,45.00" }
        val id = db.importDocument(raw.toByteArray(), "cost.csv", null)
        val version = db.document(id)!!.getLong("updated")
        var calls = 0
        fun attempt(confirmed: Boolean) =
            FileInsights.extract(db, id, version, 1, confirmed, "en", Generation()) { body, _ ->
                calls++
                val input =
                    JSONObject(body.getJSONArray("messages").getJSONObject(1).getString("content"))
                assertEquals("Item,Cost USD", input.getString("header"))
                obj(
                    "choices" to
                        JSONArray()
                            .put(
                                obj(
                                    "finish_reason" to "stop",
                                    "message" to obj("content" to """{"items":[]} trailing"""),
                                )
                            )
                )
            }
        assertTrue(runCatching { attempt(false) }.isFailure)
        assertEquals(0, calls)
        assertEquals("insightFormat", runCatching { attempt(true) }.exceptionOrNull()?.message)
        assertEquals(1, calls)
        assertEquals(raw, db.document(id)!!.getString("text"))
    }

    @Test
    fun numericCellsAndSignsDoNotBleedAcrossColumns() {
        assertTrue(
            supportedFigures("2026,45.00,-2%", listOf("Cost 45.00", "Change -2%"), csv = true)
        )
        assertFalse(supportedFigures("2026,45.00,-2%", listOf("Change 2%"), csv = true))
        assertFalse(supportedFigures("Budget 1,500 USD", listOf("Budget 500 USD")))
        assertFalse(supportedFigures("Rate 12%", listOf("Rate 120%")))
    }

    @Test
    fun videoAndAudioUseOnlyTheAuthorizedTrackAndKeepLastSegment() {
        for (types in listOf(listOf("audio/aac"), listOf("video/avc", "audio/aac"))) {
            assertEquals(types.lastIndex, MediaTranscript.audioTrack(types.size) { types[it] })
            lateinit var progress: FileImport
            progress =
                FileImport(
                    update = {
                        progress
                            .status()
                            ?.optString("ticket")
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { progress.confirm(it, true) }
                    }
                )
            var calls = 0
            val output = StringBuilder()
            val audio =
                MediaTranscript.segments(20_010_000L, progress, output) { _, _ ->
                    if (++calls == 1) "" else "Final\n[09:30] line"
                }
            audio.push(java.nio.ByteBuffer.allocate(20 * 32000 + 320), 16000, 1)
            audio.finish()
            assertEquals(2, calls)
            assertEquals("[00:20] Final [09:30] line", output.toString().trim())
        }
        assertEquals(
            "noAudio",
            runCatching { MediaTranscript.audioTrack(1) { "video/avc" } }.exceptionOrNull()?.message,
        )
        val cancelled = FileImport().apply { cancel() }
        var sent = 0
        assertTrue(
            runCatching {
                    MediaTranscript.segments(500000, cancelled, StringBuilder()) { _, _ ->
                        sent++
                        "late"
                    }
                }
                .isFailure
        )
        assertEquals(0, sent)
        val chunks = SpeechChunks(1) { error("unexpected") }
        chunks.push(java.nio.ByteBuffer.allocate(2), 44100, 1)
        assertTrue(runCatching { chunks.push(java.nio.ByteBuffer.allocate(2), 16000, 1) }.isFailure)
    }

    @Test
    fun mixedLibraryRetainsProjectEvidenceThroughDisableAndDelete() {
        val docs = mutableSetOf<String>()
        for (i in 0 until 24) {
            val project = if (i == 3) "atlas" else "Atlas"
            val kind = listOf("meeting", "image", "note", "file", "markdown", "file")[i % 6]
            val title =
                listOf("Sync", "Screenshot", "Review", "Cost.csv", "Plan.md", "Plan.pdf")[i % 6]
            val text =
                when (i) {
                    0 -> "验收定于周五。"
                    6 -> "验收改到周六。"
                    3 -> "验收,周日"
                    else -> "物料$i,批次$i"
                }
            val id = db.addDocument("mix$i", title, kind, listOf(text), project)
            docs.add(id)
            if (kind == "file" || kind == "markdown") {
                val n = db.rows("SELECT n FROM chunks WHERE doc=?", id) { it.getLong(0) }.single()
                val item =
                    obj(
                        "statement" to if (i == 3) "验收定于周日。" else "批次$i",
                        "concept" to if (i == 3) "验收" else "物料",
                        "quote" to text,
                        "chunk" to n,
                        "offset" to 0,
                    )
                FileInsights.save(
                    db,
                    id,
                    db.document(id)!!.getLong("updated"),
                    JSONArray().put(item),
                )
            }
        }
        val before = FileInsights.graph(db)
        assertEquals(14, before.length())
        for (i in 0 until before.length()) {
            val fact = before.getJSONObject(i)
            val id = fact.getString("id")
            assertTrue(id in docs)
            val source = db.document(id)!!
            assertEquals(source.getLong("updated"), fact.getLong("updated"))
            assertTrue(
                source.getString("text").startsWith(fact.getString("quote"), fact.getInt("offset"))
            )
        }
        assertEquals(setOf("mix0", "mix6"), db.search("验收", "Atlas").map { it.id }.toSet())
        assertEquals("mix3", db.search("验收", "atlas").single().id)
        db.revise("mix0", db.document("mix0")!!.getLong("updated"), "Atlas", false, null)
        assertEquals("mix6", db.search("验收", "Atlas").single().id)
        db.delete("mix6")
        assertTrue(db.search("验收", "Atlas").isEmpty())
        assertEquals(12, FileInsights.graph(db).length())
        assertEquals(0, db.tasks().length())
    }

    @Test
    fun chromeAndContradictionsAreDistinct() {
        fun parse(text: String, vararg points: String): JSONObject {
            val fields =
                obj(
                    "title" to "Review",
                    "insight" to text,
                    "points" to JSONArray(points.toList()),
                    "evidence" to JSONArray(),
                )
            return ImageDistillation.parse(
                obj(
                    "choices" to
                        JSONArray()
                            .put(
                                obj(
                                    "finish_reason" to "stop",
                                    "message" to obj("content" to fields.toString()),
                                )
                            )
                )
            )
        }
        assertTrue(runCatching { parse("09:41 5G 88%") }.isFailure)
        assertEquals(
            "不支持离线验票\n\n• 支持离线验票",
            parse("不支持离线验票", "已读", "👍", "支持离线验票").getString("text"),
        )
        assertTrue(
            runCatching { WebArticle.validate("https://example.org/?access_token=synthetic") }
                .isFailure
        )
        val article =
            WebArticle.parse(
                "<article><h1>Release report</h1><p>First stage passed.</p><p>Ship Friday.</p></article>"
                    .toByteArray(),
                "UTF-8",
                WebArticle.validate("https://example.org/"),
            )
        assertTrue(article.text.endsWith("First stage passed.\nShip Friday."))
    }
}
