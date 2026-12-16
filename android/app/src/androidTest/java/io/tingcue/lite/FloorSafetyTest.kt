// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class FloorSafetyTest {
    @Test
    fun aMistakenReplyCannotOverrideTheClosingClauseOrAnAdjacentAssignment() {
        val assigned = "下一题请运营组来答。"
        val ask = "现场人手不够怎么办？"
        val context = obj("utterance" to ask)
        TurnRouting.attach(context, assigned)
        val misses =
            listOf(
                    "这件事由法务同事回答，谁负责？",
                    "怎么投票？这题交给采购组。",
                    "先做什么？先做流程核对。",
                    "哪天提交？就定周三。",
                    "需要改吗？我想清楚了，先不改。",
                )
                .filterNot { ReplyReview.hasVeto(it) }
        assertTrue(
            "missed $misses, $context",
            misses.isEmpty() && TurnRouting.reserved(context.optString("leadIn"), ask),
        )
        assertFalse(TurnRouting.reserved(assigned, "现在大家怎么选？"))
        assertFalse(ReplyReview.hasVeto("先做什么？先做流程核对吗？"))
        assertFalse(ReplyReview.hasVeto("这题交给采购组。大家还有什么意见？"))
    }

    @Test
    fun excludedBackgroundAndEchoHaveNoArchiveEvenAfterALateCoach() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "floor-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("离线", "zh")
            val inline = Executor { it.run() }
            val log =
                CloudTranscript(db, id, inline, inline, inline, { _, _ -> error("offline") }, {})
            val answer = "预算先保留检测费。"
            val room = "小方，请你回答预算问题。"
            val turns = listOf("嗯。", "…", "喂，家里装修预算多少？", "点击购物车，限时特价。", answer, room)
            val actions = mutableListOf<TurnAction>()
            turns.forEachIndexed { i, text ->
                log.appendRoom(
                    text,
                    null,
                    null,
                    { words ->
                        when {
                            PlaybackWindow.isEcho(words, answer) -> TurnAction.DROP
                            words == room ->
                                ReplyReview.decide(words, TurnAction.REPLY) { error("review") }
                            else -> TurnAction.BACKGROUND
                        }
                    },
                    { fail() },
                    liveTurn = i + 1,
                ) { _, _, action ->
                    actions += action
                }
            }
            log.coach(3, "过时提示")
            log.close()
            assertEquals(
                listOf(
                    TurnAction.DROP,
                    TurnAction.DROP,
                    TurnAction.BACKGROUND,
                    TurnAction.BACKGROUND,
                    TurnAction.DROP,
                    TurnAction.NOTE,
                ),
                actions,
            )
            assertEquals(room, db.pending().single().text)
            assertEquals(
                1L,
                db.rows("SELECT count(*) FROM turns WHERE meeting=?", id) { it.getLong(0) }.single(),
            )
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
