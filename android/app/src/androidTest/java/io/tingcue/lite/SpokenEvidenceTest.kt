// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class SpokenEvidenceTest {
    private fun context(q: String, previous: String = "", vararg refs: String) =
        obj(
            "question" to q,
            "previous" to previous,
            "references" to jsonList(refs.map { obj("text" to it) }),
        )

    private fun contrast(
        q: String,
        previous: String,
        good: String,
        bad: String,
        vararg refs: String,
    ) {
        val input = context(q, previous, *refs)
        assertTrue("lost $good in $q", CueEvidence.supported(good, input))
        assertFalse("accepted $bad in $q", CueEvidence.supported(bad, input))
    }

    @Test
    fun doNotUseProposedOrQuestionedValuesAsEstablishedFacts() {
        contrast("是周五交的吧", "", "交付日期还没定。", "周五交。")
        contrast("到底是8万元还是12万元？", "", "预算还没核实。", "预算是12万元。")
        contrast("那预算多少", "预算是8万元吗？\n还在核价。", "预算还在核价。", "预算是8万元。")
        contrast("那谁签字", "", "签字人未定。", "小方签字。", "小方签字吗？")
        contrast("Is the demo on Monday?", "", "The demo date is unconfirmed.", "It is Monday.")
        contrast("那下周四呢", "", "日期未确认。", "定在下周四。")
        contrast("已确认预算8万元，能改到12万吗？", "", "已确认8万元。", "确定是12万元。")
    }

    @Test
    fun bindMagnitudeAndUnitWithoutBorrowingFromOtherObjectsOrPreferences() {
        contrast("培训预算多少", "培训预算8万元，场租12万元。", "培训预算八万。", "培训预算12万元。")
        contrast("已花了多少", "已花了3万元，预算是10万元。", "已花3万元。", "已花10万元。")
        contrast("试点费用多少", "试点费用是1.5万美元。", "费用一点五万美元。", "费用1.5万元。")
        contrast("总价多少", "报价为8,500元。", "总价8500元。", "总价500元。")
        contrast("还有多少经费", "预算8万元。", "还有8万。", "还有8。")
        contrast("验收通过率是多少", "通过率为百分之八十。", "通过率80%。", "通过率百分之九十。")
        contrast("场租多少钱", "场租是八千元。", "场租8000元。", "场租8元。")
        contrast("项目经费多少", "经费上限8万元。", "经费上限8万元。", "已花8万元。")
    }

    @Test
    fun correctionsAreLocalToAnItemEvenAcrossASideRemark() {
        contrast("验收何时开始", "验收延期至下周一。\n已通知各方。", "下周一开始。", "本周三开始。", "验收在本周三。")
        contrast("演示几号", "演示不是5月3号，是5月6号。\n收到。", "演示是5月6日。", "演示是5月3日。")
        contrast("总价多少", "不是12万元，是1.2万元。\n已经确认。", "总价1.2万元。", "总价12万元。")
        contrast("培训预算多少", "培训预算从8万调至6万，后又改成5万。", "培训预算5万。", "培训预算6万。")
        contrast("演示周几", "演示周三，验收从周三改到周五。", "周三演示。", "周五演示。")
        contrast("初稿什么时候交", "初稿周三交，终稿周五交。", "初稿周三交。", "初稿周五交。")
        contrast("原定哪天交", "报告从周一改到周五。", "原定周一交。", "原定周二交。")
        contrast("验收几点", "验收改到下午三点。", "验收下午3点。", "验收上午3点。")
        contrast("开会几点", "定在14:30。", "14:30开会。", "14:20开会。")
        contrast("报告哪天交？", "报告先定在周一，现改为下周五。", "下周五交。", "周五交。")
    }

    @Test
    fun unknownOrConflictingIsNotApproval() {
        contrast("能确定周五吗", "测试预计周五结束。", "预计周五结束。", "测试定在周五结束。")
        contrast("复核周几", "正在整理材料。", "复核日期还待确认。", "复核定在周四。", "**待确认**\n- 复核定在周四。")
        contrast("复核周几", "", "复核日期还要核实。", "复核定在周四。", "复核周四。", "复核周五。")
        contrast("预算还有多少", "", "预算尚未确认。", "预算8万元。", "预算8万元。", "预算12万元。")
        contrast("什么时候交付", "交付日期还没定。", "交付时间未定。", "周五交付。", "交付日期是周五。")
        contrast("预算还有多少", "预算从12万改成8万了吗？", "金额还待确认。", "预算8万元。")
    }

    @Test
    fun aMentionDoesNotEstablishAnAssignment() {
        contrast("谁负责接待", "林青问了进展，接待还没定。", "接待负责人未定。", "林青负责接待。")
        contrast("谁负责验收", "林青介绍了验收流程。", "验收负责人未定。", "林青负责验收。")
        contrast("谁负责", "原负责人是小陈，现改由小章负责。", "现在由小章负责。", "由小陈负责。")
        contrast("谁来签字", "审批人是林秋。", "最后由林秋签字。", "最后由小罗签字。")
        contrast("海外谁负责", "国内负责人是王晴，海外负责人是唐远。", "海外由唐远负责。", "海外由王晴负责。")
        contrast("谁对接客户", "陈悦负责验收，客户由小贺对接。", "小贺对接客户。", "陈悦对接客户。")
        contrast("由谁接手", "接手人还没确定。", "接手人未定。", "小张接手，日期未定。")
        contrast("谁签字", "签字人还没定。", "签字人还需确认。", "我来签字。")
        contrast("那进度呢", "验收中。", "正在验收。", "明辉负责验收。")
        contrast(
            "Who signs off?",
            "Final approval belongs to Nora.",
            "Nora signs off.",
            "Laura signs off.",
        )
    }

    @Test
    fun preserveDenialsAndTheirTargetsButAllowExplicitReversals() {
        contrast("现在能开通扫码吗", "暂不开通扫码。\n已通知门店。", "暂不开通扫码。", "现在可以开通扫码。")
        contrast("验收通过了吗", "验收没有通过。", "验收还没通过。", "验收已通过。")
        contrast("上线了吗", "还没上线。", "尚未上线。", "已经上线。")
        contrast("签字了么", "财务尚未签字。", "财务还没签字。", "财务已签字。")
        contrast("测试能外包吗", "测试不能外包。", "测试不能外包。", "测试可以外包。")
        contrast("手机支付能开放吗", "现在可以开放手机支付。", "可以开放手机支付。", "可以开放扫码支付。", "暂不开放手机支付，暂不开放扫码支付。")
        contrast("这次能交付吗", "演示已交付，验收未通过。", "演示已交付，验收未通过。", "演示已交付，验收已通过。")
        contrast("能用吗", "扫码未开放，刷卡已开放。", "刷卡已开放。", "扫码已开放。")
        contrast("演示能开吗", "演示不能开，演示能开吗？", "演示不能开。", "演示可以开。")
        contrast("试点保留哪些", "只保留验票。", "仅保留验票。", "保留验票和推荐。")
        contrast("试点保留哪些", "只保留验票。", "仅保留验票。", "仅保留推荐。")
        contrast(
            "What is the status?",
            "The release is not approved.",
            "The release is not approved.",
            "The release is approved.",
        )
    }

    @Test
    fun noUnsupportedCommitmentPersonalAnecdoteOrEmptyAdvice() {
        for (bad in
            listOf(
                "我一定会完成。",
                "我明天交付。",
                "我来负责上线。",
                "我会按时交付。",
                "我们保证周五完成。",
                "我做过类似项目。",
                "我刚进公司时也犯过这个错。",
                "在我之前的项目里，我们踩过这个坑。",
                "I used to manage a similar team.",
                "I will deliver on Friday.",
                "I led a similar rollout.",
                "建议综合考虑。",
                "加强沟通，合理安排。",
                "具体情况具体分析。",
                "你可以这样回答：先明确目标。",
            )) assertFalse(bad, CueEvidence.supported(bad, context("请说说你的建议", "定在明天交付，周五完成。")))
        for (good in
            listOf(
                "我不能保证如期完成。",
                "我建议先排除不满足预算的选项。",
                "请先核对保证金。",
                "同一笔订单连续提交，看会不会重复扣款。",
                "I suggest checking the handoff first.",
            )) assertTrue(good, CueEvidence.supported(good, context("你怎么处理")))
    }
}
