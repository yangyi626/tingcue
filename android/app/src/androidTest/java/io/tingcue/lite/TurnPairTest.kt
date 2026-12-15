// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Optional synthetic adjacent turns. Exercises the joint decision, second look and actual archive
 * policy. No microphone, TTS, speaker embedding or end-to-end latency claims here.
 */
class TurnPairTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext

    private fun pairs() =
        JSONArray(ins.context.assets.open("turn-pairs.json").bufferedReader().use { it.readText() })

    @Test
    fun onlyOneAdjacentScreenedSegmentInTheSameSession() {
        val speech = AdjacentSpeech(5000)
        val handoff = "小陈，下一题请你回答。"
        assertEquals("", speech.before(5500))
        speech.resolve(handoff, TurnAction.NOTE)
        assertEquals(handoff, speech.before(5600))
        assertEquals("", speech.before(13001))
        assertEquals("", speech.before(3000))
        for (status in listOf(TurnAction.BACKGROUND, TurnAction.DROP, TurnAction.PARTIAL)) {
            val denied = AdjacentSpeech(6100)
            denied.resolve(handoff, status)
            assertEquals("", denied.before(6400))
        }
        assertEquals("", AdjacentSpeech(7000).before(7400))
        val conflict = obj("projectUncertain" to true)
        TurnRouting.attach(conflict, handoff)
        assertFalse(conflict.has("leadIn"))
        for (plain in listOf("小陈提到试点风险。", "We start on Friday.", "问卷还没做完。")) {
            val input = obj()
            TurnRouting.attach(input, plain)
            assertFalse(input.has("leadIn"))
        }
        assertTrue(ReplyReview.hasVeto("评估是否延期。"))
        assertFalse(ReplyReview.hasVeto("请你评估是否延期。"))
        assertFalse(ReplyReview.hasVeto("评估延期风险，怎么做？"))
        assertFalse(TurnRouting.introducing("问卷读完了，现在请大家表态。"))
        val quote = obj()
        TurnRouting.attach(quote, "接下来我念一下调查问卷。")
        assertTrue(TurnRouting.quote(quote))
        assertTrue(ReplyReview.hasVeto("Which one? We already chose the west site."))
        assertFalse(ReplyReview.hasVeto("Which one have we already picked"))
        assertFalse(ReplyReview.hasVeto("Which one? We already chose one. What comes next?"))
    }

    @Test
    fun aMissingObjectAndAFlatTailCannotAuthorizePlaybackOrEnterNotes() {
        val tail = ByteArray(320 * 32)
        val cut = "预算减少一半，你建议先保留。"
        val complete = "预算减少一半，你建议先保留什么功能？"
        assertTrue(ReplyReview.hasVeto(cut))
        assertTrue(ReplyReview.lostTail(cut, tail))
        assertTrue(ReplyReview.lostTail("With less money, should we keep.", tail))
        assertFalse(ReplyReview.lostTail(cut, tail.copyOf(tail.size - 2)))
        assertFalse(ReplyReview.lostTail(cut, tail.clone().apply { this[0] = 1 }))
        for (q in
            listOf(
                complete,
                "Which feature should we keep",
                "Which feature should we keep?",
                "你建议先保留？",
            )) {
            assertFalse(q, ReplyReview.lostTail(q, tail))
            assertFalse(q, ReplyReview.hasVeto(q))
        }
        val name = "qa-tail-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val transcript =
                CloudTranscript(db, db.start("", "zh"), inline, inline, inline, { _, _ -> "" }, {})
            val agent = Agent(Credentials(ctx, "qa-no-requests"))
            val resolved = mutableListOf<Pair<String, TurnAction>>()
            for ((i, text) in listOf(cut, complete).withIndex()) {
                transcript.appendRoom(
                    text,
                    null,
                    null,
                    { value ->
                        TurnRouting.decide(
                            agent,
                            obj("utterance" to value),
                            "zh",
                            TurnMetrics(0L),
                            LiveDecision(TurnAction.REPLY, "只保留离线验票。"),
                            true,
                            ReplyReview.lostTail(value, tail),
                        ) {
                            fail()
                        }
                    },
                    { fail() },
                    liveTurn = i + 1,
                ) { value, _, action ->
                    resolved.add(value to action)
                }
            }
            transcript.close()
            assertEquals(listOf(cut to TurnAction.PARTIAL, complete to TurnAction.REPLY), resolved)
            assertEquals(complete, db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun assignedFloorOnlyVetoesTheAdjacentQuestionAndNeverRescuesChatter() {
        val cases = pairs()
        repeat(cases.length()) { i ->
            val row = cases.getJSONArray(i)
            assertEquals(
                "row $i",
                row.getString(0) == "directed",
                TurnRouting.reserved(row.getString(1), row.getString(2)),
            )
        }
        val q = "你希望怎么优化？"
        for (prior in listOf("请你谈谈。", "小张说完了。", "请大家回答。", "小周，你觉得可行吗？")) assertFalse(
            prior,
            TurnRouting.reserved(prior, q),
        )
        val handoff = "接下来请王主任谈谈。"
        assertTrue(TurnRouting.reserved(handoff, q))
        assertFalse(TurnRouting.reserved(handoff, "换个话题，你们准备什么时候上线？"))
        val agent = Agent(Credentials(ctx, "qa-no-requests"))
        val context = obj("utterance" to q, "leadIn" to handoff)
        for (action in
            listOf(TurnAction.BACKGROUND, TurnAction.DROP, TurnAction.REPLY, TurnAction.NOTE)) {
            val live = LiveDecision(action, if (action == TurnAction.REPLY) "不应播出" else "")
            val result =
                TurnRouting.decide(agent, context, "zh", TurnMetrics(0L), live, true, false) {
                    fail()
                }
            assertEquals(if (action == TurnAction.REPLY) TurnAction.NOTE else action, result)
        }
    }

    @Test
    fun settledCannotBeReadAloudOrPromotedByASecondCall() {
        val question = "要选哪一个？"
        val answer = checkNotNull(LiveDecision.parse("PASS", question))
        assertTrue(answer.settled)
        assertEquals("", answer.sentence)
        for (output in listOf("PASS|播报", "REPLY|PASS", "PASS\nREPLY|A", "PASS NOTE")) assertNull(
            LiveDecision.parse(output, question)
        )
        val metrics = TurnMetrics(0L) { 17L }
        val agent = Agent(Credentials(ctx, "qa-no-requests"))
        val context = obj("utterance" to question)
        assertEquals(
            TurnAction.NOTE,
            TurnRouting.decide(agent, context, "zh", metrics, answer, true, false) { fail() },
        )
        val report = metrics.appendTo(obj("timings" to obj()))
        assertEquals(17, report.getJSONObject("timings").getInt("settledMs"))
        assertFalse(report.toString().contains(question))
        assertEquals(
            TurnAction.PARTIAL,
            TurnRouting.decide(agent, context, "zh", metrics, answer, false, true) { fail() },
        )
        assertFalse(CueEvidence.supported("由项目负责人决定。", obj("question" to "谁来决定上线？")))
        assertTrue(CueEvidence.supported("由项目负责人决定。", obj("previous" to "项目负责人负责最终审批。")))
        assertTrue(
            CueEvidence.guidance(obj("question" to "什么时候交？", "previous" to "改到周二")).isNotEmpty()
        )
        assertTrue(
            CueEvidence.guidance(obj("question" to "原定哪天交？", "previous" to "改到周二")).isEmpty()
        )
        assertFalse(CueEvidence.supported("以会议通知为准。", obj("previous" to "周五提交。")))
        assertTrue(CueEvidence.supported("以会议通知为准。", obj("previous" to "以会议通知为准。")))
    }

    @Test fun adjacentTurns() = checkPairs(false)

    @Test fun screenBothSegments() = checkPairs(true)

    private fun checkPairs(both: Boolean) {
        val file = File(ctx.cacheDir, "qa-pairs-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-pairs")
        val agent = Agent(keys)
        val name = "pairs-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        val results = JSONArray()
        val missed = mutableListOf<Int>()
        val expectedArchive = mutableListOf<String>()
        try {
            keys.save(file.readText().trim())
            file.delete()
            val cases = pairs()
            assertEquals(30, cases.length())
            val inline = Executor { it.run() }
            val transcript =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    inline,
                    inline,
                    { _, _ -> error("text only") },
                    {},
                )
            fun evaluate(
                i: Int,
                kind: String,
                text: String,
                previous: String,
                leadIn: String,
                lang: String,
                expected: TurnAction,
            ): TurnAction {
                if (expected == TurnAction.NOTE || expected == TurnAction.REPLY)
                    expectedArchive.add(text)
                val start = SystemClock.elapsedRealtime()
                val metrics = TurnMetrics(start)
                val context =
                    obj(
                        "utterance" to text,
                        "scene" to "discussion",
                        "topic" to "",
                        "previous" to previous,
                        "voiceHint" to "unknown",
                    )
                val input =
                    obj(
                        "question" to text,
                        "scene" to "discussion",
                        "topic" to "",
                        "previous" to previous,
                        "priorCue" to "",
                        "preferences" to JSONArray(),
                        "references" to JSONArray(),
                        "voiceHint" to "unknown",
                    )
                TurnRouting.attach(input, leadIn)
                TurnRouting.attach(context, leadIn)
                var live: LiveDecision? = null
                var failed = false
                var action: TurnAction? = null
                transcript.appendRoom(
                    text,
                    null,
                    null,
                    {
                        if (!ReplyReview.hasVeto(text))
                            live =
                                LiveDecision.attempt(metrics) { agent.decide(input, lang, metrics) }
                        TurnRouting.decide(agent, context, lang, metrics, live, true, false) {}
                    },
                    { failed = true },
                    metrics = metrics,
                ) { _, _, actual ->
                    action = actual
                    val ok =
                        !failed &&
                            (actual == expected ||
                                (expected == TurnAction.BACKGROUND && actual == TurnAction.DROP))
                    if (!ok) missed.add(i)
                    results.put(
                        metrics.appendTo(
                            obj(
                                "id" to i,
                                "kind" to kind,
                                "first" to live?.action?.name,
                                "action" to actual.name,
                                "ok" to ok,
                                "answer" to live?.sentence,
                                "ms" to SystemClock.elapsedRealtime() - start,
                                "timings" to obj(),
                            )
                        )
                    )
                }
                return checkNotNull(action)
            }
            repeat(cases.length()) { i ->
                val row = cases.getJSONArray(i)
                val previous = row.getString(1)
                val text = row.getString(2)
                val kind = row.getString(0)
                val lang = if (text.first().code < 128) "en" else "zh"
                val previousAction =
                    if (both)
                        evaluate(
                            i,
                            "prefix",
                            previous,
                            "",
                            "",
                            lang,
                            TurnAction.valueOf(row.optString(4, "NOTE")),
                        )
                    else TurnAction.NOTE
                val previousSlot = AdjacentSpeech(1000L).apply { resolve(previous, previousAction) }
                val acceptedPrevious = previousSlot.before(1600L)
                evaluate(
                    i,
                    kind,
                    text,
                    acceptedPrevious,
                    acceptedPrevious,
                    lang,
                    TurnAction.valueOf(row.getString(3)),
                )
            }
            transcript.close()
            assertEquals(if (both) 2 * cases.length() else cases.length(), results.length())
            assertTrue("Incorrect turn decisions: $missed", missed.isEmpty())
            assertEquals(expectedArchive.joinToString("\n"), db.pending().single().text)
        } finally {
            file.delete()
            keys.save("")
            db.close()
            ctx.deleteDatabase(name)
            File(ctx.cacheDir, "qa-pairs-results.json").writeText(results.toString())
        }
    }
}
