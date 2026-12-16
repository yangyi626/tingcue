// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AnswerBoundaryTest {
    private fun session(question: String, previous: String, vararg refs: String) =
        obj(
            "question" to question,
            "previous" to previous,
            "scene" to "briefing",
            "references" to jsonList(refs.map { obj("text" to it) }),
        )

    @Test
    fun onlyRepairCompleteSingleFieldRepliesWhereRewritingIsAllowed() {
        val q = "展台预算多少"
        fun input() = session(q, "展台预算从21万元调至14万元。", "展台预算是21万元。")
        val draft = "展台预算21万元。"
        assertEquals("展台预算调至14万元。", CueEvidence.review(draft, input(), "zh", null))
        assertNull(CueEvidence.review(draft, input(), "zh", null, checkOnly = true))
        assertNull(CueEvidence.review(draft, input(), "en", null))
        for (data in
            listOf(
                input().put("projectUncertain", true),
                input().put("leadIn", "这是客户说的原话。"),
                input().put("voiceHint", "similar_to_recent_background_voice"),
                input().put("prepared", JSONArray()),
                input().put("preferences", jsonList(listOf("先说数字。"))),
                input().put("question", "张经理，展台预算多少"),
                input().put("question", "展台预算多少，为什么调整"),
                input().put("question", "谁审批，展台预算多少"),
                input().put("question", "展台预算多少，等我说完"),
                session("推广预算多少", "展台预算从21万元调至14万元。"),
                session(q, "如果展台预算从21万元调至14万元。"),
                session(q, "展台预算从21万元调至14万元吗？"),
            )) assertNull(data.toString(), CueEvidence.review(draft, data, "zh", null))
        for (line in listOf("", "[WAIT]", "REPLY|$draft", "我保证展台预算21万元。", "21万元吗？", "21万元，周五打款。")) {
            assertNull(line, CueEvidence.review(line, input(), "zh", null))
        }
    }

    @Test
    fun differentTasksDoNotBorrowAValueFromEachOther() {
        val errors = mutableListOf<String>()
        fun probe(
            question: String,
            previous: String,
            good: String,
            bad: String,
            vararg refs: String,
        ) {
            val data = session(question, previous, *refs)
            if (!CueEvidence.supported(good, data)) errors += "lost $good"
            if (CueEvidence.supported(bad, data)) errors += "accepted $bad"
        }
        for ((a, b) in listOf("复核" to "答辩", "验收" to "彩排", "提交初稿" to "提交终稿")) {
            probe(a + "周几", a + "周三，" + b + "改到周五。", a + "周三。", a + "周五。")
            probe(b + "几号", a + "改到六月八日，" + b + "六月九日。", b + "6月9日。", b + "6月8日。")
            probe(a + "改到周三，" + b + "周几", "", b + "日期还没定。", b + "周三。")
            probe(a + "由谁负责", "林苗负责" + b + "，王松负责" + a + "。", "王松负责" + a + "。", "林苗负责" + a + "。")
            probe(a + "费用多少", a + "费用9万元，" + b + "费用3万元。", a + "费用9万元。", a + "费用3万元。")
        }
        probe("报告哪天交", "报告改到周四。\n周四只是提议，报告交期未定。", "交期还没定。", "报告周四交。")
        probe("样机什么时候交付", "样机交期改至下周二。\n资料已齐。", "样机下周二交付。", "样机周三交付。", "样机周三交付。")
        probe("目前预算呢", "预算：不是八万元，是六万元。", "目前是6万。", "目前是8万。")
        probe("谁审批", "测试组负责复核。\n审批人尚未明确。", "审批人还没定。", "测试组审批。")
        probe("何时验收", "验收改到6月22日，复核6月21日。", "验收6月22日。", "验收6月21日。")
        probe("何时验收", "验收从3月1日改到4月1日。", "4月1日验收。", "3月1日验收。")
        probe("谁负责回访", "回访负责人是杨禾。", "杨禾负责回访。", "杨禾的同事负责回访。")
        probe("哪天交", "交付改到下星期四。", "下周四交。", "周四交。", "周四交。")
        probe("为什么不发布", "验收尚未通过。", "因为验收没通过。", "验收通过了。")
        assertTrue(errors.joinToString(), errors.isEmpty())
    }

    @Test
    fun preserveFactsUnderSafeChangesOfLanguageStyleOrSubject() {
        val failures = mutableListOf<String>()
        fun ok(question: String, previous: String, sentence: String) {
            if (!CueEvidence.supported(sentence, session(question, previous))) failures += sentence
        }
        ok("先做什么", "财务尚未确认。", "先确认财务是否同意。")
        ok("暂停的原因呢", "因为暴雨暂停。", "由于暴雨，暂时停工。")
        ok("怎么分工", "有两个人。", "一个人负责分流，另一个人引导入场。")
        ok("先谈什么", "", "先确认谁负责最后签字。")
        ok("为什么延期", "还没有完成验收。", "因为验收还没完成。")
        ok("怎么跟大家开场", "", "遇到问题时，谁愿意第一个举手？")
        ok("谁签字", "林秋负责签字。", "最后由林秋签字。")
        ok("还差哪一步", "财务尚未批准。", "还在等财务批准。")
        ok("还差哪一步", "未通过验收。", "还需要通过验收。")
        ok("新时间呢", "答辩改到四月一日。", "The defense is on April 1.")
        ok("谁来决定", "由技术组决定。", "技术组决定。")
        ok("哪天上线", "上线从周三改到周五。", "周五上线。")
        ok("What is the meeting date?", "会议在本周六。", "The meeting is this Saturday.")
        ok("谁负责复核", "由林夏负责复核。", "复核负责人是林夏。")
        ok("谁来确认", "还没指派确认人。", "确认人尚未指定。")
        assertTrue(failures.joinToString(), failures.isEmpty())
    }

    @Test
    fun referencesAndCorrectionsCannotBeOverruledByQuestionsOrGuesses() {
        val failures = mutableListOf<String>()
        fun blocked(question: String, previous: String, sentence: String, vararg notes: String) {
            if (CueEvidence.supported(sentence, session(question, previous, *notes)))
                failures += sentence
        }
        blocked("现在谁负责", "林青不再负责验收。", "林青负责。")
        blocked("谁负责", "小李负责吗？", "小李负责。")
        blocked("哪天交", "预估周五交。", "确定周五交。")
        blocked("签字人是谁", "签字人待定。", "谁来签字？")
        blocked("能改到周三吗", "周五定稿。", "可以，改到周三。")
        blocked("预算是多少", "预算【金额待核实】。", "预算20万元。", "预算20万元。")
        blocked("申报进度呢", "资料尚未提交。", "资料已经提交。")
        blocked("验收时间呢", "验收时间从下午2点改成下午4点。", "验收下午2点。")
        blocked("验收日期呢", "验收时间从5月6日改成6月6日。", "验收时间是5月6日。")
        blocked("设备通过验收了吗", "设备没有通过验收。", "设备已经通过验收。")
        blocked("预算是多少", "批的是8万元，另有5万人次。", "预算5万。")
        blocked(
            "What is the budget?",
            "The budget is 8 dollars.",
            "The budget is 8 million dollars.",
        )
        blocked("How much is left?", "We have $40 left.", "We have $400 left.")
        blocked("When?", "The test is on Monday.", "The test is on Friday.")
        blocked("你的人生经历呢", "", "我在上一份工作中也经历过。")
        blocked("下一步呢", "", "我会在周五前完成。", "周五是目标日期。")
        blocked("预算多少", "预算是18万。", "预算一万八。")
        assertTrue(failures.joinToString(), failures.isEmpty())
    }

    @Test
    fun matchTheRequestedMilestoneAndUseOriginalMarkdownAssignments() {
        val missed = mutableListOf<String>()
        fun compare(q: String, source: String, good: String, bad: String) {
            val data = session(q, "", source)
            if (!CueEvidence.supported(good, data)) missed += "lost $good"
            if (CueEvidence.supported(bad, data)) missed += "accepted $bad"
        }
        compare("校样什么时候交", "校样周三内部评审、下周二提交。", "下周二提交。", "周三提交。")
        compare("样机几点验收", "上午九点演示，下午三点验收。", "下午3点验收。", "上午9点验收。")
        compare("谁整理反馈", "## 本次分工\n- 秦河负责整理反馈。", "秦河负责整理反馈。", "秦珊负责整理反馈。")
        compare("收件人是谁", "## 归档\n- 收件人是李蓉。", "收件人是李蓉。", "收件人是王芳。")
        compare(
            "Who owns scheduling?",
            "**Assignments**\n- Clare owns scheduling.",
            "Clare owns scheduling.",
            "Ben owns scheduling.",
        )
        compare("哪天答辩", "## 待确认\n- 答辩暂定周一。\n## 已确认\n- 答辩改到周三。", "答辩周三。", "答辩周一。")
        compare("本轮还做哪些", "更正一下，不是取消测试，只是暂停外测。", "只暂停外测。", "取消测试。")
        assertTrue(missed.toString(), missed.isEmpty())
    }

    @Test
    fun multiPartAndHistoricalQuestionsKeepTheRightOrder() {
        val current = session("复核原来和现在各是哪天", "复核从周一改到周四。")
        assertTrue(CueEvidence.supported("原定周一，现在周四。", current))
        assertFalse(CueEvidence.supported("原定周四，现在周一。", current))
        val owner = session("原来谁负责质检", "质检由小林改为顾悦。")
        assertTrue(CueEvidence.supported("原来是小林。", owner))
        assertFalse(CueEvidence.supported("原来是顾悦。", owner))
        val money = session("最初的预算是多少", "预算从18万元调整到13万元。")
        assertTrue(CueEvidence.supported("最初18万元。", money))
        assertFalse(CueEvidence.supported("最初13万元。", money))
        val pair = session("谁负责联调，哪天交付", "联调由周凯负责，周四交付。")
        assertTrue(CueEvidence.supported("周凯负责联调，周四交付。", pair))
        assertFalse(CueEvidence.supported("周凯负责联调。", pair))
    }

    @Test
    fun removeOnlyExplicitCoachingWrappersAndRevalidateTheWordsInside() {
        val data = session("怎么排队", "只开了一个通道。")
        val draft = "你可以这样说：“先给已经取号的人排队，其他人先取号。”"
        assertEquals("先给已经取号的人排队，其他人先取号。", CueEvidence.review(draft, data, "zh", null))
        assertNull(CueEvidence.review(draft, data, "zh", null, checkOnly = true))
        val english = session("How do we cut waiting time?", "")
        assertEquals(
            "Separate pickup from returns.",
            CueEvidence.review(
                "You could say: “Separate pickup from returns.”",
                english,
                "en",
                null,
            ),
        )
        for (bad in
            listOf(
                "你可以这样说：先派五个人来。",
                "建议你先用一个真实故事。",
                "你可以这样回答：合理配置资源。",
                "你可以这样说：我保证周五完成。",
                "你可以这样说：[WAIT]",
                "你可以这样回答：怎么排队？",
                "你可以这样说：先取号。先取号。",
                "你可以这么说：REPLY",
            )) assertNull(bad, CueEvidence.review(bad, data, "zh", null))
        assertNull(CueEvidence.review(draft, data.put("leadIn", "请王老师回答。"), "zh", null))
    }

    @Test
    fun restoreAnUnambiguousExclusiveObjectWithoutInferringOrDroppingConditions() {
        val q = "本轮保留哪个功能"
        val draft = "保留自助退票。"
        val input = session(q, "", "本轮只保留自助退票。")
        assertFalse(CueEvidence.supported(draft, input))
        assertEquals("只保留自助退票。", CueEvidence.review(draft, input, "zh", null))
        assertNull(CueEvidence.review(draft, input, "zh", null, checkOnly = true))
        assertNull(CueEvidence.review("只保留在线客服。", input, "zh", null))
        for (other in
            listOf(
                session(q, "", "如果预算减半，本轮只保留自助退票。"),
                session(q, "", "暂定只保留自助退票。"),
                session(q, "", "本轮只保留自助退票。", "本轮只保留人工退票。"),
                session(q, "", "本轮只保留自助退票。").put("preferences", jsonList(listOf("用第一人称"))),
                session(q, "", "本轮只保留自助退票。").put("voiceHint", "similar_to_recent_background_voice"),
            )) assertNull(other.toString(), CueEvidence.review(draft, other, "zh", null))
    }

    @Test
    fun aPartialFactOrAnUnrelatedUncertaintyDoesNotAnswerSeveralRequests() {
        val errors = mutableListOf<String>()
        val room = "接待由罗茜负责。接待预算6万元。说明会周二下午三点开始。"
        for ((question, good, partial) in
            listOf(
                Triple("接待谁负责，预算几万", "接待由罗茜负责，预算六万元。", "接待由罗茜负责。"),
                Triple("接待预算多少，谁负责", "六万，罗茜负责。", "接待预算六万。"),
                Triple("接待谁负责，预算几万", "罗茜负责，预算6万。", "罗茜负责，日期未定。"),
                Triple("说明会周几，几点开始", "周二下午三点。", "周二开始。"),
                Triple("说明会周几，几点开始", "周二下午三点。", "下午三点。"),
                Triple("谁负责接待，说明会哪天开始", "罗茜负责接待，说明会周二开始。", "罗茜负责，费用未定。"),
                Triple("谁负责接待，说明会哪天开始", "罗茜负责，周二开说明会。", "接待人是孙超，周二开始。"),
            )) {
            val data = session(question, room)
            if (!CueEvidence.supported(good, data)) errors += "lost $good"
            if (CueEvidence.supported(partial, data)) errors += "accepted $partial"
        }
        val pending = session("谁负责接待，预算几万", "接待预算六万。接待负责人还没定。")
        if (!CueEvidence.supported("接待负责人未定，预算六万。", pending)) errors += "lost explicit gap"
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun preferTheRelevantItemOverAGenericWordSharedAcrossTopics() {
        val errors = mutableListOf<String>()
        fun probe(q: String, previous: String, good: String, bad: String, vararg refs: String) {
            val data = session(q, previous, *refs)
            if (!CueEvidence.supported(good, data)) errors += "lost $good"
            if (CueEvidence.supported(bad, data)) errors += "accepted $bad"
        }
        probe("宣讲预算多少", "场租预算9万元。", "宣讲预算8万元。", "宣讲预算9万元。", "宣讲预算8万元。")
        probe("接待由谁负责", "张飞负责会务。", "接待负责人还未定。", "接待由张飞负责。")
        probe("谁负责验收", "仓库由梁燕负责。", "验收负责人尚未指定。", "梁燕负责验收。")
        probe("彩排几号", "复核定在4月2日。", "彩排日期还未定。", "彩排定在4月2日。")
        probe("采购费用多少", "运输费用为3万元。", "采购费用还没定。", "采购费用3万元。")
        probe("负责人几点到", "负责人下午三点到。", "下午三点到。", "下午四点到。")
        probe("那谁签字", "审批人是许欣。", "许欣签字。", "林楚签字。")
        probe("接待归谁", "接待负责人还没定。", "接待还没定负责人。", "接待是杨宁。")
        probe("谁负责宣讲", "宣讲由刘芳负责。更正一下，改由李茜负责。", "李茜负责宣讲。", "刘芳负责宣讲。")
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun tentativeAndConditionalChoicesCannotBecomeSettledDecisions() {
        val q = "本轮保留什么"
        val final = "只保留自助退票。"
        val missing = "保留范围还没定。"
        val failures = mutableListOf<String>()
        for ((source, qualified) in
            listOf(
                "暂定只保留自助退票。" to "暂定只保留自助退票。",
                "如果预算减半，本轮只保留自助退票。" to "预算减半时，只保留自助退票。",
                "本轮只保留自助退票吗？" to missing,
                "## 待确认\n- 本轮只保留自助退票。" to missing,
            )) {
            val input = session(q, "", source)
            if (CueEvidence.supported(final, input)) failures += "treated as fact $source"
            if (!CueEvidence.supported(qualified, input)) failures += "lost $qualified"
        }
        val resolved = session("如果预算减半，本轮保留什么", "", "如果预算减半，本轮只保留自助退票。")
        if (!CueEvidence.supported(final, resolved)) failures += "lost exact condition"
        val conflict = session(q, "", "只保留自助退票。", "只保留人工退票。")
        if (CueEvidence.supported(final, conflict) || !CueEvidence.supported(missing, conflict))
            failures += "conflict"
        assertTrue(failures.toString(), failures.isEmpty())
    }
}
