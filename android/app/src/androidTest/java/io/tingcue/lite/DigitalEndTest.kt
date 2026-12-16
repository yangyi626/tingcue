// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class DigitalEndTest {
    private val ins = InstrumentationRegistry.getInstrumentation()

    // Replay using the real VAD and 40 ms reads. Use input sample times, not
    // emulator CPU speed, and compare the normalized request byte-for-byte.
    @Test
    fun replayAgainstLastNonzeroSample() {
        for (name in listOf("budget-half", "budget-question")) {
            val pcm = ins.context.assets.open("$name.pcm").use { it.readBytes() }
            val words = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val speech = ShortArray(words.remaining()) { words.get() }
            for (shift in 0..7) {
                val input = ShortArray(16000 + shift * 80) + speech + ShortArray(16000)
                val last = input.indexOfLast { it.toInt() != 0 } + 1
                var cursor = 0
                var submitted = 0
                var sent: ByteArray? = null
                val early =
                    EarlyTranscript(Executor { it.run() }) { audio, _ ->
                        assertNull(sent)
                        sent = audio
                        submitted = cursor
                        "local"
                    }
                var turns = 0
                val capture =
                    Capture(
                        ins.targetContext,
                        object : CaptureEvents {
                            override fun ready() {}

                            override fun onset() {}

                            override fun final(
                                end: Long,
                                continued: Boolean,
                                pcm: ByteArray,
                                range: LongRange,
                            ) {
                                turns++
                                val ticket = checkNotNull(early.take(continued))
                                assertFalse(ticket.token.cancelled)
                                assertArrayEquals(asrInput(pcm), sent)
                                assertArrayEquals(
                                    asrInput(
                                        ByteBuffer.allocate(input.size * 2)
                                            .order(ByteOrder.LITTLE_ENDIAN)
                                            .apply { asShortBuffer().put(input) }
                                            .array()
                                    ),
                                    sent,
                                )
                                assertTrue(submitted >= last)
                                assertTrue(cursor / 16 - end >= 400)
                                val report =
                                    "$name $shift last=${last/16} vad=$end request=${submitted/16} confirm=${cursor/16}"
                                ins.sendStatus(
                                    2,
                                    Bundle().apply { putString("stream", "\n$report\n") },
                                )
                            }
                        },
                    )
                capture.earlyTranscript = early
                capture.decodeFrames {
                    if (cursor + 640 > input.size) null
                    else {
                        val start = cursor
                        cursor += 640
                        Frame(input.copyOfRange(start, cursor), 640, cursor / 16L, start.toLong())
                    }
                }
                assertEquals(1, turns)
            }
        }
    }

    private val zero = ShortArray(640)
    private val inline = Executor { it.run() }

    // The second clause follows a 270 ms pause in the synthetic fixture.
    // Keep all samples after the midpoint of that pause, including its soft ending.
    @Test
    fun briefSpeechAtEightFrameOffsets() {
        val bytes = ins.context.assets.open("budget-half.pcm").use { it.readBytes() }
        val words = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        words.position(16 * 1230)
        val clause = ShortArray(words.remaining()) { words.get() }
        for (shift in 0..7) {
            val input = ShortArray(16000 + shift * 80) + clause + ShortArray(16000)
            var cursor = 0
            var submitted = 0
            var sent: ByteArray? = null
            val early =
                EarlyTranscript(inline) { pcm, _ ->
                    assertNull(sent)
                    sent = pcm
                    submitted = cursor
                    "local"
                }
            var turns = 0
            val capture =
                Capture(
                    ins.targetContext,
                    object : CaptureEvents {
                        override fun ready() {}

                        override fun onset() {}

                        override fun final(
                            end: Long,
                            continued: Boolean,
                            pcm: ByteArray,
                            range: LongRange,
                        ) {
                            turns++
                            val ticket = requireNotNull(early.take(continued))
                            assertTrue(ticket.shortDigital)
                            assertFalse(ticket.token.cancelled)
                            assertArrayEquals(asrInput(pcm), sent)
                            val entire =
                                ByteBuffer.allocate(input.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                            entire.asShortBuffer().put(input)
                            assertArrayEquals(asrInput(entire.array()), sent)
                            val confirmed = cursor / 16L
                            assertTrue(confirmed - end >= 400)
                            val report =
                                "offset=${shift*5} vad=$end request=${submitted/16} confirm=$confirmed"
                            ins.sendStatus(2, Bundle().apply { putString("stream", "\n$report\n") })
                        }
                    },
                )
            capture.earlyTranscript = early
            capture.decodeFrames {
                if (cursor + 640 > input.size) null
                else {
                    val start = cursor
                    cursor += 640
                    Frame(input.copyOfRange(start, cursor), 640, cursor / 16L, start.toLong())
                }
            }
            assertEquals(1, turns)
        }
    }

    private fun hold(early: EarlyTranscript, span: Int = 48000, block: ShortArray = zero) {
        for (i in 1..3) {
            early.frame(
                0,
                span + 640 * i,
                true,
                settled = i >= 3,
                zeroTail = i * 640,
                previousZeros = (i - 1) * 640,
                raw = if (i == 3) block else zero,
            ) {
                assertEquals(3, i)
                ByteArray(span * 2) { 12 } + ByteArray(3840)
            }
        }
    }

    @Test
    fun strictEligibilityAndSignedUploadOffsets() {
        for ((span, raw) in
            listOf(
                31999 to zero,
                320000 to zero,
                48000 to ShortArray(500),
                48000 to zero.copyOf().apply { this[639] = 1 },
            )) {
            val early = EarlyTranscript(inline) { _, _ -> error("ineligible") }
            hold(early, span, raw)
            assertNull(early.take(false))
        }
        val early = EarlyTranscript(inline) { _, _ -> "local" }
        hold(early, 32000)
        early.frame(0, 34560, true, true, 2560, 1920, zero) { error("duplicate") }
        early.frame(640, 35200, true, true, 3200, 2560, zero) { error("duplicate") }
        val ticket = checkNotNull(early.take(false))
        assertTrue(ticket.beforeVadRelease)
        assertFalse(ticket.token.cancelled)
        assertEquals("local", ticket.result())
        val end = ticket.queued + 100
        ticket.started = end - 80
        val metrics = TurnMetrics(end)
        metrics.asr(0, ticket)
        metrics.mark(TurnStep.ASR_DONE, end + 600)
        val times = metrics.appendTo(obj("timings" to obj())).getJSONObject("timings")
        assertEquals(-80, times.getLong("earlyAsrMs"))
        assertEquals(-100, times.getLong("asrQueuedMs"))
        assertEquals(680, times.getLong("asrDoneMs") - times.getLong("asrStartMs"))
    }

    @Test
    fun noPulseAllowanceWhileWaitingForVadAndBackOffAfterCut() {
        for (mode in listOf("one", "voice", "tone", "cut")) {
            var calls = 0
            val early =
                EarlyTranscript(inline) { _, _ ->
                    calls++
                    "obsolete"
                }
            hold(early)
            if (mode != "cut") {
                val block = zero.copyOf().apply { this[0] = if (mode == "one") 1 else 400 }
                early.frame(
                    if (mode == "voice") 0 else 640,
                    50560,
                    mode == "tone",
                    settled = mode == "tone",
                    zeroTail = 0,
                    previousZeros = 1920,
                    raw = block,
                ) {
                    error("duplicate")
                }
            }
            val ticket = checkNotNull(early.take(mode == "cut"))
            assertTrue(ticket.token.cancelled)
            assertEquals(
                when (mode) {
                    "voice" -> EarlyTranscript.Discard.SPEECH
                    "cut" -> EarlyTranscript.Discard.CUT
                    else -> EarlyTranscript.Discard.SIGNAL_CHANGE
                },
                ticket.reason,
            )
            repeat(3) {
                hold(early)
                assertNull(early.take(false))
            }
            assertEquals(1, calls)
        }
    }

    @Test
    fun softCorrectionIsRetainedAfterSpeculationAndReplacesEarlierWords() {
        val ctx = ins.targetContext
        val name = "qa-hold-" + java.util.UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val session = db.start("QA", "zh")
            val prefix = ByteArray(96000) { 12 } + ByteArray(3840)
            val correction = ByteArray(4800) { if (it % 2 == 0) 1 else 0 }
            val full = prefix + correction
            val sent = mutableListOf<ByteArray>()
            val service: (ByteArray, Generation) -> String = { audio, _ ->
                sent.add(audio)
                if (audio.contentEquals(full)) "周五不交，改到周一。" else "周五交。"
            }
            val transcript = CloudTranscript(db, session, inline, inline, inline, service, {})
            val early = EarlyTranscript(inline, service)
            hold(early)
            assertEquals(1, sent.size)
            early.frame(640, 50560, false, previousZeros = 1920, raw = ShortArray(640) { 1 }) {
                error("duplicate")
            }
            val ticket = checkNotNull(early.take(false))
            val screened = mutableListOf<String>()
            transcript.appendRoom(
                "",
                full,
                null,
                {
                    screened.add(it)
                    TurnAction.NOTE
                },
                { fail() },
                early = ticket,
                liveTurn = 1,
            ) { text, _, _ ->
                assertEquals("周五不交，改到周一。", text)
            }
            transcript.close()
            assertEquals(2, sent.size)
            assertArrayEquals(full, sent.last())
            assertEquals(listOf("周五不交，改到周一。"), screened)
            assertEquals(screened.single(), db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
