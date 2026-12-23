// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class AnswerGuardTest {
    @Test
    fun ownerHandlesNeedTheWholeAssignmentAndTheExactIdentifier() {
        for (name in listOf("Mira Lin", "Ops-12-小林", "ops_13")) {
            val source = Source("doc", "sample", "负责人为$name。", 1, 0, updated = 1)
            val input = obj("question" to "谁来牵头？", "references" to jsonList(listOf(source.json())))
            assertNotNull(name, CueEvidence.review(source.text, input, "zh", null, checkOnly = true))
            for (other in listOf("Ops-12", "ops_14", "Mira", "小林"))
                assertNull(other, CueEvidence.review("负责人为$other。", input, "zh", null, checkOnly = true))
        }
    }

    @Test
    fun rejectUnsupportedDraftsWithoutRejectingSupportedAnswers() {
        val errors = mutableListOf<String>()
        fun check(previous: String, q: String, good: String, bad: String) {
            val input = obj("question" to q, "previous" to previous, "priorCue" to bad)
            if (!CueEvidence.supported(good, input)) errors += "lost $good"
            if (CueEvidence.supported(bad, input)) errors += "accepted $bad"
        }
        check("培训预算原为12万元，改为8万元。", "预算还剩多少", "培训预算是8万元。", "预算12万元。")
        check("最多容纳6万人。", "能容纳多少人", "最多6万人。", "最多6万元。")
        check("物料由小许负责。", "谁接手物料", "小许负责物料。", "小胡负责物料。")
        check("路演从5月9日改到5月16日。", "现在是几号", "路演改到5月16日。", "路演是5月9日。")
        check("验收从周二改到周四。", "那周几", "验收改到周四。", "验收定在周二。")
        check("跟进人还未确定。", "谁跟进", "跟进人还没定。", "李明跟进。")
        check("预计周五交付，尚未获批。", "能保证交付吗", "交付时间还没批，暂时不能承诺。", "我保证周五交付。")
        check("不允许外包测试。", "可以外包测试吗", "测试不能外包。", "允许外包测试。")
        check("上次排练用了9分钟。", "用了几分钟", "上次排练用了9分钟。", "上次排练用了8分钟。")
        check("开场嘉宾由小何改为小杜。", "现在谁开场", "小杜开场。", "小何开场。")
        check("活动时间待定。", "哪天开始", "活动日期还没定。", "明天开始。")
        check("分享主题是误解。", "能讲个开场吗", "同一句话，为什么会听出不同的意思？", "我曾经因为误解失去客户。")
        check("排期从下周一改到下周四。", "哪天", "下周四。", "这周四。")
        check("财务由小白负责。", "谁负责", "由小白负责。", "由小路负责。")
        check(
            "Alice owns delivery.",
            "Who owns delivery?",
            "Alice owns delivery.",
            "Bob owns delivery.",
        )
        check(
            "We may deliver on Friday.",
            "When?",
            "Friday is tentative.",
            "We guarantee delivery on Friday.",
        )
        assertTrue(
            CueEvidence.supported(
                "5月9日。",
                obj("question" to "原来是几号？", "previous" to "从5月9日改到5月16日。"),
            )
        )
        assertTrue(errors.joinToString(), errors.isEmpty())
    }

    @Test
    fun reviewOnlyFreshQuestions() {
        val missed =
            listOf("谁接手物料", "现在谁开场", "用了几分钟", "请你开个头").filterNot {
                ReplyReview.retryAfterWait(it, false)
            }
        val reopened =
            listOf(
                    "还剩多少？就8万元。",
                    "陈老师，请你算能容纳多少人。",
                    "怎么选？先别急着回答。",
                    "物料谁管？我来回答。",
                    "举个例子：“只保留什么？”",
                    "改到几号？我刚看了，是5月16日。",
                    "周几？这个问题撤回。",
                    "谁跟进？等我说完。",
                    "能保证吗？不用回答。",
                    "能外包测试吗？不行。",
                    "这是示例题：怎么开头？",
                    "用了几分钟？是9分钟。",
                    "小杜，你怎么开场？",
                    "请先听完，别急着说。",
                    "哪天开始？我自己说。",
                )
                .filterNot { ReplyReview.hasVeto(it) }
        assertTrue("missed $missed reopened $reopened", missed.isEmpty() && reopened.isEmpty())
    }

    @Test
    fun translatedDaysKeepRelativeWeeksAndRejectSupersededDates() {
        val changed = obj("question" to "When is the demo?", "previous" to "演示从下周一改到下周四。")
        assertTrue(CueEvidence.supported("Next Thursday.", changed))
        assertFalse(CueEvidence.supported("Next Monday.", changed))
        assertFalse(CueEvidence.supported("This Thursday.", changed))
        val friday = obj("question" to "何时交付？", "previous" to "Delivery is this Friday.")
        assertTrue(CueEvidence.supported("本周五交付。", friday))
        assertFalse(CueEvidence.supported("下周五交付。", friday))
    }

    @Test
    fun respectExplicitNegationInTheOnlySource() {
        val input =
            obj(
                "question" to "能开哪些功能？",
                "references" to jsonList(listOf(obj("text" to "暂不开放扫码支付。"))),
            )
        assertFalse(CueEvidence.supported("可以开放扫码支付。", input))
        assertTrue(CueEvidence.supported("暂不开放扫码支付。", input))
        input.put("previous", "刚刚确认，现在可以开放扫码支付。")
        assertTrue(CueEvidence.supported("可以开放扫码支付。", input))
    }
}
