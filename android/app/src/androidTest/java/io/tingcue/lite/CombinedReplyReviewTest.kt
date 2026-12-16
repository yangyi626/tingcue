// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class CombinedReplyReviewTest {
    @Test
    fun anUnrelatedDeadlineDoesNotAnswerTheQuestion() {
        for (q in listOf("何时结算？下周三交付。", "哪天验收？周三提交。", "何时上线，周五开会。")) {
            assertFalse(q, ReplyReview.hasVeto(q))
            assertEquals(q, TurnAction.REPLY, LiveDecision.parse("REPLY|还要核实日期。", q)?.action)
        }
        for (q in listOf("何时交付？下周三交付。", "报告何时交？周三提交。", "周几？周三开会。")) {
            assertTrue(q, ReplyReview.hasVeto(q))
            assertEquals(q, TurnAction.NOTE, LiveDecision.parse("REPLY|还要核实日期。", q)?.action)
        }
    }

    @Test
    fun recipientsDoNotOwnTheFloor() {
        for (name in listOf("陈经理", "赵老师")) {
            for (text in
                listOf(
                    "请向" + name + "介绍方案。",
                    "请你给" + name + "介绍方案。",
                    "请你帮" + name + "回答这个问题。",
                    "请代替" + name + "说说解决方案。",
                    "请转告" + name + "先回答客户的问题。",
                )) {
                assertFalse(text, ReplyReview.hasVeto(text))
                assertEquals(TurnAction.REPLY, LiveDecision.parse("REPLY|先核实具体条件。", text)?.action)
            }
            assertTrue(ReplyReview.hasVeto("请" + name + "先回答。"))
        }
        assertFalse(ReplyReview.hasVeto("请分别回答。"))
        assertTrue(ReplyReview.hasVeto("请先别回答。"))
        assertTrue(ReplyReview.hasVeto("暂时别急着回答。"))
    }
}
