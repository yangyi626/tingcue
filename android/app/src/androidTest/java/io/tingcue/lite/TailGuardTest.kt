// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TailGuardTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val inline = Executor { it.run() }
    private val start = 1320L * 16
    // Match the recorded timing pattern. No audio from the original meeting is required.
    private val clip = ByteArray(1320 * 32) { if (it in 228 * 32 until 760 * 32) 15 else 0 }
    private val edge = shortTailEdge(start, clip)!!

    private fun dbTest(block: (Library) -> Unit) {
        val name = "qa-tail-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            block(db)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    private fun TurnMetrics.times() =
        appendTo(obj("timings" to JSONObject())).getJSONObject("timings")

    @Test
    fun matchWatchdogAndPreserveEverythingBeforeAndAfter() = dbTest { db ->
        val wd = InputWatchdog()
        for (ms in 0 until 8080 step 40) {
            val frame = ShortArray(640) { if (ms < 2080) 3600 else 0 }
            assertEquals(ms == 8040, wd.shouldRestart(frame, frame.size, ms + 40L) { false })
        }
        assertEquals(2080L * 16, edge)
        assertEquals(edge, wd.total - wd.silentSamples)
        assertEquals(772 * 32, asrInput(clip).size)
        val id = db.start("周会", "zh")
        val first = "下一次验收定在周四。"
        val last = "测试负责人是小赵。"
        val received = mutableListOf<String>()
        var lost = 0
        var completed = 0
        val tr =
            CloudTranscript(db, id, inline, inline, inline, { _, _ -> "方案甲。" }, { completed++ })
        val metrics = TurnMetrics(0)
        tr.appendRoom(first, null, null, { TurnAction.NOTE }, { fail() }, liveTurn = 1) { s, _, _ ->
            received.add(s)
        }
        tr.appendRoom(
            "",
            clip,
            null,
            { TurnAction.NOTE },
            { fail() },
            liveTurn = 2,
            metrics = metrics,
            tailEdge = edge,
            onTailLoss = { lost++ },
        ) { s, _, a ->
            assertEquals(TurnAction.NOTE, a)
            received.add(s)
        }
        assertEquals(listOf(first, "方案甲。"), received)
        assertFalse(metrics.times().has("archiveQueuedMs"))
        tr.coach(2, "错误提示")
        repeat(2) { tr.inputReopened(InputRecovery.DIGITAL_SILENCE, wd.total, wd.silentSamples) }
        tr.coach(2, "迟到的提示")
        assertEquals(1, lost)
        assertTrue(metrics.times().has("tailWithheldMs"))
        assertFalse(metrics.times().has("archiveQueuedMs"))
        tr.nextSpeech()
        tr.appendRoom(last, null, null, { TurnAction.NOTE }, { fail() }, liveTurn = 3) { s, _, _ ->
            received.add(s)
        }
        tr.close()
        assertEquals(1, completed)
        val p = db.pending().single()
        assertEquals(first + "\n" + last, p.text)
        assertNotNull(db.saveArchive(p, "会议纪要", p.text))
        val rows = db.readMeeting(id)!!.getJSONArray("transcript")
        assertEquals(2, rows.length())
        assertEquals(first, rows.getString(0))
        assertEquals(last, rows.getString(1))
        assertEquals(id, db.search("验收", "周会").first().id)
        assertFalse(db.readMeeting(id).toString().contains("方案甲"))
        assertTrue(db.search("方案甲", "").isEmpty())
    }

    @Test
    fun recoveryBeforeCaptureOrLateScreeningAlsoProtectsStyle() = dbTest { db ->
        for (early in listOf(true, false)) {
            val id = db.start("测试", "zh")
            val work = ArrayDeque<Runnable>()
            val bad = "我更喜欢先说的是。"
            assertNotNull(styleExample(bad))
            var lost = 0
            var archive = 0
            val tr =
                CloudTranscript(
                    db,
                    id,
                    inline,
                    Executor { work.add(it) },
                    inline,
                    { _, _ -> bad },
                    { archive++ },
                )
            fun gap() = tr.inputReopened(InputRecovery.DIGITAL_SILENCE, edge + 639 + 96000, 96000)
            if (early) gap()
            tr.appendRoom(
                "",
                clip,
                start until 2440L * 16,
                { TurnAction.REPLY },
                { fail() },
                liveTurn = 1,
                tailEdge = edge,
                onTailLoss = { lost++ },
            ) { _, _, a ->
                assertEquals(TurnAction.PARTIAL, a)
            }
            if (!early) gap()
            tr.nextSpeech()
            tr.appendRoom("周三提交。", null, null, { TurnAction.NOTE }, { fail() }, liveTurn = 2) {
                _,
                _,
                _ ->
            }
            tr.close()
            work.removeLast().run()
            assertEquals(0, archive)
            work.removeFirst().run()
            assertEquals(1, archive)
            assertEquals(1, lost)
            val saved = db.pending().single { it.id == id }.text
            assertEquals("周三提交。", saved)
            assertNull(styleExample(saved))
        }
    }

    @Test
    fun legitimateAnswersRemainAndUnrelatedPausesReleaseInOrder() = dbTest { db ->
        val id = db.start("会议", "zh")
        val tr = CloudTranscript(db, id, inline, inline, inline, { _, _ -> error("draft") }, {})
        val expected = mutableListOf<String>()
        fun submit(text: String, recent: String = ""): TurnMetrics {
            val metrics = TurnMetrics(0)
            val number = expected.size + 1
            tr.appendRoom(
                text,
                null,
                null,
                { TurnAction.NOTE },
                { fail() },
                metrics = metrics,
                liveTurn = number,
                tailEdge = edge,
                recent = recent,
                onTailLoss = { fail(text) },
            ) { s, _, _ ->
                expected.add(s)
            }
            return metrics
        }
        val pending = submit("方案甲。")
        assertFalse(pending.times().has("archiveQueuedMs"))
        tr.inputReopened(InputRecovery.READ_ERROR, edge + 96000, 96000)
        tr.inputReopened(InputRecovery.DIGITAL_SILENCE, edge + 640 + 96000, 96000)
        tr.inputReopened(InputRecovery.DIGITAL_SILENCE, edge + 16000, 16000)
        tr.nextSpeech()
        assertTrue(pending.times().has("archiveQueuedMs"))
        for ((text, previous) in
            listOf(
                "同意。" to "",
                "我选方案甲。" to "",
                "我更喜欢先说结论。" to "",
                "周三交。" to "",
                "方案甲。" to "我们选哪个方案？",
                "Plan B." to "Which plan should we pick?",
            )) {
            assertTrue(text, submit(text, previous).times().has("archiveQueuedMs"))
        }
        tr.inputReopened(InputRecovery.DIGITAL_SILENCE, edge + 96000, 96000)
        tr.close()
        assertEquals(expected.joinToString("\n"), db.pending().single().text)
    }

    @Test
    fun noMatchingRestartOnCloseAndNoGateForRealLowVolume() = dbTest { db ->
        assertNull(shortTailEdge(start, clip.copyOf().apply { this[lastIndex] = 1 }))
        assertNull(shortTailEdge(start, ByteArray(440 * 32)))
        assertNull(shortTailEdge(start, clip.copyOf(clip.size - 1)))
        val id = db.start("QA", "en")
        val tr = CloudTranscript(db, id, inline, inline, inline, { _, _ -> "Option A." }, {})
        val m = TurnMetrics(0)
        tr.appendRoom(
            "",
            clip,
            null,
            { TurnAction.NOTE },
            { fail() },
            metrics = m,
            liveTurn = 1,
            tailEdge = edge,
        ) { _, _, _ ->
        }
        assertFalse(m.times().has("archiveQueuedMs"))
        tr.close()
        assertTrue(m.times().has("archiveQueuedMs"))
        assertEquals("Option A.", db.pending().single().text)
    }
}
