// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MixedSpeechTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val lost = "帮我点杯咖啡，嘉宾不要藏。那现在报告最晚哪天交？"
    private val side = "帮我点杯咖啡。"
    private val update = "试点报告改到周三交了，那现在报告最晚哪天交？"
    private val cases =
        listOf(
            Triple(lost, "试点进度", ""),
            Triple(side + update, "试点进度", update),
            Triple(side + "预算减半，先留哪个功能？", "功能取舍", "预算减半，先留哪个功能？"),
            Triple("试点报告什么时候交？" + side, "试点进度", "试点报告什么时候交？"),
            Triple("喂妈，晚点打给你。试点报告什么时候交？", "试点进度", "试点报告什么时候交？"),
            Triple(
                "Get me a coffee. When is the pilot report due?",
                "Pilot schedule",
                "When is the pilot report due?",
            ),
            Triple("帮我点杯咖啡。这句点单话术自然吗？", "咖啡店点单培训", "帮我点杯咖啡。这句点单话术自然吗？"),
            Triple("只剩十分钟了，怎么把方案选出来？", "讨论", "只剩十分钟了，怎么把方案选出来？"),
            Triple(side + "让李经理回答，哪天交报告？", "试点进度", "让李经理回答，哪天交报告？"),
            Triple("帮我点杯咖啡，加冰。外卖放楼下。", "试点进度", ""),
        )

    @Test
    fun restrictChoices() {
        val plan = requireNotNull(MixedSpeech.propose(lost))
        for (code in listOf("WHOLE", "EXCERPT", "OUTSIDE", "UNSURE")) assertEquals(
            "",
            MixedSpeech.choose(plan, code).text,
        )
        val missing = requireNotNull(MixedSpeech.propose(side + "试点改到了。那现在报告什么时候交？"))
        assertTrue(MixedSpeech.choose(missing, "WHOLE").uncertain)
        assertTrue(runCatching { MixedSpeech.choose(plan, "EXCERPT 周五") }.isFailure)
        for (text in
            listOf(
                "周三帮我点杯咖啡。",
                "请你帮我点杯咖啡。",
                "不要回答帮我点杯咖啡。",
                "帮我点杯咖啡预算100元。",
                "举例帮我点杯咖啡。",
            )) assertNull(text, MixedSpeech.propose(text + update))
        for ((i, c) in cases.withIndex()) {
            if (i == 7) assertNull(MixedSpeech.propose(c.first))
            else {
                val p = requireNotNull(MixedSpeech.propose(c.first)) { c.first }
                val verdict =
                    when (i) {
                        0 -> "UNSURE"
                        6 -> "WHOLE"
                        9 -> "OUTSIDE"
                        else -> "EXCERPT"
                    }
                assertEquals(c.first, c.third, MixedSpeech.choose(p, verdict).text)
            }
        }
    }

    @Test
    fun archiveAndRecallOnlySeeSelectedText() {
        val name = "qa-mixed-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val transcript =
                CloudTranscript(db, db.start("", "zh"), inline, inline, inline, { _, _ -> "" }, {})
            val seen = mutableListOf<String>()
            val resolved = mutableListOf<Pair<String, TurnAction>>()
            var failures = 0
            for ((i, raw) in
                listOf(lost, side + update, side + update, side + update).withIndex()) {
                transcript.appendRoom(
                    raw,
                    null,
                    null,
                    {
                        seen.add(it)
                        TurnAction.REPLY
                    },
                    { failures++ },
                    liveTurn = i + 1,
                    isolate = {
                        if (i == 2) throw java.io.IOException()
                        if (i == 3) MixedSpeech.Selection("伪造周五", true)
                        else MixedSpeech.choose(requireNotNull(MixedSpeech.propose(it)), "EXCERPT")
                    },
                ) { text, _, action ->
                    resolved.add(text to action)
                }
            }
            transcript.close()
            assertEquals(2, failures)
            assertEquals(listOf(update), seen)
            assertEquals(
                listOf(
                    "" to TurnAction.BACKGROUND,
                    update to TurnAction.REPLY,
                    "" to TurnAction.DROP,
                    "" to TurnAction.DROP,
                ),
                resolved,
            )
            assertEquals(update, db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun liveCases() {
        val key = File(ctx.cacheDir, "qa-mixed-key")
        assumeTrue(key.isFile)
        val keys = Credentials(ctx, "qa-mixed")
        val rows = JSONArray()
        try {
            keys.save(key.readText().trim())
            key.delete()
            val agent = Agent(keys)
            for ((raw, topic, expected) in cases) {
                val start = SystemClock.elapsedRealtime()
                val result = runCatching {
                    MixedSpeech.screen(
                            raw,
                            topic,
                            "",
                            "discussion",
                            if (raw.startsWith("Get")) "en" else "zh",
                            agent,
                            TurnMetrics(start),
                        )
                        .text
                }
                rows.put(
                    obj(
                        "raw" to raw,
                        "expected" to expected,
                        "actual" to (result.getOrNull() ?: "ERROR"),
                        "ms" to SystemClock.elapsedRealtime() - start,
                        "ok" to (result.getOrNull() == expected),
                    )
                )
            }
            for (i in 0 until rows.length()) assertTrue(
                "case $i",
                rows.getJSONObject(i).getBoolean("ok"),
            )
        } finally {
            key.delete()
            keys.save("")
            File(ctx.cacheDir, "qa-mixed-results.json").writeText(rows.toString())
        }
    }
}
