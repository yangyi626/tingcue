// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class DropoutTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    // Same interruption pattern as the synthetic microphone failure. The
    // previous trace contains levels and longest zero runs, not raw audio.
    private fun input(
        shift: Int = 0,
        level: Int = 5800,
        holes: Boolean = true,
        trailing: Boolean = true,
    ): ShortArray {
        val data = ShortArray(shift + 4500 * 16)
        for (i in 1040 * 16 until 4000 * 16) {
            val ms = i / 16
            if (trailing && ms >= 1560) break
            if (
                holes &&
                    (ms in 1416..1431 || ms in 1456..1463 || ms in 1480..1519 || ms in 1536..1551)
            )
                continue
            data[i + shift] = (level * kotlin.math.sin(i * 0.087)).toInt().toShort()
        }
        return data
    }

    private fun feed(
        pcm: ShortArray,
        muted: Boolean = false,
        playing: Boolean = false,
    ): List<Long> {
        val wd = InputWatchdog()
        val restarts = mutableListOf<Long>()
        for (i in pcm.indices step 640) {
            val part = pcm.copyOfRange(i, minOf(pcm.size, i + 640))
            val now = (i + part.size) / 16L
            if (wd.shouldRestart(part, part.size, now, playing) { muted }) restarts += now
        }
        return restarts
    }

    @Test
    fun repeatedDigitalBreaksReopenOnceWithoutWaitingTwoSeconds() {
        for (offset in listOf(0, 1, 109, 160, 320, 480, 639)) {
            val restarts = feed(input(offset))
            assertTrue(
                "shift=$offset restarts=$restarts",
                restarts.size == 1 && restarts.single() in 2120L..2260L,
            )
        }
    }

    @Test
    fun noFastReopenForOrdinaryPausesOrWhenInputIsRestricted() {
        val ordinary = feed(input(holes = false))
        assertTrue(ordinary.none { it < 3500L })
        assertTrue(feed(input(), muted = true).isEmpty())
        assertTrue(feed(input(), playing = true).isEmpty())
        assertTrue(feed(input(level = 250)).isEmpty())
        assertTrue(feed(input(trailing = false)).isEmpty())
    }

    private fun bytes(data: ShortArray): ByteArray {
        val raw = ByteBuffer.allocate(data.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        raw.asShortBuffer().put(data)
        return raw.array()
    }

    @Test
    fun ignoreIsolatedPauseFaintFloorClicksAndNormalSyntheticSpeech() {
        val plain = input(holes = false, trailing = false)
        val oneHole = plain.copyOf().apply { fill(0, 1420 * 16, 1460 * 16) }
        val twoPauses = oneHole.copyOf().apply { fill(0, 1950 * 16, 1990 * 16) }
        val clicks = ShortArray(32000) { if (it % 480 == 0) Short.MIN_VALUE else 0 }
        val fading = input(level = 500)
        val gated =
            plain.copyOf().apply {
                for (gap in listOf(1350, 1410)) {
                    fill(0, gap * 16, (gap + 20) * 16)
                    for (i in 0 until 128) {
                        this[gap * 16 - i - 1] = (this[gap * 16 - i - 1] * i / 128).toShort()
                        this[(gap + 20) * 16 + i] = (this[(gap + 20) * 16 + i] * i / 128).toShort()
                    }
                }
            }
        for ((i, signal) in listOf(plain, oneHole, twoPauses, clicks, fading, gated).withIndex()) {
            assertFalse("case $i", DigitalBreaks.damaged(bytes(signal)))
        }
        for (file in listOf("budget-half.pcm", "budget-question.pcm")) {
            val raw =
                InstrumentationRegistry.getInstrumentation().context.assets.open(file).use {
                    it.readBytes()
                }
            assertFalse(DigitalBreaks.damaged(raw))
        }
        assertTrue(DigitalBreaks.damaged(bytes(input(trailing = false))))
    }

    @Test
    fun brokenSpeechCannotAuthorizeAnAnswerOrBecomeMemory() {
        val name = "drop-" + UUID.randomUUID() + ".db"
        val store = Library(ctx, name)
        try {
            val session = store.start("测试", "zh")
            val sync = java.util.concurrent.Executor { it.run() }
            val transcript =
                CloudTranscript(store, session, sync, sync, sync, { _, _ -> error("no ASR") }, {})
            val log = TurnDiagnostics(true, true)
            val results = mutableListOf<TurnAction>()
            val clean = bytes(input(holes = false, trailing = false))
            val broken = bytes(input())
            val partial = broken.copyOfRange(840 * 32, 2040 * 32)
            assertFalse(abruptAudioTail(partial))
            assertTrue(DigitalBreaks.damaged(partial))
            val agent = (ctx.applicationContext as TingCue).agent
            val bank = VoiceContext()
            fun emit(text: String, pcm: ByteArray, start: Int, verdict: TurnAction) {
                val damaged =
                    DigitalBreaks.damaged(pcm) ||
                        log.crossesInputGap(start * 16L until start * 16L + pcm.size / 2)
                transcript.appendRoom(
                    text,
                    null,
                    null,
                    { candidate ->
                        val decision =
                            TurnRouting.decide(
                                agent,
                                obj("utterance" to candidate),
                                "zh",
                                TurnMetrics(0),
                                LiveDecision(
                                    verdict,
                                    if (verdict == TurnAction.REPLY) "建议直接提交。" else "",
                                ),
                                !damaged,
                                damaged,
                            ) {
                                error("unexpected review")
                            }
                        bank.observe(floatArrayOf(1f), decision)
                        decision
                    },
                    { fail() },
                    liveTurn = results.size + 1,
                ) { _, _, action ->
                    results.add(action)
                }
            }
            emit("预算改了。", partial, 840, TurnAction.NOTE)
            emit("保留什么功能？", broken, 1000, TurnAction.REPLY)
            log.restart(InputRecovery.DIGITAL_SILENCE, 2160 * 16L, 600 * 16L)
            emit("你建议先保留什么功能？", clean, 2160, TurnAction.REPLY)
            assertFalse(bank.hasReference())
            emit("请问哪天提交？", clean, 8100, TurnAction.REPLY)
            transcript.close()
            assertEquals(
                listOf(
                    TurnAction.PARTIAL,
                    TurnAction.PARTIAL,
                    TurnAction.PARTIAL,
                    TurnAction.REPLY,
                ),
                results,
            )
            assertEquals("请问哪天提交？", store.pending().single().text)
        } finally {
            store.close()
            ctx.deleteDatabase(name)
        }
    }
}
