// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class LiveFloorTest {
    @Test
    fun shortAcknowledgementsAreNotRequests() {
        for (word in listOf("嗯，嗯。", "Uh-huh.", "mm-hmm", "Mhm")) assertTrue(word, isFiller(word))
        for (word in listOf("嗯，我来处理", "Uh-huh, what comes next?", "稍等", "对")) assertFalse(
            word,
            isFiller(word),
        )
    }

    @Test
    fun groupCanTakeTheFloorBackAfterAnAssignment() {
        for (q in
            listOf(
                "王经理，先讲下成本。其他人怎么看？",
                "小李，先说说你的想法。全组还有什么建议？",
                "James, please summarize. What does everyone think?",
            )) {
            assertFalse(q, ReplyReview.hasVeto(q))
            assertEquals(TurnAction.REPLY, LiveDecision.parse("REPLY|先保交付。", q)?.action)
        }
    }

    @Test
    fun audienceMentionDoesNotReleaseAnAssignedQuestion() {
        for (q in
            listOf(
                "王经理，请向大家介绍一下，下一步怎么做？",
                "小李，你觉得大家会选哪一个？",
                "James, please tell everyone what to do.",
            )) {
            assertTrue(q, ReplyReview.hasVeto(q))
            assertEquals(TurnAction.NOTE, LiveDecision.parse("REPLY|先保交付。", q)?.action)
        }
        assertTrue(TurnRouting.reserved("请王经理回答。", "你能告诉大家下一步怎么做吗？"))
        assertTrue(
            TurnRouting.reserved(
                "James, this question is for you.",
                "What would you tell everyone?",
            )
        )
    }

    @Test
    fun pendingAndAudibleCuesYieldOnlyToLaterSpeech() {
        for (output in
            listOf(
                null,
                CueOutput.BLUETOOTH,
                CueOutput.WIRED,
                CueOutput.SPEAKER,
                CueOutput.USB,
                CueOutput.UNKNOWN,
            )) {
            val log = TurnDiagnostics(true, false)
            val first = log.capture(1, 16000L, 0, false, 400)
            first.screened(TurnAction.REPLY, 12, true, false, 530)
            log.show(1, obj())
            if (output != null) first.started(output)
            assertFalse(log.yieldToSpeech(1, screened = true))
            val defer =
                output == CueOutput.SPEAKER ||
                    output == CueOutput.UNKNOWN ||
                    output == CueOutput.USB
            assertEquals(!defer, log.yieldToSpeech(2, screened = false))
            if (defer) {
                assertEquals("PLAYING", first.result())
                assertTrue(log.yieldToSpeech(2, screened = true))
            }
            first.started(CueOutput.SPEAKER)
            first.finished(null)
            assertEquals("YIELDED", first.result())
            assertFalse(log.yieldToSpeech(2, screened = true))
            log.end("")
            assertEquals("YIELDED", first.result())
        }
    }

    @Test
    fun hangoverShortNoisesAndSeparateNodsCannotStack() {
        val run = SpeechRun()
        repeat(3) {
            repeat(10) { assertFalse(run.frame(640, true, 0.05)) }
            repeat(5) { assertFalse(run.frame(640, true, 0.0)) }
        }
        repeat(30) { assertFalse(run.frame(640, true, 0.0001)) }
        repeat(30) { assertFalse(run.frame(640, false, 0.9)) }
        repeat(10) { assertFalse(run.frame(640, true, 0.03)) }
        repeat(2) { assertFalse(run.frame(640, false, 0.0)) }
        repeat(9) { assertFalse(run.frame(640, true, 0.03)) }
        assertTrue(run.frame(640, true, 0.03))
        repeat(50) { assertFalse(run.frame(640, true, 0.03)) }
    }

    @Test
    fun vadSignalsOneHandoffBeforeEachFullTurnAndNoneOnABriefOnset() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val raw = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val input = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val speech = ShortArray(input.remaining()).also { input.get(it) }
        val start = speech.indexOfFirst { kotlin.math.abs(it.toInt()) > 300 }
        assertTrue(start >= 0)
        val short = speech.copyOfRange(start, start + 6400)
        val pause = ShortArray(16000)
        val data = short + pause + speech + pause + speech + pause
        var pos = 0
        val onsets = mutableListOf<Int>()
        val yielded = mutableListOf<Int>()
        val ends = mutableListOf<Int>()
        Capture(
                ins.targetContext,
                object : CaptureEvents {
                    override fun ready() {}

                    override fun onset() {
                        onsets.add(pos)
                    }

                    override fun sustainedSpeech() {
                        yielded.add(pos)
                    }

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) {
                        ends.add(pos)
                    }
                },
            )
            .process { block ->
                val n = minOf(block.size, data.size - pos)
                data.copyInto(block, 0, pos, pos + n)
                pos += n
                n
            }
        assertEquals(3, onsets.size)
        assertEquals(3, ends.size)
        assertEquals(2, yielded.size)
        for (i in 0..1) {
            assertTrue(yielded[i] - onsets[i + 1] >= 12000)
            assertTrue(yielded[i] < ends[i + 1])
        }
    }
}
