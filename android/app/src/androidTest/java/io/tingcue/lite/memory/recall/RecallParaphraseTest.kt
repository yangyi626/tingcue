// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class RecallParaphraseTest {
    private val schedule = FactKind.DATE to "客户端上线日为下周四。"
    private val budget = FactKind.AMOUNT to "试运行的预算上限为十万元。"
    private val owner = FactKind.OWNER to "本次项目负责人是小林。"
    private val decision = FactKind.DECISION to "技术方案审批状态为待复核。"

    private fun index(vararg items: Pair<FactKind, String>, revoked: Boolean = false): RecallIndex {
        val scope = ProjectScope("demo", "示例", MemoryScene.DISCUSSION, MemoryLanguage.EN,
            "lead", MemoryUse.LIVE)
        val excerpts = items.mapIndexed { n, (_, text) ->
            MemoryExcerpt(MemoryVersion("f$n", 2),
                EvidenceRef("root$n", "doc$n", 5, 10, text = TextRange(1, 0, text.length)), text)
        }
        val facts = items.mapIndexed { n, (kind, text) ->
            FactRevision("f$n", 2, scope.projectId, kind, "subject$n", "attribute", text,
                null, false, false, null, null, FactStatus.ACTIVE, listOf(excerpts[n].source))
        }
        return RecallIndex.prepare(scope, 2, 100, 500, facts, excerpts, MemoryPolicy { _, _, _, _ ->
            if (revoked) MemoryDecision.Deny(MemoryError.REVOKED) else MemoryDecision.Allow
        }) { ref -> excerpts.single { it.source == ref }.sentence }
    }

    private fun RecallIndex.search(query: String) = select(snapshot, query, 2, 101).map { it.sentence }

    private fun verify(target: Pair<FactKind, String>, vararg queries: String) {
        val others = listOf(schedule, budget, owner, decision).filter { it != target }
        val prepared = index(others[0], others[1], target)
        for (query in queries) assertEquals(query, listOf(target.second), prepared.search(query))
    }

    @Test fun paraphrasesAcrossLanguages() {
        verify(schedule, "预计哪天交付？", "几点发版？", "发布时间呢？",
            "When do we ship?", "What's the go-live date?", "When is the rollout?")
        verify(budget, "最多可以支出多少？", "经费额度是多少？", "可动用多少资金？",
            "How much can we spend?", "What's our spending cap?", "How much funding is available?")
        verify(owner, "由哪位同事牵头？", "谁接手这项工作？", "这事归谁管？",
            "Who's in charge?", "Who owns this?", "Who is leading this project?")
        verify(decision, "是否已经获批？", "审核结论呢？", "批下来了吗？",
            "Was it approved?", "Has this been signed off?", "What's the approval status?")
    }

    @Test fun englishEvidenceAndSpecificity() {
        val release = FactKind.DATE to "The release is scheduled for Thursday."
        val funding = FactKind.AMOUNT to "The project budget is capped at USD 500."
        val ownerEn = FactKind.OWNER to "Sam is in charge of implementation."
        val approval = FactKind.DECISION to "The proposal was approved yesterday."
        assertEquals(listOf(release.second), index(release, funding, approval).search("哪天上线？"))
        assertEquals(listOf(funding.second), index(ownerEn, release, funding).search("支出上限呢？"))
        assertEquals(listOf(ownerEn.second), index(approval, ownerEn).search("责任人是谁？"))
        assertEquals(listOf(approval.second), index(ownerEn, approval).search("批复了吗？"))
        val two = index(budget, FactKind.AMOUNT to "广告预算为八万元。")
        assertEquals("广告预算为八万元。", two.search("广告预算有多少？").first())
        assertEquals(listOf(owner.second), index(budget, owner).search("预算由谁负责？"))
    }

    @Test fun competingSubjectsNeverSupplyAnUnrelatedOrAmbiguousValue() {
        val ad = FactKind.AMOUNT to "广告预算为八万元。"
        val travel = FactKind.AMOUNT to "差旅预算为三万元。"
        for (both in listOf(index(ad, travel), index(travel, ad))) {
            assertEquals(listOf(ad.second), both.search("广告预算有多少？"))
            assertEquals(listOf(travel.second), both.search("差旅预算呢？"))
            assertTrue(both.search("采购预算是多少？").isEmpty())
            assertTrue(both.search("预算是多少？").isEmpty())
        }
        assertTrue(index(ad).search("差旅预算有多少？").isEmpty())
        val marketing = FactKind.AMOUNT to "Marketing budget is USD 500."
        val training = FactKind.AMOUNT to "Training budget is USD 800."
        val english = index(marketing, training)
        assertEquals(listOf(training.second), english.search("What is the training budget?"))
        assertTrue(english.search("What is the legal budget?").isEmpty())
        assertTrue(index(marketing).search("What is the travel budget?").isEmpty())
        assertTrue(english.search("How much can we spend?").isEmpty())
    }

    @Test fun questionWordsAndGenericFactKindsAloneNeverMatch() {
        val items = listOf(schedule, budget, owner, decision,
            FactKind.DATE to "The meeting date is Tuesday.",
            FactKind.AMOUNT to "发票金额为两万元。",
            FactKind.OWNER to "The author is Alex.",
            FactKind.DECISION to "The team chose a different font.")
        for (item in items) {
            val prepared = index(item)
            for (q in listOf("谁参加晚餐？", "你几点下班？", "花了多长时间？", "多少钱一杯咖啡？",
                "今天的天气如何？", "能花多少时间？", "谁参加考试通过了？", "Who was at the event?", "When is lunch?",
                "How much time can we spend?", "How much does the train ticket cost?", "Is the server available?")) {
                assertEquals("$q on ${item.second}", emptyList<String>(), prepared.search(q))
            }
        }
        val unrelated = index(*items.takeLast(4).take(3).toTypedArray())
        for (q in listOf("When can we launch?", "经费有多少？", "谁来主导？"))
            assertTrue(q, unrelated.search(q).isEmpty())
        assertTrue(index(items.last()).search("Was the proposal approved?").isEmpty())
    }

    @Test fun synonymsCannotBypassRevocationCorrectionOrScope() {
        val q = "When can we ship?"
        val prepared = index(schedule)
        assertTrue(index(schedule, revoked = true).search(q).isEmpty())
        assertTrue(prepared.search("The launch moved to Monday. $q").isEmpty())
        assertTrue(prepared.select(prepared.snapshot, q, 3, 101).isEmpty())
        assertTrue(prepared.select(prepared.snapshot, q, 2, 500).isEmpty())
        assertTrue(prepared.select(index(schedule).snapshot, q, 2, 101).isEmpty())
        prepared.revoke()
        assertTrue(prepared.search(q).isEmpty())
    }
}
