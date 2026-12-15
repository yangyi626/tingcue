// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class DiscussionLimitsTest {
    private fun request(q: String) = obj("scene" to "discussion", "question" to q)

    private val schedule = "方案甲需要一周，方案乙需要三天。我们只有四天，应该选哪个方案？"

    @Test
    fun procedureCanBeRuledOutInEitherLanguageAndLaterRestored() {
        val banned =
            listOf(
                request("大家注意，这轮不能投票。我们要怎么选出最终方案？"),
                request("禁止举手表决，如何选？"),
                request("投票已经被否决。大家怎么选？"),
                request("We can't vote. What should we do?"),
                request("How do we decide without voting?"),
                request("No ballots. How do we decide?"),
                request("Voting is not allowed. How do we choose?"),
                request("选哪个？").put("previous", "本轮不得投票。"),
                request("Can we vote?").put("previous", "Voting is prohibited."),
                request("如何选出最终方案？").put("references", jsonList(listOf(obj("text" to "本轮禁止投票。")))),
            )
        for (data in banned) {
            assertTrue(data.toString(), DiscussionLimits.voteBanned(data))
            for (bad in
                listOf(
                    "先投票。",
                    "按多数票决定。",
                    "我们不得不投票。",
                    "让大家举手表决。",
                    "少数服从多数。",
                    "按票数决定。",
                    "Let's vote.",
                    "Use a show of hands.",
                    "先不投票，如果打平再票决。",
                )) {
                assertFalse("$bad $data", CueEvidence.supported(bad, data))
            }
            for (ok in
                listOf(
                    "不投票，逐项核对交付风险。",
                    "不用投票，排除不满足要求的方案。",
                    "Compare the options without voting.",
                    "先排除超过预算的方案。",
                )) {
                assertTrue("$ok $data", CueEvidence.supported(ok, data))
            }
        }
        for (q in listOf("现在可以投票了，怎么选？", "Voting is now allowed. How should we choose?")) {
            val current = request(q).put("previous", "禁止投票。")
            assertTrue(CueEvidence.supported("投票。", current))
        }
        for (q in listOf("什么是投票？", "这次不能投票吗？", "Can we vote?", "How do we choose?")) assertFalse(
            q,
            DiscussionLimits.voteBanned(request(q)),
        )
    }

    @Test
    fun pairAmountsWithTheirOptionsAndDoNotInferNewFacts() {
        val examples =
            listOf(
                Triple(schedule, "zh", "选方案乙，需要3天，能在4天内完成。"),
                Triple("方案甲需要三天，方案乙需要一周。我们只有三天，应该选哪个方案？", "zh", "选方案甲，需要3天，能在3天内完成。"),
                Triple("方案A报价十一万元，方案B报价九万元，预算上限是十万元，选哪个？", "zh", "选方案B，花费9万元，不超10万元的预算。"),
                Triple("方案A需要两小时，方案B需要十二小时。我们只剩五小时，应该选哪个？", "zh", "选方案A，需要2小时，能在5小时内完成。"),
                Triple(
                    "Plan A takes 1 week. Plan B takes 3 days. We have only 4 days. Which plan should we choose?",
                    "en",
                    "Choose option B because it takes 3 days, within our limit of 4 days.",
                ),
                Triple(
                    "Option D costs 30 dollars, option C costs 50 dollars. We only have 30 dollars. Which one should we pick?",
                    "en",
                    "Choose option D because it costs 30 dollars, within our budget of 30 dollars.",
                ),
            )
        for ((q, lang, expected) in examples) {
            val data = request(q)
            assertEquals(q, expected, DiscussionLimits.choice(data)?.answer)
            assertEquals(q, expected, CueEvidence.review("结合实际情况选择。", data, lang, null))
            assertTrue(q, CueEvidence.supported(expected, data))
        }
        val current = request(schedule)
        assertFalse(CueEvidence.supported("选方案甲，需要一周。", current))
        assertFalse(CueEvidence.supported("选方案乙，需要一周。", current))
        assertTrue(CueEvidence.supported("不要选甲，按时交付选乙。", current))
        assertTrue(CueEvidence.supported("选方案乙，三天就能交付。", current))
        val english = request(examples[4].first)
        assertFalse(CueEvidence.supported("Choose option A.", english))
        assertTrue(CueEvidence.supported("Don't choose A. Pick option B.", english))
        assertFalse(CueEvidence.supported("Choose option B because it takes 1 week.", english))
    }

    @Test
    fun doNotDecideOnAmbiguousOptionsOrAssumePermissionToSpeak() {
        for (q in
            listOf(
                "如果" + schedule,
                "小李，请你回答。" + schedule,
                schedule.replace("三天", "五天"),
                schedule.replace("一周", "三天"),
                schedule.replace("三天", "三万元"),
                schedule.replace("四天", "四个工作日"),
                schedule.replace("甲", "乙"),
                schedule.replace("一周", "大概一周"),
                schedule.replace("四天", "四天，还要保证安全"),
                schedule.replace("四天", "【金额待核实】"),
                schedule.replace("三天", "三天，方案丙需要两天"),
                schedule.replace("我们只有四天", "预算只有四天"),
            )) assertNull(q, DiscussionLimits.choice(request(q)))
        assertNull(DiscussionLimits.choice(request(schedule).put("projectUncertain", true)))
        assertNull(DiscussionLimits.choice(request(schedule).put("scene", "speech")))
        assertNull(DiscussionLimits.choice(request(schedule).put("leadIn", "这是示例。")))
        val current = request(schedule)
        assertNull(CueEvidence.review("[WAIT]", current, "zh", null))
        assertNull(CueEvidence.review("", current, "zh", null))
        assertEquals(TurnAction.NOTE, LiveDecision.parse("PASS", schedule)?.action)
        assertEquals("请确认交期？", CueEvidence.review("请确认交期？", current, "zh", null))
        val valid = "按期交付要选乙。"
        assertEquals(valid, CueEvidence.review(valid, current, "zh", null, checkOnly = true))
        assertEquals("Choose B.", CueEvidence.review("Choose B.", current, "en", null))
        current.put("preferences", jsonList(listOf("回答先提到交期")))
        assertEquals(valid, CueEvidence.review(valid, current, "zh", null))
        assertNull(CueEvidence.review("选甲。", current, "zh", null))
    }

    @Test
    fun diagnosticsDoNotContainQuestionsOrAnswers() {
        val metrics = TurnMetrics(10) { 40 }
        assertNull(CueEvidence.review("投票。", request("不能投票，怎么决定？"), "zh", metrics))
        assertNull(CueEvidence.review("选甲。", request(schedule), "zh", metrics, checkOnly = true))
        assertNotNull(CueEvidence.review("选甲。", request(schedule), "zh", metrics))
        val timings = metrics.appendTo(obj("timings" to obj())).getJSONObject("timings")
        for (key in listOf("voteBlockedMs", "optionBlockedMs", "limitCheckedMs")) assertEquals(
            30,
            timings.getInt(key),
        )
        assertFalse(timings.toString().contains("方案"))
    }
}
