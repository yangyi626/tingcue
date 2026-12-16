// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class InterferenceBoundaryTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val agent = Agent(Credentials(ctx, "no-requests"))

    private fun screen(text: String, topic: String = "", previous: String = "") =
        MixedSpeech.screen(text, topic, previous, "discussion", "zh", agent, TurnMetrics(0))

    @Test
    fun mentionsAreNotEvidenceOfASideConversation() {
        for (q in
            listOf(
                "旁边那位，请你说一下你的方案。",
                "下班后做灰度测试，有哪些风险？",
                "直播间优惠券的成本由哪个部门承担？",
                "做广告时怎样判断扫码转化率？",
                "下一期节目的赞助合同什么时候到期？",
                "谁负责处理背景音乐和掌声？",
                "【掌声】我们决定按期交付。",
                "好的，合同改为下周二签。",
                "好，我负责安排上线。",
                "收到的回执如何校验？",
                "Yes, I'll do it.",
                "这次只讨论咖啡外卖，先上线什么？",
                "为什么观众没法点击购物车？",
                "为什么用户无法点击链接领取优惠券？",
                "主播带你点击链接，这句台词合适吗？",
                "小叶，请你回答。咱们的装修预算还差多少？",
                "今晚要不要点咖啡？这句点单话术自然吗？",
                "请你说明直播间的付费转化情况。",
                "我们的文案是“限时特价，现在下单立减”，需要改吗？",
            )) assertEquals(q, q, screen(q).text)
        val q = "今晚要不要点咖啡？"
        assertEquals("", screen(q, "后端迁移").text)
        assertEquals(q, screen(q, "咖啡店培训").text)
        assertEquals(q, screen(q, previous = "今晚给参会者订咖啡。").text)
    }

    @Test
    fun aWholeAcknowledgmentCannotStopOrReplaceAConfirmedCue() {
        for (output in listOf(null, CueOutput.BLUETOOTH, CueOutput.SPEAKER)) {
            val log = TurnDiagnostics(true, false)
            val trace = log.capture(1, 16000, 0, false, 400)
            trace.screened(TurnAction.REPLY, 8, true, false, 500)
            val stops = mutableListOf<String>()
            val floor = LiveFloor(log, { stops.add("retire") }, { stops.add("stop") })
            log.show(1, obj())
            if (output != null) trace.started(output)
            for ((index, ack) in
                listOf("嗯。", "嗯，好。", "好的", "好的好的。", "Okay.", "Uh-huh.", "知道了。", "明白了。")
                    .withIndex()) {
                val action =
                    when {
                        isFiller(ack) -> TurnAction.DROP
                        screen(ack).text.isEmpty() -> TurnAction.BACKGROUND
                        else -> TurnAction.NOTE
                    }
                floor.screened(index + 2, action)
                assertTrue(ack, floor.permits(1))
            }
            assertEquals(emptyList<String>(), stops)
            assertEquals(if (output == null) "SYNTHESIZING" else "PLAYING", trace.result())
            floor.screened(12, TurnAction.NOTE)
            assertFalse(floor.permits(1))
        }
        for (notAck in listOf("可以。", "已确认。", "我同意。", "收到两笔款。", "先等一下。", "好的？", "为什么？")) {
            assertEquals(notAck, notAck, screen(notAck).text)
        }
    }

    @Test
    fun incoherentSpeakerFragmentsStayOutOfTheKnowledgePath() {
        for (q in
            listOf("报告改到[听不清]提交，现在几点交？", "We set [inaudible] as the deadline.", "预算改成【多人重叠】万元。")) {
            val result = screen(q)
            assertTrue(q, result.uncertain)
            assertTrue(q, result.mixed)
        }
        val q = "昨天有人说听不清，我们要换麦克风吗？"
        assertEquals(q, screen(q).text)
    }

    @Test
    fun recoveryRequiresAContiguousConfirmedMeetingExcerpt() {
        val ad = "限时特价，现在下单送配件！"
        val call = "喂，妈妈，我在开会。"
        val q = "改到周三后，谁来跟进？"
        for (raw in listOf(ad + q, q + call, ad + " " + q + "  " + call + "  ")) {
            for (code in listOf("EXCERPT", "WHOLE", "UNSURE", "OUTSIDE")) {
                var count = 0
                val selected =
                    MixedSpeech.select(raw, "排期", "", simultaneous = true) { plan ->
                        count++
                        assertEquals(q, plan.middle)
                        assertTrue(plan.middle in plan.original)
                        code
                    }
                assertEquals(1, count)
                assertEquals(if (code == "EXCERPT") q else "", selected.text)
            }
        }
        for (raw in listOf("不能改到周五。" + ad + q, "喂，妈，先别回答。" + q, q + "喂，妈，预算是两万元。")) {
            val selected = MixedSpeech.select(raw, "排期", "", false) { error("unsafe cut") }
            assertEquals(raw, "", selected.text)
        }
        assertEquals(q, MixedSpeech.select(q, "排期", "", true) { "WHOLE" }.text)
        assertTrue(MixedSpeech.select(q, "排期", "", true) { "UNSURE" }.uncertain)
    }

    @Test
    fun aSeparateWorkSentenceCannotExemptUnrelatedSpeech() {
        for (outside in listOf("喂，爸爸，我晚点回你。", "帮我点杯咖啡。", "感谢收看，我们下期再见。", "限时特价，马上下单。")) {
            for (room in listOf("谁来审核文案？", "我们的脚本由同事确认。", "付款流程异常，应该怎么处理？", "今天讨论转化率。")) {
                for (raw in listOf(outside + room, room + outside)) {
                    val selected = MixedSpeech.select(raw, "运营评审", "", false) { "EXCERPT" }
                    assertEquals(raw, room, selected.text)
                    assertTrue(selected.mixed)
                    val disputed = MixedSpeech.select(raw, "运营评审", "", false) { "WHOLE" }
                    assertTrue(raw, disputed.uncertain && disputed.text.isEmpty())
                }
            }
        }
        val middle = "合同已签署。帮我点杯咖啡。谁来审核文案？"
        assertTrue(
            MixedSpeech.select(middle, "运营评审", "", false) { error("unsafe splice") }.text.isEmpty()
        )
        val script = "感谢收看，我们下期再见。这句台词自然吗？"
        assertEquals(script, screen(script).text)
    }

    @Test
    fun theRemainderOfAPitchOrAnOrderIsNotAMeetingExcerpt() {
        for (text in
            listOf("还在为库存发愁吗？点击链接领取优惠。", "直播间的朋友们。点击购物车，限时特价。", "帮我点杯咖啡。少糖。", "帮我点杯咖啡。加冰。")) {
            val choice = MixedSpeech.select(text, "排期", "", false) { "EXCERPT" }
            assertTrue(text, choice.text.isBlank())
        }
        val work = "谁来改“年度计划”那段文案？"
        val raw = "感谢收看，我们下期再见。" + work
        assertEquals(work, MixedSpeech.select(raw, "排期", "", false) { "EXCERPT" }.text)
        assertTrue(MixedSpeech.select(raw, "排期", "", false) { "WHOLE" }.text.isEmpty())
    }
}
