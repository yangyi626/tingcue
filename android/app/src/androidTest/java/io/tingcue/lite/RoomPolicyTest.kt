// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class RoomPolicyTest {
    private val ins = InstrumentationRegistry.getInstrumentation()

    @Test
    fun vetoAndEchoAreNarrow() {
        val window = PlaybackWindow()
        val text = "先保留离线验票。"
        window.started(text, 1000)
        window.finished(2600)
        assertEquals("", window.overlapping(100, 920))
        assertEquals("", window.overlapping(3200, 4200))
        assertTrue(PlaybackWindow.isEcho("先保留离线验票", window.overlapping(1200, 2400)))
        assertFalse(PlaybackWindow.isEcho("先不保留离线验票", text))
        assertFalse(PlaybackWindow.isEcho("预算上限15万", "预算上限1.5万"))
        assertEquals(
            TurnAction.NOTE,
            ReplyReview.decide("王经理，你能说明原因吗？", TurnAction.REPLY) { error("review") },
        )
        assertEquals(
            TurnAction.NOTE,
            ReplyReview.decide("先做什么？我选第一项。", TurnAction.REPLY) { error("review") },
        )
        assertFalse(ReplyReview.hasVeto("我认为先做试点，大家怎么看？"))
        assertFalse(ReplyReview.hasVeto("先保留哪个功能？"))
    }

    @Test
    fun screenThirtySyntheticTurns() {
        val file = File(ins.targetContext.cacheDir, "qa-room-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ins.targetContext, "qa-room")
        val agent = Agent(keys)
        val errors = mutableListOf<String>()
        val dbName = "room-policy-" + java.util.UUID.randomUUID() + ".db"
        val library = Library(ins.targetContext, dbName)
        try {
            keys.save(file.readText().trim())
            file.delete()
            val cases =
                JSONArray(
                    ins.context.assets.open("room-cases.json").bufferedReader().use {
                        it.readText()
                    }
                )
            assertEquals(30, cases.length())
            val inline = java.util.concurrent.Executor { it.run() }
            val meeting = library.start("", "zh")
            val transcript =
                CloudTranscript(
                    library,
                    meeting,
                    inline,
                    inline,
                    inline,
                    { _, _ -> error("text fixtures") },
                    {},
                )
            val keep = mutableListOf<String>()
            for (i in 0 until cases.length()) {
                val row = cases.getJSONArray(i)
                val expected = TurnAction.valueOf(row.getString(3))
                val text = row.getString(2)
                if (expected == TurnAction.NOTE) keep.add(text)
                val context =
                    obj(
                        "previous" to row.getString(1),
                        "utterance" to text,
                        "scene" to "discussion",
                    )
                fun classify(task: String) =
                    TurnAction.valueOf(agent.generate(task, context, "zh").trim())
                transcript.appendRoom(
                    text,
                    null,
                    null,
                    { candidate ->
                        if (PlaybackWindow.isEcho(candidate, row.optString(4))) TurnAction.DROP
                        else
                            ReplyReview.decide(candidate, classify("relevance")) {
                                classify("review")
                            }
                    },
                    { errors.add("request $i") },
                ) { _, _, actual ->
                    val excluded = expected == TurnAction.BACKGROUND || expected == TurnAction.DROP
                    if (
                        actual != expected &&
                            !(excluded && actual in setOf(TurnAction.DROP, TurnAction.BACKGROUND))
                    ) {
                        errors.add("$i " + row.getString(0) + " expected=$expected actual=$actual")
                    }
                }
            }
            transcript.close()
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(keep.joinToString("\n"), library.pending().single().text)
        } finally {
            keys.save("")
            file.delete()
            library.close()
            ins.targetContext.deleteDatabase(dbName)
        }
    }
}
