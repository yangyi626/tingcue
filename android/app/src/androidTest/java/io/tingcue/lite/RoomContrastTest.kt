// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

/** Deliberately propose REPLY even on interference. Check what survives a late coach callback. */
class RoomContrastTest {
    private val questions = listOf("预算上限是多少？", "谁来跟进验收？", "试点哪天交付？", "怎么控制成本？", "谁来核对清单？")

    @Test
    fun sameQuestionDifferentFloorAndArchive() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "contrast-" + UUID.randomUUID()
        val agent = Agent(Credentials(ctx, name))
        val db = Library(ctx, "$name.db")
        try {
            val id = db.start("试点", "zh")
            val inline = Executor { it.run() }
            val pipe = CloudTranscript(db, id, inline, inline, inline, { _, _ -> error("ASR") }, {})
            val notes = mutableListOf<String>()
            val rows = mutableListOf<String>()
            val misses = mutableListOf<String>()
            var n = 0
            fun checkTurn(
                text: String,
                expected: TurnAction,
                playback: String = "",
                overlap: Boolean = false,
                kept: String = text,
            ) {
                n++
                var actual: TurnAction? = null
                pipe.appendRoom(
                    text,
                    null,
                    null,
                    { room ->
                        TurnRouting.decide(
                            agent,
                            obj("utterance" to room),
                            "zh",
                            TurnMetrics(0),
                            LiveDecision(TurnAction.REPLY, "offline"),
                            true,
                            false,
                        ) {
                            fail("unexpected review")
                        }
                    },
                    { fail("screen $n") },
                    liveTurn = n,
                    isolate = { input ->
                        MixedSpeech.withoutPlayback(input, playback) {
                                MixedSpeech.select(it, "试点", "", overlap) { "WHOLE" }
                            }
                            .copy(sessionOnly = overlap)
                    },
                ) { _, _, result ->
                    actual = result
                }
                pipe.coach(n, "cue-$n")
                if (expected != actual) misses.add("$n $expected -> $actual")
                if (!overlap && expected in listOf(TurnAction.NOTE, TurnAction.REPLY)) {
                    notes += kept
                    rows += kept
                    if (expected == TurnAction.REPLY) rows += "cue-$n"
                }
            }
            for (q in questions) {
                checkTurn("这个问题请王芳来回答，$q", TurnAction.NOTE)
                checkTurn("隔壁桌在问，$q", TurnAction.BACKGROUND)
                checkTurn("【电视广告】$q", TurnAction.BACKGROUND)
                checkTurn(q + "我自己已经确认了。", TurnAction.NOTE)
                checkTurn("嗯，嗯，明白。", TurnAction.BACKGROUND)
                checkTurn(q, TurnAction.BACKGROUND, q)
                checkTurn("【多人重叠】$q", TurnAction.PARTIAL, overlap = true)
                checkTurn(q, TurnAction.REPLY, overlap = true)
                checkTurn(q, TurnAction.REPLY)
                checkTurn("请你回答，$q", TurnAction.REPLY)
                checkTurn("嗯，明白，$q", TurnAction.REPLY)
                checkTurn("我已经确认了。$q", TurnAction.REPLY)
                checkTurn("请王芳来回答。现在轮到你了，$q", TurnAction.REPLY)
                val cue = "先确认试点范围，再核对交付清单。"
                checkTurn("先确认试点范围。$q", TurnAction.REPLY, cue, kept = q)
            }
            pipe.close()
            assertTrue(misses.toString(), misses.isEmpty())
            assertEquals(
                rows,
                db.rows("SELECT body FROM turns WHERE meeting=? ORDER BY n", id) { it.getText(0) },
            )
            assertEquals(
                0L,
                db.rows("SELECT count(*) FROM turn_attribution WHERE identity!='UNKNOWN'") {
                        it.getLong(0)
                    }
                    .single(),
            )
            val draft = db.pending().single()
            val body = notes.joinToString("\n")
            assertEquals(body, draft.text)
            assertNotNull(db.saveArchive(draft, "offline", draft.text))
            assertEquals(
                body,
                db.rows("SELECT body FROM docs WHERE id=?", id) { it.getText(0) }.single(),
            )
            val chunks = db.rows("SELECT body FROM chunks WHERE doc=?", id) { it.getText(0) }
            assertTrue(chunks.isNotEmpty() && chunks.all { it in body })
        } finally {
            db.close()
            ctx.deleteDatabase("$name.db")
        }
    }

    @Test
    fun explicitSourcesDoNotSuppressDiscussionOrInviteAnExtraRequest() {
        fun screen(text: String) = MixedSpeech.select(text, "试点", "", false) { error("isolate") }
        for (text in
            listOf(
                "电视机前的观众朋友们，报告什么时候交？",
                "直播间的家人们，预算上限是多少？",
                "【电视声】报告什么时候交？",
                "[TV ad] When do we ship?",
                "【旁聊】谁负责？",
                "【空调声】（键盘声）",
                "[background noise] [static]",
                "邻桌在讨论，什么时候交？",
            )) assertEquals(text, "", screen(text).text)
        for (q in
            listOf(
                "电视机前的观众人数怎么统计？",
                "直播间的用户有什么建议？",
                "【键盘声】谁来验收？",
                "电视广告的预算是多少？",
                "“【电视广告】谁负责？”这句台词合适吗？",
                "明白？",
                "隔壁桌在问卷里填了什么？",
                "请你确认一下王芳负责什么？",
            )) assertEquals(q, q, screen(q).text)
    }

    @Test
    fun onlyCompleteSafePlaybackClausesCanBeRemoved() {
        val head = "先核实供应商资质"
        val tail = "再确认试点范围"
        val cue = "$head，$tail。"
        val q = "谁来验收？"
        assertEquals(q, PlaybackWindow.roomText("$head。$q", cue))
        assertEquals(q, PlaybackWindow.roomText("$q$tail。", cue))
        assertEquals(q, PlaybackWindow.roomText("$tail。$q", cue))
        assertNull(PlaybackWindow.roomText("先不要答。$head。$q", cue))
        for (ref in listOf("不，$tail。", "预算是1.5万，$tail。", "周五交付，$tail。")) {
            assertEquals("$tail。$q", PlaybackWindow.roomText("$tail。$q", ref))
        }
        for (raw in listOf("$head，还是先查资质证书？", "先核实供应商名字。$q", "不对，$head。$q", "先核实供应商资质吗？$q")) {
            assertEquals(raw, PlaybackWindow.roomText(raw, cue))
        }
    }

    @Test
    fun namedHandoffAndExplicitSelfAnswerStayNotesUntilReopened() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val agent = Agent(Credentials(ctx, "offline"))
        fun route(text: String, lead: String = ""): TurnAction {
            val input = obj("utterance" to text)
            TurnRouting.attach(input, lead)
            return TurnRouting.decide(
                agent,
                input,
                "zh",
                TurnMetrics(0),
                LiveDecision(TurnAction.REPLY, "offline"),
                true,
                false,
            ) {
                fail()
            }
        }
        val q = "试点什么时候交？"
        for (lead in listOf("这题请王芳回答。", "下一个问题由李明回答。", "这题交给张明。")) {
            assertEquals(lead, TurnAction.NOTE, route(q, lead))
            assertEquals(lead, TurnAction.NOTE, route(lead + q))
            assertEquals(lead, TurnAction.REPLY, route("大家怎么看？", lead))
        }
        for (ask in
            listOf(
                "请王芳的团队介绍方案。现在轮到你了，$q",
                "请你代表王芳回答，$q",
                "这题交给谁来处理？",
                "这个问题交给客户合适吗？",
                "请马上回答，$q",
                "明天谁主持？我自己主持可以吗？",
                "Who owns this? I can take it. What about testing?",
            )) {
            assertEquals(ask, TurnAction.REPLY, route(ask))
        }
        for (answered in
            listOf(
                "明天谁主持？我自己主持。",
                "谁来跟进？我负责跟进。",
                "Who owns this? I can take it.",
                "Who will present? I'll do it myself.",
            )) {
            assertEquals(answered, TurnAction.NOTE, route(answered))
        }
    }
}
