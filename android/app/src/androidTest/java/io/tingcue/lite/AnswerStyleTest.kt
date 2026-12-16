// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/** Offline compatibility with the existing preference corpus. Does not grade a provider. */
class AnswerStyleTest {
    @Test
    fun reviewedWordingCanPassWithoutChangingTheUnderlyingFact() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val rows = JSONArray(assets.open("style-cases.json").bufferedReader().use { it.readText() })
        val lines =
            listOf(
                "周四评审样机。",
                "周三提交验收报告。",
                "周二给客户做培训。",
                "Wednesday is the inventory check.",
                "Thursday is the demo.",
                "陈悦跟进合同签字。",
                "星河组负责现场验收。",
                "林溪联系供应商。",
                "Mira handles the handoff.",
                "Omar reviews the launch checklist.",
                "我想确认，培训地点定在哪儿？",
                "我想确认，复核由谁负责？",
                "Could we confirm the launch date?",
                "Could we confirm the workshop venue?",
                "Could we confirm the catering budget?",
                "因为包装破损了。",
                "因为当天下了大雨。",
                "Because the sensor failed.",
                "Because the projector broke.",
                "Because the flights were cancelled.",
                "只保留离线验票。",
                "青禾科技。",
                "Email.",
                "The west gate.",
                "Purple.",
                "先核对姓名，再发胸牌。",
                "先断电，再换滤芯。",
                "先备份数据，再部署新版本。",
                "First check the lights, then unlock the doors.",
                "First inspect the item, then issue the refund.",
            )
        val failures = mutableListOf<Int>()
        assertEquals(lines.size, rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = row.getInt("id")
            val answer = lines[id - 1]
            fun match(name: String) =
                Regex(row.getString(name), RegexOption.IGNORE_CASE).containsMatchIn(answer)
            assertTrue(
                answer,
                match("facts") &&
                    match("style") &&
                    (row.getString("avoid").isBlank() || !match("avoid")),
            )
            val q = row.getString("question")
            val data =
                cueEvidence(
                        q,
                        row.getString("scene"),
                        "",
                        "",
                        "",
                        listOf(Source("case-$id", "source", row.getString("source"), 1, 0)),
                        0,
                        PersonalContext(listOf(row.getString("preference"))),
                    )
                    .input
            val decision = LiveDecision.parse("REPLY|$answer", q)
            if (
                decision?.action != TurnAction.REPLY ||
                    CueEvidence.review(decision.sentence, data, row.getString("lang"), null) !=
                        answer ||
                    !CueEvidence.supported(answer, data)
            )
                failures += id
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun anApprovedQuestionStyleDoesNotIntroduceAPerson() {
        val data =
            obj(
                "question" to "复核工作最后由谁负责？",
                "previous" to "复核负责人还没确定。",
                "preferences" to jsonList(listOf("关键信息没定时，请追问缺的那一项。")),
            )
        assertTrue(CueEvidence.supported("我想确认，复核由谁负责？", data))
        assertFalse(CueEvidence.supported("我想确认，复核由王欣负责吗？", data))
        assertFalse(CueEvidence.supported("复核由王欣负责。", data))
        data.put("preferences", jsonList(listOf("说话简短一些。")))
        assertFalse(CueEvidence.supported("谁来负责？", data))
    }
}
