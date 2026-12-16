// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class MarkdownImportTest {
    private fun <T> Library.use(run: (Library) -> T): T =
        try {
            run(this)
        } finally {
            close()
        }

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun withDb(test: (Library) -> Unit) {
        val name = "md-" + UUID.randomUUID() + ".db"
        try {
            Library(ctx, name).use { test(it) }
        } finally {
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun supportsGenericProvidersAndMarkdownMimeWithoutExtension() = withDb { db ->
        listOf(
                "a.md" to null,
                "b.MD" to "application/octet-stream",
                "c.Markdown" to "text/plain",
                "Document" to "Text/Markdown; charset=UTF-8",
                "d" to "text/x-markdown",
            )
            .forEachIndexed { n, (name, type) ->
                val text = "# $n 现场记录\r\n\r\n**原文**\n- [ ] 待办"
                val bytes = ("\uFEFF" + text).toByteArray()
                val id = db.importDocument(bytes, name, type)
                assertEquals(id, db.importDocument(bytes, name, type))
                val doc = requireNotNull(db.document(id))
                assertEquals("markdown", doc.getString("kind"))
                assertEquals(text, doc.getString("text"))
                assertEquals(name, doc.getString("title"))
            }
        assertEquals(5, db.documents().length())
        val txt = db.importDocument("普通笔记".toByteArray(), "plain.txt", "text/plain")
        assertEquals("file", db.document(txt)!!.getString("kind"))
    }

    @Test
    fun preservesOffsetsAfterRestartAndRemovesSearchEntriesOnDelete() {
        val name = "md-" + UUID.randomUUID() + ".db"
        try {
            val text = ("# 开发文档\n".repeat(120)) + "\n**青岚试点** 周五到货\n"
            val id =
                Library(ctx, name).use {
                    it.importDocument(text.toByteArray(), "计划.md", "text/markdown")
                }
            Library(ctx, name).use { db ->
                assertEquals(text, db.document(id)!!.getString("text"))
                val hit = db.search("青岚", "").first()
                assertTrue(hit.offset > 0)
                assertTrue(text.startsWith(hit.text, hit.offset))
                db.delete(id)
                assertNull(db.document(id))
                assertTrue(db.search("青岚", "").isEmpty())
            }
        } finally {
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun rejectsInvalidDataWithoutSavingPartialNotes() = withDb { db ->
        fun reject(bytes: ByteArray, name: String, reason: String) {
            assertEquals(
                reason,
                runCatching { db.importDocument(bytes, name, "application/octet-stream") }
                    .exceptionOrNull()
                    ?.message,
            )
        }
        reject(byteArrayOf(-1, -2, 1), "invalid.md", "fileType")
        reject("a\u0000b".toByteArray(), "binary.md", "fileType")
        reject(" \n".toByteArray(), "empty.md", "noText")
        reject("hello".toByteArray(), "other.zip", "fileType")
        reject(ByteArray(2_000_001) { 65 }, "too-large.md", "fileLarge")
        assertEquals(0, db.documents().length())
    }
}
