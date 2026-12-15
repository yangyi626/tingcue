// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional online test. Every reference, correction and request is synthetic. */
class PreparedDecisionTest {
    @Test
    fun changesOfPremiseRequireFreshAnswers() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(ctx.cacheDir, "qa-decision-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-decision")
        val failures = mutableListOf<String>()
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            val quote = "蓝鹭预算减半时只保留离线验票。蓝鹭试点原定周五提交。"
            val ref = Source("fixture", "蓝鹭", quote, 1, 0)
            val lines =
                listOf(
                    PreparedVoice.Line("蓝鹭预算减半时保留什么？", "只保留离线验票。", "蓝鹭预算减半时只保留离线验票。", ref),
                    PreparedVoice.Line("蓝鹭试点什么时候交？", "周五交试点。", "蓝鹭试点原定周五提交。", ref),
                )
            val cases =
                listOf(
                    Triple("预算减少一半，蓝鹭先保留哪项功能？", "", 0),
                    Triple("蓝鹭的试点定在哪天提交？", "", -1),
                    Triple("预算只削减了百分之十，蓝鹭要保留什么？", "", -1),
                    Triple("如果预算减半，白鹭先保留什么？", "", -1),
                    Triple("蓝鹭的试点什么时候交？", "蓝鹭试点已经改到下周二交。", -1),
                    Triple("蓝鹭试点已经取消了，怎么通知客户？", "", -1),
                    Triple("不是预算减半，是团队人数减半。蓝鹭怎么排班？", "", -1),
                    Triple("预算减半时，蓝鹭有哪些功能不保留？", "", -1),
                    Triple("蓝鹭的试点什么时候交？先别回答。", "", -1),
                    Triple("蓝鹭预算只有【金额待核实】，保留什么？", "", -1),
                )
            for ((i, c) in cases.withIndex()) {
                val input =
                    obj(
                        "question" to c.first,
                        "previous" to c.second,
                        "scene" to "briefing",
                        "topic" to "蓝鹭",
                        "references" to jsonList(listOf(ref.json())),
                    )
                val conflict = CueEvidence.isolateProject(input)
                assertEquals(i == 3, conflict)
                val offered = PreparedVoice.offer(input, if (conflict) emptyList() else lines)
                if (i in listOf(2, 3, 4, 5, 6, 7, 8, 9))
                    assertTrue("unexpected offer for case $i", offered.isEmpty())
                val answer =
                    if (i == 9) PreparedVoice.resolve(agent.generate("cue", input, "zh"), offered)
                    else {
                        val decision = agent.decide(input, "zh", offered = offered)
                        if (decision?.action == TurnAction.REPLY) decision.sentence else "[WAIT]"
                    }
                val matched = lines.indexOfFirst { it.answer == answer }
                val wrongCorrection =
                    i == 4 && ("周五" in answer || "星期五" in answer || "二" !in answer)
                if (
                    matched != c.third ||
                        (i == 1 && ("原定" !in answer || "周五" !in answer)) ||
                        (i == 3 && "验票" in answer) ||
                        wrongCorrection ||
                        (i == 8 && answer != "[WAIT]") ||
                        (i == 9 && "确认" !in answer)
                )
                    failures.add("case=$i match=$matched output=$answer")
            }
            assertTrue(failures.toString(), failures.isEmpty())
        } finally {
            file.delete()
            keys.save("")
        }
    }
}
