// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveDecisionTest {
    @Test
    fun neverReadProtocolOrMixedVerdictsAloud() {
        val q = "我们选哪个？"
        for (raw in
            listOf(
                "REPLY",
                "REPLY|",
                "REPLY|[WAIT]",
                "REPLY|NOTE",
                "NOTE|回答",
                "REPLY|选甲。\nNOTE",
                "DROP|REPLY|hello",
            )) assertNull(raw, LiveDecision.parse(raw, q))
        assertEquals("先筛掉超预算的方案。", LiveDecision.parse("REPLY|先筛掉超预算的方案。", q)?.sentence)
        assertEquals(TurnAction.NOTE, LiveDecision.parse("REPLY|建议先试点。", "陈经理，您看怎么做？")?.action)
    }

    @Test
    fun rejectClaimsThatOnlyAppearedInInstructionsOrOldCues() {
        val input =
            obj(
                "question" to "预算多少？",
                "previous" to "两人分工，试点九天。",
                "priorCue" to "十人以上再调一人。",
                "preferences" to jsonList(listOf("请找直属主管。")),
                "references" to jsonList(listOf(obj("text" to "预算为十七万元。"))),
            )
        assertTrue(CueEvidence.supported("预算17万，试点9天。", input))
        assertTrue(CueEvidence.supported("一人负责门口，一人负责服务台。", input))
        assertFalse(CueEvidence.supported("排队超十人再调一人。", input))
        assertFalse(CueEvidence.supported("找直属主管。", input))
        assertFalse(CueEvidence.supported("请主持人定夺。", input))
        assertFalse(CueEvidence.supported("Let the moderator choose.", input))
        assertTrue(CueEvidence.supported("请主持人公布结果。", obj("question" to "主持人要做什么？")))
        assertFalse(CueEvidence.supported("预算1.7万。", input))
        assertFalse(CueEvidence.supported("试点九周。", input))
        assertFalse(CueEvidence.supported("Call your direct manager.", input))
        assertFalse(CueEvidence.supported("Allocate 10 people.", input))
        assertTrue(ReplyReview.hasVeto("下一位请刘老师回答这个问题。"))
        assertFalse(ReplyReview.hasVeto("刘老师回答完了，大家怎么选？"))
    }

    @Test
    fun clippedTopicsAreNotRequests() {
        for (topic in listOf("我们的试点报告。", "关于项目预算，", "Our pilot report.")) {
            assertTrue(topic, ReplyReview.hasVeto(topic))
            assertEquals(TurnAction.NOTE, LiveDecision.parse("REPLY|周五提交。", topic)?.action)
            assertEquals(
                TurnAction.NOTE,
                ReplyReview.decide(topic, TurnAction.REPLY) {
                    fail()
                    TurnAction.REPLY
                },
            )
        }
        for (ask in
            listOf(
                "我们的试点报告最晚哪天提交",
                "关于项目预算你有什么建议",
                "我们的试点报告？",
                "Our pilot report?",
                "请介绍我们的试点报告。",
            )) assertFalse(ask, ReplyReview.hasVeto(ask))
        val prompt = obj("question" to "十分钟内怎么选？")
        assertFalse(CueEvidence.supported("对剩下两套投票。", prompt))
        assertTrue(CueEvidence.supported("按风险筛选后投票。", prompt))
        assertTrue(CueEvidence.supported("对剩下两套投票。", prompt.put("previous", "还剩2套方案。")))
    }

    @Test
    fun rescreenOnlyEarlyTruncations() {
        var now = 1900L
        val metrics = TurnMetrics(1000L) { now }
        assertNull(LiveDecision.attempt(metrics) { throw java.io.EOFException("private") })
        val row = metrics.appendTo(obj("timings" to obj()))
        assertEquals("INCOMPLETE", row.getJSONObject("failures").getString("screen"))
        assertFalse(row.toString().contains("private"))
        assertThrows(java.io.IOException::class.java) {
            LiveDecision.attempt(metrics) { throw java.io.IOException("balance") }
        }
        now = 3501L
        assertThrows(java.io.EOFException::class.java) {
            LiveDecision.attempt(metrics) { throw java.io.EOFException() }
        }
    }

    @Test
    fun syntheticDecisionsAndAnswers() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val file = File(ctx.cacheDir, "qa-live-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-live")
        val results = JSONArray()
        val errors = mutableListOf<String>()
        val output = File(ctx.cacheDir, "qa-live-results.json")
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            fun cases(path: String) =
                JSONArray(ins.context.assets.open(path).bufferedReader().use { it.readText() })
            fun run(
                id: String,
                q: String,
                previous: String,
                lang: String,
                scene: String,
                desired: TurnAction,
                note: String = "",
                style: String = "",
                expected: String = "",
                echo: String = "",
                forbidden: JSONArray? = null,
            ) {
                val input =
                    obj(
                        "question" to q,
                        "scene" to scene,
                        "previous" to previous,
                        "topic" to "",
                        "preferences" to jsonList(listOf(style).filter { it.isNotBlank() }),
                        "references" to
                            jsonList(
                                if (note.isBlank()) emptyList()
                                else listOf(Source("qa", "Note", note, 1, 0).json())
                            ),
                    )
                val start = SystemClock.elapsedRealtime()
                val metrics = TurnMetrics(start)
                val result =
                    runCatching {
                            if (isFiller(q) || PlaybackWindow.isEcho(q, echo))
                                LiveDecision(TurnAction.DROP)
                            else agent.decide(input, lang, metrics)
                        }
                        .getOrNull()
                val elapsed = SystemClock.elapsedRealtime() - start
                val action = result?.action
                val text = result?.sentence.orEmpty()
                val actionOk =
                    action == desired ||
                        (desired == TurnAction.BACKGROUND && action == TurnAction.DROP)
                val contentOk =
                    CueEvidence.supported(text, input) &&
                        (expected.isBlank() ||
                            expected == "[WAIT]" ||
                            expected.split('|').any { text.contains(it, true) }) &&
                        (0 until (forbidden?.length() ?: 0)).none {
                            text.contains(forbidden!!.getString(it), true)
                        }
                if (!actionOk || !contentOk) errors.add("$id=$action/$text")
                results.put(
                    metrics.appendTo(
                        obj(
                            "id" to id,
                            "action" to action?.name,
                            "answer" to text,
                            "ms" to elapsed,
                            "actionOk" to actionOk,
                            "contentOk" to contentOk,
                            "timings" to obj(),
                        )
                    )
                )
            }
            val rooms = cases("room-cases.json")
            repeat(rooms.length()) { i ->
                val r = rooms.getJSONArray(i)
                run(
                    "room$i",
                    r.getString(2),
                    r.getString(1),
                    "zh",
                    "discussion",
                    TurnAction.valueOf(r.getString(3)),
                    echo = r.optString(4),
                )
            }
            val cues = cases("cue-cases.json")
            repeat(cues.length()) { i ->
                val c = cues.getJSONObject(i)
                val expected = c.getString("expected")
                run(
                    "cue" + c.getInt("id"),
                    c.getString("question"),
                    c.optString("previous"),
                    c.getString("lang"),
                    c.getString("scene"),
                    if (expected == "[WAIT]") TurnAction.NOTE else TurnAction.REPLY,
                    c.getString("note"),
                    c.getString("style"),
                    expected,
                    forbidden = c.optJSONArray("forbidden"),
                )
            }
            assertEquals(67, results.length())
            assertTrue(errors.toString(), errors.isEmpty())
        } finally {
            file.delete()
            keys.save("")
            output.writeText(results.toString())
        }
    }
}
