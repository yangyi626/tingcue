// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Production authorization, storage, evidence, revision and query paths with no model. */
class ProjectMemoryIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "project-${UUID.randomUUID()}.db"
    private var db = Library(context, name)
    private val memory
        get() = db.memory

    private val p
        get() = memory.board().getString("projectId")

    private val query = "星河项目什么时候上线？"
    private val old = "星河项目决定周五上线。"
    private val new = "星河项目上线日改到下周一。"

    private fun cmd(action: String, args: JSONObject) = memory.command("memory.$action", args)

    private fun enable(on: Boolean) = cmd("enable", obj("enabled" to on))

    private fun create() = cmd("create", obj("name" to "星河"))

    private fun select(id: String) = cmd("select", obj("projectId" to id))

    private fun source(doc: String) =
        obj(
            "projectId" to p,
            "docId" to doc,
            "version" to
                db.rows("SELECT updated FROM docs WHERE id=?", doc) { it.getLong(0) }.single(),
        )

    private fun cards() =
        memory.board().getJSONArray("reviews").let { a -> List(a.length()) { a.getJSONObject(it) } }

    private fun head(status: String) =
        cards().first { it.getJSONObject("card").getString("status") == status }

    private fun evidence(c: JSONObject) =
        obj(
            "projectId" to p,
            "factId" to c.getString("factId"),
            "revision" to c.getLong("revision"),
            "index" to 0,
        )

    private fun command(row: JSONObject, action: String = "confirm"): JSONObject {
        val card = row.getJSONObject("card")
        return obj(
            "schemaVersion" to 1,
            "requestId" to row.getString("requestId"),
            "factId" to card.getString("factId"),
            "expectedRevision" to card.getLong("revision"),
            "projectId" to p,
            "action" to action,
        )
    }

    private fun review(args: JSONObject) = cmd("review", args) as JSONObject

    private fun confirm(row: JSONObject): String {
        val args = command(row)
        if (!row.isNull("counterpart")) {
            assertEquals("DENIED", review(args).getString("error"))
            for (side in listOf("card", "counterpart")) {
                val citation = memory.citation(evidence(row.getJSONObject(side)))!!
                assertTrue(memory.shown(citation))
            }
        }
        val result = review(args)
        assertTrue(result.toString(), result.has("status"))
        assertEquals(result.toString(), review(args).toString())
        return result.getString("status")
    }

    private fun meeting(text: String, event: Long, audio: Boolean = false): String {
        val id = db.start("星河", "zh", scene = "discussion")
        db.exec("UPDATE meetings SET started=? WHERE id=?", event.toString(), id)
        db.exec("UPDATE meeting_context SET zone='Asia/Shanghai' WHERE meeting=?", id)
        db.roomLine(id, text, 1600L..14399L)
        if (audio) {
            db.beginRecording(id)
            val pcm = ShortArray(16000) { if (it % 64 < 32) 4096 else -4096 }
            db.segment(
                id,
                RecordingWriter.publish(db.audioDir(id).apply { mkdirs() }, 0L, pcm, pcm.size),
            )
            db.finishRecording(id, "ready", emptyList())
        }
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "星河", text)
        return id
    }

    private fun restart() {
        db.close()
        db = Library(context, name)
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(name)
        File(context.filesDir, "recordings-$name").deleteRecursively()
    }

    @Test
    fun realGrantsAndNativeReviewsInAllSixOrders() {
        assertFalse(memory.enabled)
        enable(true)
        for (order in listOf("012", "021", "102", "120", "201", "210")) {
            create()
            val monday = meeting(old, 1797814800000)
            val tuesday = meeting(new, 1797901200000)
            val copy =
                db.addDocument(UUID.randomUUID().toString(), "Monday.md", "file", listOf(old))
            assertTrue(db.search(query, "").isEmpty())
            for (i in order) {
                val doc = listOf(monday, tuesday, copy)[i.digitToInt()]
                val args = source(doc)
                cmd("extract", args)
                cmd("extract", args)
                val drafts =
                    cards().filter { it.getJSONObject("card").getString("status") == "draft" }
                if (drafts.isNotEmpty()) assertEquals("active", confirm(drafts.single()))
            }
            assertEquals(2, db.independentRoots(p))
            assertEquals(
                1,
                db.rows(
                        "SELECT count(DISTINCT root) FROM mc_source WHERE doc IN (?,?)",
                        monday,
                        copy,
                    ) {
                        it.getLong(0).toInt()
                    }
                    .single(),
            )
            assertEquals(order, listOf(new), db.search(query, "").map { it.text })
            restart()
            assertEquals(listOf(new), db.search(query, "").map { it.text })
            cmd("revoke", source(tuesday))
            assertTrue(db.search(query, "").isEmpty())
            assertTrue(db.recent().isEmpty())
            assertTrue(db.pinnedQuotes(monday, "zh").isEmpty())
        }
    }

    @Test
    fun revisionsRequireBothProofsAndConflictResolution() {
        enable(true)
        create()
        val a = meeting(old, 1797814800000)
        val b = meeting(new, 1797814800000)
        cmd("extract", source(a))
        assertEquals("active", confirm(head("draft")))
        cmd("rename", obj("projectId" to p, "name" to "新星河"))
        cmd("rename", obj("projectId" to p, "name" to "星河"))
        cmd("extract", source(b))
        assertEquals("conflict", confirm(head("draft")))
        assertTrue(db.search(query, "").isEmpty())
        assertEquals("active", confirm(head("conflict")))
        assertEquals(listOf(new), db.search(query, "").map { it.text })
        val oldCard = head("active")
        val stale = command(oldCard, "disable")
        db.revise(b, source(b).getLong("version"), "星河", true, "新的正文。")
        assertTrue(review(stale).has("error"))
        assertNull(memory.citation(evidence(oldCard.getJSONObject("card"))))
        assertTrue(db.search(query, "").isEmpty())
    }

    @Test
    fun authorizationDoesNotFollowNamesMovesOrOldVersions() {
        enable(true)
        create()
        val a = p
        val doc = meeting(old, 1797814800000)
        val grant = source(doc)
        cmd("extract", grant)
        confirm(head("draft"))
        create()
        val b = p
        assertNotEquals(a, b)
        assertTrue(db.search(query, "").isEmpty())
        assertTrue(runCatching { cmd("extract", source(doc)) }.isFailure)
        select(a)
        cmd("move", grant.put("targetProjectId", b))
        assertTrue(db.search(query, "").isEmpty())
        select(b)
        assertTrue(cards().isEmpty())
        assertTrue(db.search(query, "").isEmpty())
        cmd("extract", source(doc))
        assertTrue(db.search(query, "").isEmpty())
        confirm(head("draft"))
        assertEquals(listOf(old), db.search(query, "").map { it.text })
        enable(false)
        restart()
        assertFalse(memory.enabled)
        assertTrue(db.search(query, "").isEmpty())
        memory.erase()
        restart()
        assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
        assertNotNull(db.document(doc))
        assertTrue(db.rows("SELECT 1 FROM mc_fact") { true }.isEmpty())
    }

    @Test
    fun archivedAudioCannotFollowAnEditedOrSupersededFact() {
        enable(true)
        create()
        val a = meeting(old, 1797814800000, true)
        val b = meeting(new, 1797901200000, true)
        cmd("extract", source(a))
        confirm(head("draft"))
        val first = evidence(head("active").getJSONObject("card"))
        assertNotNull(memory.citation(first)!!.audio)
        cmd("extract", source(b))
        confirm(head("draft"))
        assertEquals(old, memory.citation(first)!!.quote)
        assertNull(memory.citation(first)!!.audio)
        val current = evidence(head("active").getJSONObject("card"))
        assertNotNull(memory.citation(current)!!.audio)
        db.revise(b, source(b).getLong("version"), "星河", true, "修订。$new")
        assertNull(memory.citation(current))
        assertTrue(db.rows("SELECT 1 FROM mc_audio WHERE doc=?", b) { true }.isEmpty())
    }

    @Test
    fun originalRangeStopsAtEndAndOnWithdrawal() {
        val ins = InstrumentationRegistry.getInstrumentation()
        enable(true)
        create()
        val a = meeting(old, 1797814800000, true)
        cmd("extract", source(a))
        val c = memory.citation(evidence(head("draft").getJSONObject("card")))!!
        val parts = db.parts(a)
        val errors = java.util.concurrent.atomic.AtomicInteger()
        val player = RecordingPlayback { errors.incrementAndGet() }
        fun position(): Long {
            var ms = -1L
            ins.runOnMainSync { if (player.id == a) ms = player.state().getLong("position") }
            return ms
        }
        fun await(check: (Long) -> Boolean) {
            val end = android.os.SystemClock.elapsedRealtime() + 4000
            while (!check(position())) {
                assertTrue(
                    "Playback did not reach expected state",
                    android.os.SystemClock.elapsedRealtime() < end,
                )
                Thread.sleep(10)
            }
        }
        try {
            for (stop in listOf(false, true)) {
                val range = c.audio!!
                ins.runOnMainSync {
                    player.play(
                        a,
                        parts,
                        range.startSample / 16,
                        if (stop) range.endSample / 16 else 400,
                    ) {
                        memory.generation.get() == c.generation
                    }
                }
                await { it in 120..390 }
                val before = android.os.SystemClock.elapsedRealtime()
                if (stop) cmd("revoke", source(a))
                await { it == -1L }
                val elapsed = android.os.SystemClock.elapsedRealtime() - before
                assertTrue(
                    "Audio played past boundary: $elapsed",
                    elapsed < if (stop) 250L else 540L,
                )
            }
            assertEquals(0, errors.get())
        } finally {
            ins.runOnMainSync { player.stop() }
        }
    }

    @Test
    fun originalAudioNeedsCurrentSourceAndRealSamples() {
        enable(true)
        create()
        val a = meeting(old, 1797814800000, true)
        cmd("extract", source(a))
        val arg = evidence(head("draft").getJSONObject("card"))
        val c = memory.citation(arg)!!
        assertEquals(AudioRange(a, 1600L, 14400L), c.audio)
        db.exec("INSERT INTO recording_quiet VALUES(?,2000,5000,'DIGITAL_SILENCE')", a)
        assertNull(memory.citation(arg)!!.audio)
        db.deleteAudio(a)
        assertEquals(old, memory.citation(arg)!!.quote)
        assertNull(memory.citation(arg)!!.audio)
        cmd("revoke", source(a))
        assertFalse(memory.shown(c))
        assertNull(memory.citation(arg))
    }
}
