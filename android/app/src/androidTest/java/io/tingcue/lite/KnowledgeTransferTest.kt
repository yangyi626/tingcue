// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class KnowledgeTransferTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "transfer-" + UUID.randomUUID() + ".db"
    private val db = Library(ctx, name)

    @After
    fun clean() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun source(id: String, statement: String = "Protect supplies") {
        db.addDocument(id, "Plan.pdf", "file", listOf("🔍", "Cover before rain."), "Atlas")
        val chunk =
            db.rows("SELECT n FROM chunks WHERE doc=? AND page=2", id) { it.getLong(0) }.single()
        FileInsights.save(
            db,
            id,
            db.document(id)!!.getLong("updated"),
            JSONArray()
                .put(
                    obj(
                        "chunk" to chunk,
                        "quote" to "Cover before rain.",
                        "statement" to statement,
                        "scope" to "Rain",
                        "offset" to 4,
                    )
                ),
        )
    }

    @Test
    fun interruptedRestoreRollsBackThenReconcilesAndRetriesWithoutDuplicates() {
        source("a")
        source("b")
        val data = KnowledgeTransfer.snapshot(db, listOf("a", "b"))
        assertFalse(data.toString().contains("Cover before rain."))
        db.exec("DELETE FROM file_insights")
        db.exec("UPDATE chunks SET n=n+100")
        db.exec("UPDATE idx SET rowid=rowid+100,words=''")
        db.exec(
            "CREATE TRIGGER fail BEFORE INSERT ON file_insights WHEN new.doc='b' BEGIN SELECT RAISE(ABORT,'synthetic'); END"
        )
        assertTrue(runCatching { KnowledgeTransfer.restore(db, data) }.isFailure)
        assertEquals(0, FileInsights.graph(db).length())
        assertTrue(db.search("Protect", "Atlas").isEmpty())
        db.exec("DROP TRIGGER fail")
        val a = data.sources.first()
        val bad = a.copy(items = listOf(a.items.single().copy(offset = 5, length = 5)))
        assertTrue(
            runCatching { KnowledgeTransfer.restore(db, data.copy(sources = listOf(bad))) }
                .isFailure
        )
        assertEquals(2, KnowledgeTransfer.restore(db, data))
        assertEquals(data, KnowledgeTransfer.snapshot(db, listOf("a", "b")))
        assertEquals(0, KnowledgeTransfer.restore(db, data))
        assertEquals(2, FileInsights.graph(db).length())
        assertEquals(
            setOf("a", "b"),
            db.search("Protect", "Atlas", browse = true).map { it.id }.toSet(),
        )
        // Live recall intentionally collapses identical passages.
        assertEquals(1, db.search("Protect", "Atlas").size)
        assertEquals(2, db.search("Protect", "Atlas").first().page)
        assertEquals(0, db.tasks().length())
        assertTrue(runCatching { KnowledgeTransfer.restore(db, data.copy(schema = 2)) }.isFailure)
        db.delete("a")
        assertTrue(runCatching { KnowledgeTransfer.restore(db, data) }.isFailure)
        assertNull(db.document("a"))
        assertEquals(1, FileInsights.graph(db).length())
    }

    @Test
    fun neverOverwritesLocalEditsOrWidensProjectAccess() {
        source("a")
        val snapshot = KnowledgeTransfer.snapshot(db, listOf("a"))
        val v = db.document("a")!!.getLong("updated")
        FileInsights.save(db, "a", v, JSONArray())
        assertTrue(runCatching { KnowledgeTransfer.restore(db, snapshot) }.isFailure)
        db.revise("a", db.document("a")!!.getLong("updated"), "Other", false, null)
        assertTrue(runCatching { KnowledgeTransfer.restore(db, snapshot) }.isFailure)
        assertTrue(db.search("Protect", "Atlas").isEmpty())
        assertEquals(0, FileInsights.graph(db).length())
    }

    @Test
    fun rejectsSensitiveFieldsAndDoesNotCopyOtherTables() {
        source("a", "配对码 000000")
        source("b", "API key = synthetic")
        for (id in listOf("a", "b")) assertTrue(
            runCatching { KnowledgeTransfer.snapshot(db, listOf(id)) }.isFailure
        )
        source("c")
        db.exec("INSERT INTO prefs(text) VALUES('private-synthetic')")
        assertFalse(
            KnowledgeTransfer.snapshot(db, listOf("c")).toString().contains("private-synthetic")
        )
    }
}
