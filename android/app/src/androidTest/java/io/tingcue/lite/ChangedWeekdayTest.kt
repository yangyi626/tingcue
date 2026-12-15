// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class ChangedWeekdayTest {
    @Test
    fun currentStatementOverridesContradictorySources() {
        for ((q, day) in
            listOf(
                "试点报告改到周三交了，那现在报告最晚哪天交？" to "周三",
                "合同延期到下周五，合同什么时候交？" to "下周五",
                "验收提前到本星期一。验收哪天？" to "本周一",
                "演示改为礼拜天举行，演示星期几？" to "周日",
                "The release was moved to next Thursday. When is the release now?" to "下周四",
            )) {
            val corrected = requireNotNull(ChangedWeekday.current(q)) { q }
            assertEquals(q, "最新日期是" + day + "。", corrected.answer("zh"))
        }
        assertEquals(
            "The new date is next Friday.",
            ChangedWeekday.current("合同延期到下周五，合同什么时候交？")?.answer("en"),
        )
    }

    @Test
    fun noDecisionForAProposalQuoteHistoricalComparisonOrDifferentItem() {
        for (q in
            listOf(
                "试点报告改到周三交了，合同最晚哪天交？",
                "如果报告改到周三，报告最晚哪天交？",
                "有人说试点报告改到周三，报告哪天交？",
                "报告不要改到周三，报告哪天交？",
                "报告改到周三，报告原来哪天交？",
                "报告改到周三，报告哪天交，谁来签？",
                "报告改到周三，后来改到周四，报告哪天交？",
                "报告改到周三了吗？",
                "报告改到周三，周三需要几个人？",
                "The launch was moved to Wednesday. When is the review now?",
                "If the report was moved to Wednesday, when is the report due?",
                "The report was not moved to Wednesday. When is the report due?",
                "报告最晚哪天交？",
            )) assertNull(q, ChangedWeekday.current(q))
    }
}
