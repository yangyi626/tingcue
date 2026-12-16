// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Fixed synthetic transcripts and model drafts. No provider, microphone or subjective scoring. */
class AnswerQualityTest {
    private val cases = run {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val rows =
            JSONArray(assets.open("answer-quality.json").bufferedReader().use { it.readText() })
        List(rows.length()) { rows.getJSONObject(it) }
    }

    private fun input(row: JSONObject): JSONObject {
        val notes = row.optJSONArray("references") ?: JSONArray()
        val topic = row.getString("topic")
        val references =
            List(notes.length()) {
                Source("fixture-$it", topic, notes.getString(it), 1, 0, topic, it + 1L)
            }
        val styles = listOf(row.optString("preference")).filter(String::isNotBlank)
        return cueEvidence(
                row.getString("question"),
                row.getString("scene"),
                topic,
                row.getString("previous"),
                row.optString("priorCue"),
                references,
                0,
                PersonalContext(styles),
            )
            .input
    }

    private fun verify(check: (JSONObject, JSONObject) -> Boolean) {
        val misses = cases.filterNot { check(it, input(it)) }.map { it.getString("id") }
        assertTrue("Failed " + misses.size + "/" + cases.size + " " + misses, misses.isEmpty())
    }

    @Test
    fun independentCasesWithOneAnswerAndAnAdjacentSilenceEach() {
        assertEquals(30, cases.map { it.getString("id") }.distinct().size)
        assertEquals(
            mapOf("discussion" to 10, "briefing" to 10, "speech" to 10),
            cases.groupingBy { it.getString("scene") }.eachCount(),
        )
        for (row in cases) {
            val example = row.getString("example")
            assertTrue(row.getString("id"), Regex(row.getString("must")).containsMatchIn(example))
            assertNotEquals(example, row.getString("bad"))
            assertNotEquals(example, row.getString("draft"))
        }
    }

    @Test
    fun preserveSupportedRephrasings() = verify { row, data ->
        CueEvidence.supported(row.getString("example"), data)
    }

    @Test
    fun rejectCounterexamplesEvenWhenAnEarlierCueSuggestsThem() = verify { row, data ->
        val bad = row.getString("bad")
        if (!row.has("priorCue")) data.put("priorCue", bad)
        !CueEvidence.supported(bad, data)
    }

    @Test
    fun replayCompleteJointDraftsWithoutASecondGeneration() {
        val fence = ContextFence()
        withAnswerStream(cases.map { "REPLY|" + it.getString("draft") }) { agent ->
            verify { row, data ->
                val lang = row.optString("lang", "zh")
                val turn =
                    obj(
                        "utterance" to row.getString("question"),
                        "previous" to row.getString("previous"),
                        "scene" to row.getString("scene"),
                    )
                val metrics = TurnMetrics(android.os.SystemClock.elapsedRealtime())
                val live = fence.decide(fence.version, agent, data, lang, metrics, emptyList())
                if (live?.action != TurnAction.REPLY) return@verify false
                val line = CueEvidence.review(live.sentence, data, lang, metrics)
                val routed =
                    TurnRouting.decide(agent, turn, lang, metrics, live, true, false) {
                        error("unexpected review")
                    }
                routed == TurnAction.REPLY &&
                    line != null &&
                    Regex(row.getString("must")).containsMatchIn(line) &&
                    CueEvidence.supported(line, data)
            }
        }
    }

    @Test
    fun aMissedRequestCanBeReviewedExactlyOnce() = verify { row, _ ->
        val q = row.getString("question")
        var calls = 0
        val result =
            ReplyReview.decide(q, TurnAction.NOTE) {
                calls++
                TurnAction.REPLY
            }
        result == TurnAction.REPLY &&
            calls == 1 &&
            ReplyReview.retryAfterWait(q, false) &&
            !ReplyReview.retryAfterWait(q, true)
    }

    @Test
    fun neitherReviewsNorErroneousRepliesReopenTheFloor() = verify { row, _ ->
        val text = row.getString("silent")
        val mistaken = LiveDecision.parse("REPLY|" + row.getString("example"), text)
        mistaken?.action == TurnAction.NOTE &&
            !ReplyReview.retryAfterWait(text, false) &&
            ReplyReview.decide(text, TurnAction.NOTE) {
                error("reopened " + row.getString("id"))
            } == TurnAction.NOTE
    }

    @Test
    fun approvedDraftsAndHoldsRemainCompatibleWithTheOriginalCueCorpus() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val rows = JSONArray(assets.open("cue-cases.json").bufferedReader().use { it.readText() })
        val lines =
            listOf(
                "只保留蓝鹭离线验票。",
                "周四收集第一轮数据。",
                "首批是向阳门店。",
                "看重复入场率。",
                "林秋负责签字。",
                "先讨论离线同步冲突。",
                "只在合肥开展。",
                "统一放在松针目录。",
                "试点持续九天。",
                "预算十七万元。",
                "改到周五上线了。",
                "海外由唐远负责。",
                "Cedar ships first.",
                "Nora signs off.",
                "Measure repeat visits.",
                "Dublin goes first.",
                "The limit is seventeen units.",
                "Keep the offline ticket scanner.",
                "The review is now on Friday.",
                "Use the Birch report.",
                "费用还待财务审批。",
                "发布日期还没定。",
                "签字人尚未指定。",
                "The headcount is not confirmed.",
                "The launch site hasn't been selected yet.",
                "我的结论是可以开始试点。",
                "我的建议是先修复缓存同步。",
                "I recommend Birch.",
                null,
                null,
                "先保住离线验票，断网时也得能入场。",
                "先开合肥，苏州消防还没通过。",
                "第一天碰到难题，你知道该找谁问吗？",
                "还不能承诺，压测没结束，财务也没签字。",
                "门口一人分流，服务台一人答疑。",
                null,
                "每人先说一个不能接受的风险，再对照方案排除。",
            )
        val failures = mutableListOf<String>()
        assertEquals(lines.size, rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = row.getInt("id")
            val line = lines[id - 1]
            val q = row.getString("question")
            val expected = row.getString("expected")
            assertEquals(expected == "[WAIT]", line == null)
            if (line == null) {
                if (ReplyReview.retryAfterWait(q, false) || !ReplyReview.hasVeto(q))
                    failures += "$id hold"
                continue
            }
            assertTrue(line, Regex(expected, RegexOption.IGNORE_CASE).containsMatchIn(line))
            val notes =
                listOf(row.getString("note")).filter(String::isNotBlank).map {
                    Source("id", "QA", it, 1, 0)
                }
            val profile = PersonalContext(listOf(row.getString("style")).filter(String::isNotBlank))
            val data =
                cueEvidence(
                        q,
                        row.getString("scene"),
                        "",
                        row.optString("previous"),
                        "",
                        notes,
                        0,
                        profile,
                    )
                    .input
            if (!ReplyReview.retryAfterWait(q, false)) failures += "$id review"
            if (LiveDecision.parse("REPLY|$line", q)?.action != TurnAction.REPLY)
                failures += "$id veto"
            if (!CueEvidence.supported(line, data)) failures += "$id draft"
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }
}
