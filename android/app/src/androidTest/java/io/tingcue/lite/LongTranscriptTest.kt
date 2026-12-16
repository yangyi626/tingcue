// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class LongTranscriptTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val inline = Executor { it.run() }

    @Test
    fun reversedStopCallbacksKeepTheSecondCorrectionOnItsOwnRow() {
        val name = "qa-stop-turns-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("", "zh")
            val pending = ArrayDeque<Runnable>()
            val rows = mutableListOf<org.json.JSONObject>()
            var archives = 0
            val transcript =
                CloudTranscript(
                    db,
                    id,
                    inline,
                    Executor { pending.add(it) },
                    inline,
                    { audio, _ -> "停止前第${audio.first()}段" },
                    { archives++ },
                )
            assertEquals(0, nextSpeechTurn(0, "idle"))
            assertEquals(2, nextSpeechTurn(nextSpeechTurn(0, "active"), "ending"))
            var turn = 0
            for (n in 1..2) {
                turn = nextSpeechTurn(turn, "ending")
                val captured = turn
                val start = (n - 1) * 16000L
                transcript.appendRoom(
                    "",
                    byteArrayOf(n.toByte(), 0),
                    start until start + 16000L,
                    { TurnAction.NOTE },
                    { fail("unavailable") },
                    liveTurn = captured,
                ) { text, _, _ ->
                    rows.add(obj("turn" to captured, "role" to "room", "text" to text))
                }
            }
            transcript.close()
            pending.removeLast().run()
            assertEquals(0, archives)
            pending.removeFirst().run()
            assertEquals(1, archives)
            assertEquals(listOf(2, 1), rows.map { it.getInt("turn") })
            rows.sortBy { it.getInt("turn") }
            val saved = db.savedTurns(id, 0).getJSONArray("lines")
            assertEquals(2, saved.length())
            assertEquals(16000L, saved.getJSONObject(1).getLong("start"))
            transcript.refreshLine(rows, saved.getJSONObject(1).getLong("n"), "第二段修订")
            assertEquals(listOf("停止前第1段", "第二段修订"), rows.map { it.getString("text") })
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun delayedLastTurnClosesOnceAfterOrderedWritesAndSurvivesReopen() {
        val name = "qa-long-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            val id = db.start("", "zh")
            val pending = ArrayDeque<Runnable>()
            val writes = ArrayDeque<Runnable>()
            val outcomes = mutableListOf<Boolean>()
            var archives = 0
            val transcript =
                CloudTranscript(
                    db,
                    id,
                    Executor { writes.add(it) },
                    Executor { pending.add(it) },
                    inline,
                    { audio, _ -> "交付标记第${audio[0].toInt() and 255}段" },
                    { archives++ },
                )
            // 30 minutes of sample offsets, not a wall-clock microphone test.
            for (i in 1..181) {
                val start = (i - 1) * 160000L
                transcript.appendRoom(
                    "",
                    byteArrayOf(i.toByte(), 0),
                    start until start + 16000L,
                    { TurnAction.NOTE },
                    { fail("unexpected failure") },
                    liveTurn = i,
                ) { _, _, action ->
                    assertEquals(TurnAction.NOTE, action)
                }
                if (i % 2 == 0) {
                    pending.removeLast().run()
                    pending.removeFirst().run()
                    while (writes.isNotEmpty()) writes.removeFirst().run()
                }
            }
            transcript.close { outcomes.add(it) }
            transcript.close { fail("duplicate close") }
            assertTrue(outcomes.isEmpty())
            assertEquals(0, archives)
            assertTrue(db.pending().isEmpty())
            pending.removeFirst().run()
            assertTrue(outcomes.isEmpty())
            writes.removeFirst().run()
            assertTrue(outcomes.isEmpty())
            writes.removeFirst().run()
            assertEquals(1, archives)
            assertEquals(listOf(true), outcomes)
            assertTrue(writes.isEmpty())
            val expected = (1..181).map { "交付标记第${it}段" }
            db.close()
            db = Library(ctx, name)
            assertEquals(expected, db.pending().single().text.lines())
            var cursor = 0L
            val found = mutableListOf<String>()
            do {
                val page = db.savedTurns(id, cursor)
                val items = page.getJSONArray("lines")
                assertTrue(items.length() in 1..25)
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    assertTrue(item.getLong("n") > cursor)
                    cursor = item.getLong("n")
                    assertEquals(found.size * 160000L, item.getLong("start"))
                    found.add(item.getString("text"))
                }
            } while (page.getBoolean("more"))
            assertEquals(expected, found)
            db.delete(id)
            assertEquals(0, db.savedTurns(id, 0).getJSONArray("lines").length())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun savedHistoryExcludesOtherMeetingsAndAdviceAndUsesStableIds() {
        val name = "qa-saved-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("", "zh")
            val other = db.start("", "zh")
            repeat(26) {
                db.roomLine(id, "同一句")
                db.line(id, "coach", "不要混入")
                db.roomLine(other, "另一场")
            }
            val first = db.savedTurns(id, 0)
            assertTrue(first.getBoolean("more"))
            val rows = first.getJSONArray("lines")
            assertEquals(25, rows.length())
            assertTrue(rows.getJSONObject(0).isNull("start"))
            val cursor = rows.getJSONObject(24).getLong("n")
            db.roomLine(id, "最后一句")
            val next = db.savedTurns(id, cursor)
            assertFalse(next.getBoolean("more"))
            val tail = next.getJSONArray("lines")
            assertEquals(2, tail.length())
            assertEquals("同一句", tail.getJSONObject(0).getString("text"))
            assertEquals("最后一句", tail.getJSONObject(1).getString("text"))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun writeFailureReleasesCallerWithoutFalseSuccess() {
        val name = "qa-failure-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            for (stage in listOf("turns", "meetings")) {
                val id = db.start("", "zh")
                val event = if (stage == "turns") "INSERT" else "UPDATE"
                db.exec(
                    "CREATE TRIGGER fail_write BEFORE $event ON $stage BEGIN SELECT RAISE(ABORT, 'simulated'); END"
                )
                val result = mutableListOf<Boolean>()
                val tr = CloudTranscript(db, id, inline, inline, inline, { _, _ -> "会议决定" }, {})
                tr.appendRoom("", byteArrayOf(1, 0), null, { TurnAction.NOTE }, { fail() }) {
                    _,
                    _,
                    _ ->
                }
                tr.close { result.add(it) }
                tr.close { fail("double close") }
                assertEquals(listOf(false), result)
                db.exec("DROP TRIGGER fail_write")
            }
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun aRejectedPersistenceJobStillClosesOnceWithoutStartingAnArchive() {
        for (rejectAt in 1..2) {
            val name = "reject-${UUID.randomUUID()}.db"
            val db = Library(ctx, name)
            try {
                val id = db.start("", "zh")
                val closed = mutableListOf<Boolean>()
                var archives = 0
                var attempt = 0
                val writes = Executor {
                    if (++attempt == rejectAt)
                        throw java.util.concurrent.RejectedExecutionException()
                    it.run()
                }
                val pipe =
                    CloudTranscript(
                        db,
                        id,
                        writes,
                        inline,
                        inline,
                        { _, _ -> "验收原文" },
                        { archives++ },
                    )
                pipe.appendRoom(
                    "",
                    byteArrayOf(1, 0),
                    null,
                    { TurnAction.NOTE },
                    { fail() },
                    liveTurn = 1,
                ) { _, _, _ ->
                }
                pipe.close { closed.add(it) }
                pipe.close { fail("double completion") }
                assertEquals(listOf(false), closed)
                assertEquals(0, archives)
                assertEquals(2, attempt)
                assertEquals(
                    if (rejectAt == 1) 0 else 1,
                    db.savedTurns(id, 0).getJSONArray("lines").length(),
                )
            } finally {
                db.close()
                ctx.deleteDatabase(name)
            }
        }
    }

    @Test
    fun aFailedRoomTransactionCannotLeaveOrphanAdviceOrStartAnArchive() {
        val name = "orphan-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        try {
            val id = db.start("", "zh")
            db.exec(
                "CREATE TRIGGER bad_row BEFORE INSERT ON turns WHEN NEW.role='room' AND NEW.body='第一句' BEGIN SELECT RAISE(ABORT,'simulated'); END"
            )
            val writes = ArrayDeque<Runnable>()
            val closed = mutableListOf<Boolean>()
            var archives = 0
            val pipe =
                CloudTranscript(
                    db,
                    id,
                    Executor { writes.add(it) },
                    inline,
                    inline,
                    { _, _ -> error("no network") },
                    { archives++ },
                )
            for (n in 1..2) {
                pipe.appendRoom(
                    if (n == 1) "第一句" else "第二句",
                    null,
                    null,
                    { TurnAction.REPLY },
                    { fail() },
                    liveTurn = n,
                ) { _, _, _ ->
                    pipe.coach(n, "建议$n")
                }
            }
            pipe.close { closed.add(it) }
            while (writes.isNotEmpty()) writes.removeFirst().run()
            assertEquals(listOf(false), closed)
            assertEquals(0, archives)
            assertEquals(
                listOf("第二句", "建议2"),
                db.readRows("SELECT body FROM turns WHERE meeting=? ORDER BY n", id) {
                    it.getText(0)
                },
            )
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
