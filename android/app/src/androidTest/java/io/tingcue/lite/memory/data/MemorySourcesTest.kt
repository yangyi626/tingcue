// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.*
import org.junit.Assert.*

class MemorySourcesTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "sources-${UUID.randomUUID()}.db"
    private val db = Library(ctx, name)

    @After
    fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun scopesAndMove() =
        db.transaction {
            db.migrateMemoryData()
            val a = db.newMemoryProject("Atlas")
            val b = db.newMemoryProject("Atlas")
            val c = db.newMemoryProject("atlas")
            val u = db.ungroupedMemoryProject()
            assertEquals(4, setOf(a, b, c, u).size)
            db.insertDocument("x", "title", "file", listOf("🔍", "甲乙"))
            val original = db.bindMemorySource("x", a, listOf("🔍", "甲乙"))
            val ref = db.memoryEvidence(a, "x", TextRange(2, 1, 1))!!
            assertEquals(learningKey("乙"), ref.digest)
            assertNull(db.memoryEvidence(a, "x", TextRange(1, 0, 1)))
            for (id in listOf(b, c, u)) assertNull(db.memoryEvidence(id, "x", ref.text!!))
            db.renameMemoryProject(a, "North")
            assertEquals(ref, db.memoryEvidence(a, "x", ref.text!!))
            val epoch = db.memoryEpoch(a)
            assertEquals(original, db.bindMemorySource("x", b, listOf("🔍", "甲乙")))
            assertTrue(db.memoryEpoch(a) > epoch)
            assertNull(db.memoryEvidence(a, "x", ref.text!!))
            assertEquals(original.rootId, db.memoryEvidence(b, "x", ref.text!!)!!.rootId)
            Log.i(
                "MemoryA",
                "a=$a b=$b c=$c ungrouped=$u before=$epoch after=${db.memoryEpoch(a)} moved=$original",
            )
            Unit
        }

    @Test
    fun copiesCountByVerifiedRoot() =
        db.transaction {
            db.migrateMemoryData()
            val a = db.newMemoryProject("Team")
            fun add(doc: String, body: String, key: String? = null): MemoryOrigin {
                db.insertDocument(doc, "title", "file", listOf(body))
                return db.bindMemorySource(doc, a, listOf(body), key).also {
                    Log.i("MemoryA", "$doc $it count=${db.independentRoots(a)}")
                }
            }
            val first = add("meeting", "original", "meeting:1")
            assertEquals(first.rootId, add("transcript", "text", "meeting:1").rootId)
            assertEquals(first.rootId, add("export", "## text", "meeting:1").rootId)
            assertEquals(first.rootId, add("duplicate", "## text").rootId)
            add("similar", "## text!")
            assertEquals(1, db.independentRoots(a))
            add("second", "original", "meeting:2")
            assertEquals(2, db.independentRoots(a))
            add("ambiguous", "original")
            assertEquals(2, db.independentRoots(a))
        }
}
