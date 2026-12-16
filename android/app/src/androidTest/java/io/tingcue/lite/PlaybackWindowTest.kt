// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class PlaybackWindowTest {
    @Test
    fun aSecondCueDoesNotEraseTheFirstBeforeItsSegmentEnds() {
        val window = PlaybackWindow()
        val a = "先核实供应商资质。"
        val b = "合同条款需要重新确认。"
        window.started(a, 1000)
        window.finished(2200)
        window.finished(3500)
        window.started(b, 2800)
        val both = window.overlapping(2600, 3100)
        assertTrue(PlaybackWindow.isEcho(a, both))
        assertTrue(PlaybackWindow.isEcho(b, both))
        assertFalse(PlaybackWindow.isEcho(a, window.overlapping(2651, 3100)))
        assertFalse(PlaybackWindow.isEcho(b, window.overlapping(1000, 2799)))
        assertEquals("", window.overlapping(3000, 2900))
        window.finished(3400)
        assertEquals(b, window.overlapping(3850, 4100))
        assertEquals("", window.overlapping(3851, 4100))
    }

    @Test
    fun onlyLiteralFragmentsWithEnoughEvidenceCanBeEchoes() {
        val line = "先确认下周的交付时间，再考虑是否调整预算。"
        for (echo in
            listOf(
                "先确认下周的交付时间。",
                "再考虑是否调整预算",
                "嗯，先确认下周的交付时间。",
                "先确认 下周的交付时间 再考虑，是否调整预算。",
                line + line,
            )) assertTrue(echo, PlaybackWindow.isEcho(echo, line))
        assertTrue(PlaybackWindow.isEcho("先定范围。", "先定范围！"))
        assertTrue(PlaybackWindow.isEcho("First, check the total.", "First check the total!"))
        assertTrue(
            PlaybackWindow.isEcho(
                "Confirm the delivery date.",
                "Confirm the delivery date, then review the cost.",
            )
        )
        assertTrue(PlaybackWindow.isEcho("请先确认供应商的资质", "请先确认供应商的资质是否符合要求。"))
        assertFalse(PlaybackWindow.isEcho("交付时间？", line))
        assertFalse(PlaybackWindow.isEcho("好的。", "好的。"))
        assertFalse(PlaybackWindow.isEcho("周五？", "周五。"))
        assertFalse(PlaybackWindow.isEcho(line, ""))
    }

    @Test
    fun noFuzzyEditsOfTheDecisionAndNoLossOfNewQuestions() {
        for ((actual, played) in
            listOf(
                "计划下周不交付" to "计划下周交付",
                "明天可以正式发布。" to "明天不可以正式发布。",
                "批准合同延期三周。" to "不能批准合同延期三周。",
                "请按周四交付。" to "请按周五交付。",
                "先确认王芳的安排。" to "先确认王方的安排。",
                "成本增加了15万元。" to "成本增加了1.5万元。",
                "总数为100件。" to "总数为100人。",
                "损失为8万元。" to "损失为-8万元。",
                "The report is due today." to "The report is due to day.",
                "预计是三周吗？" to "预计是三周。",
                "先按第一版做，谁负责？" to "先按第一版做。",
                "不对，先确认交付时间。" to "先确认交付时间。",
                "先确认供应商的资质" to "先确认供应商的资质没有问题吗？",
                "重新确认交付日期。" to "不，重新确认交付日期。",
            )) assertFalse(actual, PlaybackWindow.isEcho(actual, played))
    }

    @Test
    fun knownCuesLeaveOnlyAContiguousRoomExcerpt() {
        val a = "请先确认交期。"
        val b = "预算最多是1.5万元。"
        val q = "负责人是谁？"
        val cues = "$a\n$b"
        assertTrue(PlaybackWindow.isEcho(a + b, cues))
        for (raw in listOf(a + q, q + b, a + q + b, "请先 确认交期，" + q, a + b + q)) {
            val selection =
                MixedSpeech.withoutPlayback(raw, cues) {
                    assertEquals(q, it)
                    MixedSpeech.Selection(it, sessionOnly = true)
                }
            assertEquals(q, selection.text)
            assertTrue(selection.mixed && selection.sessionOnly)
            assertTrue(selection.text in raw)
        }
        assertEquals(
            "Who is next?",
            PlaybackWindow.roomText("Check the date. Who is next?", "Check the date!"),
        )
        for (raw in listOf(a, a + b, a + "嗯", "嗯，" + b)) {
            assertEquals(
                "",
                MixedSpeech.withoutPlayback(raw, cues) { error("echo reached screening") }.text,
            )
        }
        for (raw in listOf("不对，" + a, "预算最多是15万元。" + q, "请先确认交期吗？", "是“请先确认交期”这句吗？")) {
            assertEquals(raw, PlaybackWindow.roomText(raw, cues))
        }
        assertEquals(a + q, PlaybackWindow.roomText(a + q, ""))
        val split = MixedSpeech.withoutPlayback("先别答。" + a + q, cues) { error("unsafe splice") }
        assertTrue(split.text.isEmpty() && split.uncertain)
        val held =
            MixedSpeech.withoutPlayback(a + q, cues) { MixedSpeech.Selection(it, uncertain = true) }
        assertTrue(held.uncertain && held.mixed)
    }
}
