package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class ListeningTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val question by lazy {
        val bytes = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        ShortArray(samples.remaining()) { samples.get() }
    }

    private var onsets = 0

    private fun replay(input: ShortArray): List<String> {
        val ended = mutableListOf<String>()
        var at = 0
        val events =
            object : CaptureEvents {
                override fun ready() {}

                override fun onset() {
                    onsets++
                }

                override fun partial(text: String) {}

                override fun candidate(text: String) {}

                override fun resume() {}

                override fun final(
                    text: String,
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray?,
                    range: LongRange,
                ) {
                    assertNull(pcm)
                    android.util.Log.i(
                        "ListeningTest",
                        "end at ${at/16} ms continued=$continued text=$text",
                    )
                    // End-of-input flush cannot deliver a live suggestion.
                    if (!continued && at < input.size) ended.add(text)
                }
            }
        val model = Capture.recognizer(ctx)
        try {
            Capture(ctx, events).process(model) { block ->
                val n = minOf(block.size, input.size - at)
                input.copyInto(block, 0, at, at + n)
                at += n
                n
            }
        } finally {
            model.release()
        }
        return ended
    }

    @Test
    fun separateTwoQuestionsOverContinuousHum() {
        val input =
            ShortArray(24 * recordingRate) {
                (390 * sin(2 * Math.PI * 180 * it / recordingRate)).toInt().toShort()
            }
        for (s in listOf(3, 14)) question.forEachIndexed { i, v ->
            val j = s * recordingRate + i
            input[j] = (input[j] + v.toInt()).coerceIn(-32768, 32767).toShort()
        }
        val turns = replay(input)
        assertEquals(turns.toString(), 2, turns.size)
        assertTrue(turns.toString(), turns.all { "保留" in it && "功能" in it })
    }

    @Test
    fun fourMinuteSessionResumesAfterLongQuietInterval() {
        val input = ShortArray(240 * recordingRate)
        for (s in listOf(2, 30, 79, 225)) question.copyInto(input, s * recordingRate)
        val turns = replay(input)
        assertEquals(turns.toString(), 4, turns.size)
        assertTrue(turns.toString(), turns.all { "预算" in it && "功能" in it })
    }

    @Test
    fun steadyHumWithoutSpeechProducesNoTurn() {
        val input =
            ShortArray(9 * recordingRate) {
                (390 * sin(2 * Math.PI * 180 * it / recordingRate)).toInt().toShort()
            }
        assertTrue(replay(input).isEmpty())
        assertEquals(0, onsets)
    }

    @Test
    fun reportMutedInputAndBacklogSeparately() {
        val h = ListeningHealth()
        assertEquals("STARTING", h.state(0))
        h.read(48000, 48000, 3000)
        assertEquals("ZERO", h.state(3000))
        assertEquals("NO_FRAMES", h.state(5600))
        h.read(96000, 0, 6000)
        assertEquals("BEHIND", h.state(6000))
        h.frame(96000, 640, true)
        assertEquals("SPEECH", h.state(6000))
        h.read(128000, 0, 8000)
        h.frame(128000, 640, false)
        assertEquals("LISTENING", h.state(8000))
        val log = TurnDiagnostics(false, false)
        log.health = h
        val info = log.report().getJSONObject("listening")
        assertEquals(3000, info.getInt("longestZeroMs"))
        assertEquals(6000, info.getInt("lastSpeechMs"))
        assertEquals(40, info.getInt("speechMs"))
    }

    @Test
    fun quietFadeBeforeFlatlineRestartsOnceUnlessMuted() {
        for (muted in listOf(false, true)) {
            val wd = InputWatchdog()
            val restarts =
                (1..1200).filter { i ->
                    val data =
                        ShortArray(640) {
                            when {
                                i <= 28 -> 1100
                                i <= 30 -> 12
                                else -> 0
                            }
                        }
                    wd.shouldRestart(data, 640, 40L * i) { muted }
                }
            assertEquals(if (muted) emptyList<Int>() else listOf(230), restarts)
        }
    }

    @Test
    fun reviewCannotPromoteBackgroundOrForceRepliesOnError() {
        val q = "预算减少一半拟建议先保留什么功能"
        val note = TurnAction.NOTE
        for (action in
            listOf(TurnAction.DROP, TurnAction.BACKGROUND, TurnAction.REPLY)) assertEquals(
            action,
            ReplyReview.decide(q, action) { error("unnecessary call") },
        )
        for (text in
            listOf(
                "我觉得先交初稿",
                "王经理请你说说怎么办",
                "如何取舍？我认为先做小范围试点",
                "哪个方案最好我选第一个",
                "小李，你建议先保留什么功能",
                "预算不足，你觉得",
                "大家怎么看先别回答",
                "should we",
            )) assertEquals(
            note,
            ReplyReview.decide(text, note) { throw AssertionError("unnecessary call") },
        )
        assertEquals(note, ReplyReview.decide(q, note) { throw java.io.InterruptedIOException() })
        assertEquals(note, ReplyReview.decide(q, note) { note })
        assertEquals(TurnAction.REPLY, ReplyReview.decide(q, note) { TurnAction.REPLY })
        assertTrue(ReplyReview.retryAfterWait(q, false))
        assertTrue(ReplyReview.retryAfterWait("我觉得先做小范围试点，你们觉得呢", false))
        assertFalse(ReplyReview.retryAfterWait(q, true))
        assertFalse(ReplyReview.retryAfterWait("让我先说完", false))
    }

    @Test
    fun onlineSpeakingOpportunities() {
        val file = java.io.File(ctx.cacheDir, "qa-uncertain-key")
        org.junit.Assume.assumeTrue("Optional synthetic online cases", file.isFile)
        val keys = Credentials(ctx, "qa-listen")
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            val cases =
                listOf(
                    "预算减少一半拟建议先保留什么功能" to true,
                    "预算减少一半李建议先保留什么功能" to true,
                    "你觉得我们应该先解决哪个问题为什么" to true,
                    "大家怎么看，哪个风险最值得先解决" to true,
                    "小王，请你说说预算减少一半先保留什么功能" to false,
                    "应该先保留什么功能我觉得先保留支付就够了" to false,
                    "他说他不知道怎么做，我觉得可以先试试" to false,
                    "这次会议决定预算初稿周五提交" to false,
                    "欢迎来到直播间点关注领优惠券" to false,
                    "你觉得" to false,
                    "这个问题怎么解决，先别回答" to false,
                    "这个方案最大的风险是什么" to true,
                    "如果只能选一个我们先做哪项" to true,
                    "王经理请你谈谈应该怎么做" to false,
                    "我问他下一步应该怎么做他说他要先征求财务意见" to false,
                    "你要喝什么奶茶我下楼帮你买" to false,
                )
            val errors = mutableListOf<Int>()
            cases.forEachIndexed { i, (q, expected) ->
                val input = obj("topic" to "试点预算", "previous" to "", "utterance" to q)
                val first = TurnAction.valueOf(agent.generate("relevance", input, "zh"))
                val actual =
                    ReplyReview.decide(q, first) {
                        TurnAction.valueOf(agent.generate("review", input, "zh"))
                    }
                android.util.Log.i("ReviewTest", "case=$i $first -> $actual")
                if ((actual == TurnAction.REPLY) != expected) errors.add(i)
            }
            assertTrue("Misclassified synthetic cases: $errors", errors.isEmpty())
        } finally {
            file.delete()
            keys.save("")
        }
    }
}
