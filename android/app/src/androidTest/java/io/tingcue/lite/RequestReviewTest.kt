// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class RequestReviewTest {
    @Test
    fun clippedFollowUpsAndInvitationsStillRequirePositiveReview() {
        val missing = mutableListOf<String>()
        for (q in
            listOf(
                "那这个归谁",
                "现场哪位负责",
                "对账交给谁",
                "谁管采购",
                "由谁确认",
                "那责任人是谁",
                "验收何时开始",
                "那礼拜几",
                "明天几点交",
                "还要多久",
                "去哪儿",
                "预算是不是八万",
                "那定了没",
                "为啥",
                "那先保哪个",
                "怎么排",
                "可不可以延期",
                "这样行不行",
                "请你讲两句",
                "请就交付风险说一句开场白",
                "能给个开头么",
                "你来起个头",
                "预算已经定了，那谁负责",
                "谁负责？我来回答。那最晚何时交",
            )) {
            var calls = 0
            if (
                ReplyReview.decide(q, TurnAction.NOTE) {
                    calls++
                    TurnAction.REPLY
                } != TurnAction.REPLY || calls != 1 || !ReplyReview.retryAfterWait(q, false)
            )
                missing += q
            assertFalse(q, ReplyReview.retryAfterWait(q, true))
            assertEquals(
                q,
                TurnAction.NOTE,
                ReplyReview.decide(q, TurnAction.NOTE) { TurnAction.NOTE },
            )
            for (action in listOf(TurnAction.BACKGROUND, TurnAction.DROP, TurnAction.PARTIAL)) {
                assertEquals(q, action, ReplyReview.decide(q, action) { error("review") })
            }
        }
        assertTrue(missing.toString(), missing.isEmpty())
    }

    @Test
    fun evenAnIncorrectReplyCannotDefeatAHoldQuoteHandoffOrSelfAnswer() {
        val missed =
            listOf(
                    "由谁确认？我来回答。",
                    "那这个归谁，先听我讲完。",
                    "谁来接手？请先等一下。",
                    "这是一道例题：接待归谁",
                    "原话是：请你开个头",
                    "请张经理开个头。",
                    "请小陈讲两句。",
                    "谁负责验收？由小刘负责。",
                    "接待归谁，归林青。",
                    "报告何时交？周三交。",
                    "预算几万，就八万元。",
                    "要多久？两天。",
                    "先做什么？我建议先确定谁负责验收。",
                )
                .filterNot { text ->
                    ReplyReview.hasVeto(text) &&
                        LiveDecision.parse("REPLY|先核对合同。", text)?.action == TurnAction.NOTE &&
                        !ReplyReview.retryAfterWait(text, false)
                }
        assertTrue(missed.toString(), missed.isEmpty())
    }

    @Test
    fun ordinaryStatementsAndReportedQuestionsDoNotSpendAReview() {
        for (text in
            listOf(
                "本轮还剩几分钟。",
                "我建议先确定谁负责验收。",
                "我来讲两句。",
                "今天由小梅开场。",
                "请林青开场。",
                "还没决定是否延期。",
                "关于项目进度。",
                "讨论是否延期。",
                "先核对一下是不是八万。",
                "下周五交。",
                "他说还不知道归谁。",
                "这个方案不行。",
                "我想知道他为何时常迟到。",
            )) {
            assertEquals(
                text,
                TurnAction.NOTE,
                ReplyReview.decide(text, TurnAction.NOTE) {
                    fail(text)
                    TurnAction.REPLY
                },
            )
        }
    }
}
