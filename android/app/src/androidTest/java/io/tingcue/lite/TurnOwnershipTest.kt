// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class TurnOwnershipTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val agent = Agent(Credentials(ctx, "no-requests"))

    private fun route(
        current: String,
        previous: String = "",
        initial: TurnAction = TurnAction.REPLY,
    ): TurnAction {
        val context = obj("utterance" to current, "previous" to previous)
        TurnRouting.attach(context, previous)
        return TurnRouting.decide(
            agent,
            context,
            "zh",
            TurnMetrics(0),
            LiveDecision(initial, if (initial == TurnAction.REPLY) "offline" else ""),
            true,
            false,
        ) {
            fail("A settled turn should never request another review")
        }
    }

    @Test
    fun aNewSpeakingInvitationCanReopenTheFloorButAnAudienceCannot() {
        val introduction = "下一题交给客服部。"
        for (ask in listOf("如何退款？", "你觉得大家能接受吗？", "请你给全组讲讲如何退款？")) {
            assertEquals(ask, TurnAction.NOTE, route(ask, introduction))
        }
        for (ask in listOf("全组有什么建议？", "现在请你也补充一下。", "你也谈谈，如何退款？", "接下来轮到你了，怎么办？")) {
            assertEquals(ask, TurnAction.REPLY, route(ask, introduction))
        }
        assertEquals(TurnAction.NOTE, route("怎么核验？请老周先讲一下。"))
        assertEquals(TurnAction.NOTE, route("请小徐先说。如何核验？"))
        assertEquals(TurnAction.NOTE, route("何时验收？这题留给测试团队。"))
        assertEquals(TurnAction.REPLY, route("测试团队的建议如何落地？"))
        assertEquals(TurnAction.REPLY, route("小徐，先请你回答。现在改问大家，怎么选？"))
        assertEquals(TurnAction.NOTE, route("老周，你也补充一下，怎么选？"))
        assertEquals(TurnAction.NOTE, route("Who owns the decision? Over to you, Chris."))
        assertEquals(
            TurnAction.REPLY,
            route("Can you also weigh in?", "Rita, this question is for you."),
        )
    }

    @Test
    fun assigningAGroupIsDifferentFromAskingSomeoneToAddressThatGroup() {
        for (text in
            listOf(
                "请你向测试组说明原因。",
                "请你给全组讲讲如何退款？",
                "请全组说说自己的方案。",
                "请各组先说一下。",
                "请你代表运营部回答。",
                "请你也总结一下客服组的意见。",
            )) {
            assertEquals(text, TurnAction.REPLY, route(text))
        }
        assertEquals(TurnAction.NOTE, route("请测试组说明原因。"))
        assertEquals(TurnAction.NOTE, route("你们怎么处理？", "请运营组先回答。"))
        assertEquals(TurnAction.NOTE, route("你准备怎么报？", "小刘，你来说一下。"))
        assertEquals(TurnAction.REPLY, route("大家一起说说，怎么报？", "小刘，你来说一下。"))
    }

    @Test
    fun holdsWithdrawalsAndAnswersAreNotesUnlessAFreshQuestionFollows() {
        val closed =
            listOf(
                "谁来核实？我来核实。",
                "我想想，先等等。",
                "需要调整吗？这题先不答，我讲完再说。",
                "怎么实施？我收回刚才的问题。",
                "如何上线？不用急着回答，我还有一句。",
                "原计划行吗？等一下，我还没讲完。",
                "请稍等片刻。",
                "下个版本怎么排？算了。",
                "谁来跟进？由财务负责。",
                "预算怎么分？请先不要回答，我还有几个条件。",
                "谁来跟进我来跟进",
                "What about the rollout? I'll handle it.",
                "怎么验收？先听我说完再答。",
                "关于分工，先不要回答。",
                "哪天交？先等一等。",
                "什么时候开会，就定在周三。",
                "能不能签？我刚确认过，不行。",
                "谁来主持，我自己来。",
                "何时发布？我们决定周四发布。",
                "Should we release? Hold on, I'm not finished.",
                "Which week? I take that back.",
            )
        for (text in closed) {
            for (action in listOf(TurnAction.REPLY, TurnAction.NOTE)) {
                assertEquals(text, TurnAction.NOTE, route(text, initial = action))
            }
        }
        for (ask in
            listOf(
                "谁来核实？我来核实行吗？",
                "先等等，延迟多久比较合适？",
                "谁能等我讲完再说一下原因？",
                "最后定在周三还是周四",
                "之前定在周三，那下个节点呢？",
                "原来决定周四，最新是哪天",
                "我来主持，谁来做记录",
                "我收回第一题，换个问题，你能说说风险吗？",
                "需要三天就够了吗？",
                "我们决定由谁负责",
                "部门确认了什么？",
                "Hold on. What changed?",
                "先等等，做个总结吧。",
                "我来答还是你来答",
                "为什么要我来负责",
                "你觉得应该由我来跟进",
                "谁决定由财务负责",
                "先别回答上一个问题，复盘怎么开头",
                "如何交接，等一下我来说还是你来说",
            )) assertEquals(ask, TurnAction.REPLY, route(ask))
    }

    @Test
    fun decisionsRemainUntrustedForIdentityAndNeverPromoteAnExclusion() {
        val closed = "谁来跟进？我来跟进。"
        for (action in listOf(TurnAction.DROP, TurnAction.BACKGROUND, TurnAction.PARTIAL)) {
            assertEquals(action, route(closed, "下一题请测试组答。", action))
        }
        assertFalse(OwnerPolicy.live)
        assertEquals(TurnAction.NOTE, route("本次评审由运营部负责。"))
        assertEquals(TurnAction.NOTE, route("十五万元。", "最高能批多少？"))
        assertEquals(TurnAction.REPLY, route("十五万元？", "最高能批多少？"))
        assertEquals(TurnAction.REPLY, route("你建议由运营部负责吗？"))
    }
}
