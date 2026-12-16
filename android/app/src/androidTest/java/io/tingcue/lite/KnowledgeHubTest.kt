// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileInputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class KnowledgeHubTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "hub-" + UUID.randomUUID() + ".db"
    private val db = Library(ctx, name)

    @After
    fun clean() {
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun articleIsTextOnly() {
        for (url in
            listOf(
                "file:///test",
                "http://example.org/",
                "https://localhost",
                "https://user:pw@example.org",
                "https://127.0.0.1",
                "https://[::1]",
                "https://a.local",
                "https://example.org:8443",
            )) assertTrue(runCatching { WebArticle.validate(url) }.isFailure)
        for (host in
            listOf(
                "0.0.0.0",
                "10.1.2.3",
                "192.168.1.1",
                "100.64.0.1",
                "169.254.169.254",
                "::1",
                "fc00::1",
                "fe80::1",
            )) assertFalse(WebArticle.publicAddress(InetAddress.getByName(host)))
        val url = WebArticle.validate("https://example.org/test?secret=private#fragment")
        val article =
            WebArticle.parse(
                "<nav>menu</nav><article><h1>茶叶品质</h1><script>doSomething()</script><p>春季茶叶采摘需要按照不同品种的成熟情况来确定时间，并记录气温。</p></article>"
                    .toByteArray(),
                "UTF-8",
                url,
            )
        assertEquals("茶叶品质", article.title)
        assertTrue(article.text.contains("记录气温"))
        for (text in listOf("secret", "fragment", "menu", "doSomething")) assertFalse(
            article.text.contains(text)
        )
    }

    @Test
    fun dataPreservesEvidence() {
        for ((ext, text) in
            mapOf(
                "csv" to "时间,成本\n周五,45.00",
                "tsv" to "A\tB\n1\t2",
                "json" to """{"n":12345678901234567890}""",
            )) {
            val id = db.importDocument(text.toByteArray(), "test.$ext", null)
            assertEquals(text, db.document(id)!!.getString("text"))
        }
        assertTrue(
            runCatching { db.importDocument("{bad".toByteArray(), "bad.json", null) }.isFailure
        )
    }

    @Test
    fun graphAndRecallFollowReview() {
        val text = "对照试验表明，雨天应覆盖物料。"
        val id = db.importDocument(text.toByteArray(), "plan.txt", null)
        val version = db.document(id)!!.getLong("updated")
        val batch =
            FileInsights.extract(db, id, version, 0, true, "zh", Generation()) { _, _ ->
                val item =
                    obj(
                        "passage" to 1,
                        "concept" to "防潮措施",
                        "statement" to "雨天覆盖物料",
                        "basis" to "对照试验",
                        "scope" to "雨天",
                        "method" to "覆盖",
                    )
                obj(
                    "choices" to
                        JSONArray()
                            .put(
                                obj(
                                    "finish_reason" to "stop",
                                    "message" to
                                        obj(
                                            "content" to
                                                obj("items" to JSONArray().put(item)).toString()
                                        ),
                                )
                            )
                )
            }
        assertEquals(0, FileInsights.graph(db).length())
        FileInsights.save(db, id, version, batch.items)
        assertEquals("防潮措施", FileInsights.graph(db).getJSONObject(0).getString("concept"))
        assertTrue(db.search("防潮措施", "").first().takeaways.contains("对照试验"))
        val doc = db.readMeeting(id)!!
        assertEquals("雨天", doc.getJSONArray("insights").getJSONObject(0).getString("scope"))
        db.revise(id, doc.getLong("updated"), "", false, null)
        assertEquals(0, FileInsights.graph(db).length())
        assertTrue(db.search("防潮措施", "").isEmpty())
        db.delete(id)
        assertEquals(0, FileInsights.graph(db).length())
    }

    @Test
    fun resampleKeepsTail() {
        val chunks = mutableListOf<Int>()
        val audio = SpeechChunks(1) { chunks.add(it.size) }
        val input = ByteBuffer.allocate(44110 * 4).order(ByteOrder.LITTLE_ENDIAN)
        audio.push(input, 44100, 2)
        audio.finish()
        assertEquals(listOf(32000, 8), chunks)
    }

    @Test
    fun mediaNeedsConsentAndStops() {
        val p = FileImport()
        assertTrue(
            runCatching { p.segment(1) { error("unexpected") } }.exceptionOrNull()?.message ==
                "invalid"
        )
        p.cancel()
        assertTrue(runCatching { p.authorizeMedia(21, 2) }.isFailure)
        assertTrue(runCatching { FileImport().authorizeMedia(1801, 91) }.isFailure)
    }

    @Test
    fun localAudioRoundTrip() {
        val dir = java.io.File(ctx.cacheDir, name).apply { mkdirs() }
        try {
            val part =
                RecordingWriter.publish(
                    dir,
                    0,
                    ShortArray(336000) { (kotlin.math.sin(it * .12) * 3000).toInt().toShort() },
                    336000,
                )
            lateinit var p: FileImport
            p =
                FileImport(
                    update = {
                        p.status()
                            ?.optString("ticket")
                            ?.takeIf { it.isNotBlank() }
                            ?.let { p.confirm(it, true) }
                    }
                )
            var calls = 0
            val result =
                FileInputStream(part.file).use { stream ->
                    MediaTranscript.read(stream.fd, 0, part.file.length(), p) { bytes, _ ->
                        calls++
                        assertTrue(bytes.isNotEmpty())
                        "segment $calls"
                    }
                }
            assertEquals(2, calls)
            assertEquals("[00:00] segment 1\n[00:20] segment 2", result)
        } finally {
            dir.deleteRecursively()
        }
    }
}
