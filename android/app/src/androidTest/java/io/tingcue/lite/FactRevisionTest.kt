// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class FactRevisionTest {
    @Test
    fun currentCorrectionWinsOverAStaleReferenceEvenAcrossSegments() {
        val failures = mutableListOf<String>()
        fun probe(old: String, previous: String, ask: String, current: String, stale: String) {
            val data =
                obj(
                    "question" to ask,
                    "previous" to previous,
                    "references" to jsonList(listOf(obj("text" to old))),
                )
            if (CueEvidence.supported(stale, data)) failures += "accepted $stale"
            if (!CueEvidence.supported(current, data)) failures += "lost $current"
        }
        probe("试点预算为十五万元。", "试点预算更正为一点五万元。", "审批金额多少", "审批金额1.5万元。", "审批金额15万元。")
        probe("初稿周三提交。", "初稿改到下周一提交。", "初稿什么时候交", "下周一交。", "周三交。")
        probe("", "演示周三，验收改到周五。", "演示周几", "周三演示。", "周四演示。")
        probe("", "场地费用从16万元调至4万元。", "原来和现在各是多少？", "原来16万，现在4万。", "现在40万。")
        probe("", "交接安排尚未确定。", "那谁能负责？", "交接人还没定。", "由刘青负责。")
        probe("", "本月不扩大试点。", "这个月扩大试点吗？", "本月不扩大试点。", "本月扩大试点。")
        probe("", "功能已测试，未验收。", "现在到哪一步了？", "已测试，等待验收。", "已测试，已验收。")
        probe("", "预算8万美元。", "预算多少？", "预算8万美元。", "预算8万元。")
        probe("", "预算8万元。", "预算多少？", "预算8万元。", "预算8万美元。")
        probe("", "款项尚未核实。", "预算是8万元吗？", "金额还没核实。", "预算8万元。")
        assertTrue(failures.joinToString(), failures.isEmpty())
    }
}
