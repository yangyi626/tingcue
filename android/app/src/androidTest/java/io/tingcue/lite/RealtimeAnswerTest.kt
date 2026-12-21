// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

/** Independent approved drafts. Every row also has a false claim and a withdrawn request. */
class RealtimeAnswerTest {
    data class Case(
        val scene: String,
        val previous: String,
        val question: String,
        val draft: String,
        val expected: String,
        val forbidden: String,
    )

    private fun cases(scene: String, rows: String) =
        rows.trimIndent().lines().map {
            val (prior, question, draft, answer, bad) = it.split('|')
            Case(scene, prior, question, draft, answer, bad)
        }

    val samples =
        cases(
            "discussion",
            """
        海报预算是7万元。|海报预算多少？|要综合考虑各种因素。|海报预算是7万元。|海报预算是9万元。
        评选定在周三。|评选周几？|这个问题很重要。评选定在周三。|评选定在周三。|评选定在周日。
        问卷由宋河负责。|谁负责问卷？|加强沟通。|问卷由宋河负责。|问卷由张平负责。
        不允许外包制作。|制作能外包吗？|制作不能外包。|制作不能外包。|可以外包制作。
        试吃预算从4万元改为3万元。|试吃预算多少？|试吃预算4万元。|试吃预算改为3万元。|试吃预算4万元。
        轮值表还没出来。|那谁负责？|负责人还需要确认。|负责人还需要确认。|唐文负责。
        |怎么排查排队的原因？|我们要加强沟通。先记录每个窗口的等待时间。|先记录每个窗口的等待时间。|我们要统筹协调。
        |场租预算多少？|视情况而定。|场租预算还需要确认。|场租预算是8万元。
        场地不能增加。|怎么给观众分流？|让观众按票面区域分批入场。|让观众按票面区域分批入场。|可以增加场地。
        报名改到周六。|那周几？|改到周六。|改到周六。|改到周五。
    """,
        ) +
            cases(
                "briefing",
                """
        巡检费用是13万元。|巡检费用多少？|结合实际情况。|巡检费用是13万元。|巡检费用是30万元。
        复盘定在周一。|复盘哪天？|需要统筹安排。|复盘定在周一。|复盘在周四。
        对账改由叶舟负责。|对账由谁负责？|对账由白楠负责。|对账由叶舟负责。|白楠负责对账。
        压测尚未通过。|压测通过了吗？|压测还没通过。|压测还没通过。|压测通过了。
        出货从8月2日改到8月6日。|出货几号？|出货改到8月6日。|出货改到8月6日。|出货定在8月2日。
        |谁负责核价？|需要加强沟通。|核价负责人还需要确认。|由李奇负责核价。
        预算上限是12万元。|预算呢？|上限是12万元。|上限是12万元。|实际支付12万元。
        |测试哪天？|要做好规划。|测试日期还需要确认。|测试定在周三。
        |怎么查退款延迟？|先核对退款申请和到账记录。|先核对退款申请和到账记录。|我一定会完成核对。
        签收由陈树负责。|那谁负责？|陈树负责签收。|陈树负责签收。|王柳负责签收。
    """,
            ) +
            cases(
                "speech",
                """
        义卖预算是2万元。|义卖预算多少？|我们要合理分配资源。|义卖预算是2万元。|义卖预算20万元。
        首演定在周五。|首演哪天？|大家好。首演定在周五。|首演定在周五。|首演定在周六。
        串场由许青负责。|谁负责串场？|需要明确目标。|串场由许青负责。|赵齐负责串场。
        直播尚未开放。|直播开放了吗？|直播还没开放。|直播还没开放。|直播已经开放。
        朗读改由韩安负责。|朗读由谁负责？|朗读由徐山负责。|朗读由韩安负责。|徐山负责朗读。
        |怎么用迷路开场？|大家好。走错路时，你先看路牌还是手机？|走错路时，你先看路牌还是手机？|我去年在山里迷过路。
        |怎么从阅读过渡到写作？|读完这一页，试着写下自己的结尾。|读完这一页，试着写下自己的结尾。|我曾经写过一本书。
        主题是节水。|那怎么收尾？|从关紧手边的水龙头开始。|从关紧手边的水龙头开始。|我们要共同努力。
        |怎么介绍无障碍设计？|推着婴儿车过门槛，就能看出坡道的用处。|推着婴儿车过门槛，就能看出坡道的用处。|我亲身体验过。
        |怎么邀请观众提问？|大家好。请说说你最想解决的难题。|请说说你最想解决的难题。|我们一定会解决所有问题。
    """,
            )

    @Test
    fun replayApprovedDraftsAndAdjacentWithdrawals() {
        assertEquals(
            mapOf("discussion" to 10, "briefing" to 10, "speech" to 10),
            samples.groupingBy { it.scene }.eachCount(),
        )
        val errors = mutableListOf<Int>()
        for ((index, sample) in samples.withIndex()) {
            val input =
                obj(
                    "scene" to sample.scene,
                    "previous" to sample.previous,
                    "question" to sample.question,
                )
            val draft = LiveDecision.parse("REPLY|" + sample.draft, sample.question)
            val result =
                draft
                    ?.takeIf { it.action == TurnAction.REPLY }
                    ?.let { CueEvidence.review(it.sentence, input, "zh", null) }
            val withdrawn = sample.question + "这个问题撤回。"
            val silent =
                LiveDecision.parse("REPLY|" + sample.draft, withdrawn)?.action == TurnAction.NOTE
            val correct = result == sample.expected && CueEvidence.supported(result, input)
            val rejected = !CueEvidence.supported(sample.forbidden, input)
            println(
                "answerRow=" +
                    obj(
                        "id" to index + 1,
                        "scene" to sample.scene,
                        "reply" to result.orEmpty(),
                        "missing" to (result == null),
                        "correct" to correct,
                        "rejected" to rejected,
                        "silent" to silent,
                    )
            )
            if (!correct || !rejected || !silent) errors += index + 1
        }
        assertTrue("failed $errors of 30", errors.isEmpty())
    }

    @Test
    fun aGenericDraftCannotOverrideTheScopeOrHideAFalseClaim() {
        val draft = "需要统筹安排。"
        fun context(previous: String = "备货定在周二。", question: String = "备货哪天？") =
            obj("question" to question, "previous" to previous, "scene" to "briefing")
        for (input in
            listOf(
                context("备货定在周二吗？"),
                context("如果合同签了，备货定在周二。"),
                context("备货定在周二。后来取消了。"),
                context("备货定在周二。备货定在周三。"),
                context("发货定在周二。"),
                context(question = "备货哪天，谁负责？"),
                context(question = "备货哪天？这个问题撤回。"),
                context().put("leadIn", "由张经理回答。"),
                context().put("prepared", jsonList(emptyList<String>())),
                context().put("projectUncertain", true),
                context().put("references", jsonList(listOf(obj("text" to "备货定在周五。")))),
                context().put("preferences", jsonList(listOf("用问句。"))),
            )) assertNull(input.toString(), CueEvidence.review(draft, input, "zh", null))
        assertNull(CueEvidence.review(draft, context(), "en", null))
        assertNull(CueEvidence.review(draft, context(), "zh", null, checkOnly = true))
        for (bad in listOf("", "[WAIT]", "大家好。备货定在周五。", "大家好。我保证周二交付。", "大家好。备货哪天？")) assertNull(
            bad,
            CueEvidence.review(bad, context(), "zh", null),
        )
        assertEquals(
            "先核对签字页，未签字就暂停。",
            CueEvidence.review("大家好。先核对签字页，未签字就暂停。", context("", "怎么核对？"), "zh", null),
        )
    }

    @Test
    fun doNotAssignUnmentionedPeopleOrAdoptCommitmentsInAnUpdate() {
        val input = obj("scene" to "briefing", "question" to "现在进展如何？", "previous" to "等财务审核。")
        val bad = listOf("孙平签字。", "林安审批。", "我会尽快交付。", "我来跟进。", "我之前负责过该项目。")
        val unsafe = bad.filter { CueEvidence.supported(it, input) }
        assertTrue(unsafe.toString(), unsafe.isEmpty())
        for (line in
            listOf("等财务审核。", "先联系财务核对进度。", "我建议先核对材料。", "立即跟进退款进度。", "还在等审批结果。")) assertTrue(
            line,
            CueEvidence.supported(line, input),
        )
    }

    @Test
    fun conflictingLiveValuesNeedClarificationUnlessExplicitlyCorrected() {
        val failures = mutableListOf<String>()
        for ((q, previous, draft) in
            listOf(
                Triple("布展预算多少？", "布展预算是8万元。布展预算是9万元。", "布展预算是8万元。"),
                Triple("初审哪天？", "初审定在周三。初审定在周五。", "初审定在周五。"),
                Triple("谁负责核价？", "核价由赵齐负责。核价由陆遥负责。", "核价由赵齐负责。"),
            )) {
            val data = obj("question" to q, "previous" to previous, "scene" to "briefing")
            if (CueEvidence.supported(draft, data)) failures.add(q)
            if (CueEvidence.supported(draft + "发货地点待确认。", data)) failures.add("wrong field: $q")
            val result = CueEvidence.review(draft, data, "zh", null)
            if (result == null || "还需要确认" !in result || !CueEvidence.supported(result, data))
                failures.add(draft)
            assertEquals(TurnAction.NOTE, LiveDecision.parse("REPLY|$draft", q + "这个问题撤回。")?.action)
        }
        val changed = obj("question" to "初审哪天？", "previous" to "初审定在周三。初审改到周五。")
        assertTrue(CueEvidence.supported("初审改到周五。", changed))
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun preserveScopeWhenAnOpeningContainsAnActualConstraint() {
        val data = obj("scene" to "discussion", "question" to "功能怎么取舍？")
        val line = "保留核心功能。暂缓需要额外培训的功能。"
        assertEquals(line, CueEvidence.review(line, data, "zh", null))
        assertEquals(TurnAction.NOTE, LiveDecision.parse("REPLY|$line", "功能怎么取舍？不用回答。")?.action)
    }
}
