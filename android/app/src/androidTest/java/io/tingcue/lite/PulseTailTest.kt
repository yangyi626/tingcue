// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class PulseTailTest {
    private val zero = ShortArray(640)

    private fun pulse(count: Int, peak: Int = 2) =
        ShortArray(640) {
            if (it >= 320 && it < 320 + count) (if (it % 2 == 0) peak else -peak).toShort() else 0
        }

    private fun probe(
        vararg frames: ShortArray,
        prefix: Int = 640,
        stop: Boolean = false,
        resume: Boolean = false,
        hum: Boolean = false,
    ): EarlyTranscript.Ticket {
        var requests = 0
        val early =
            EarlyTranscript(Executor { it.run() }) { _, _ ->
                requests++
                "ok"
            }
        var quiet = 1920
        var zeros = prefix
        early.frame(quiet, 48000 + quiet, true, zeroTail = zeros) { byteArrayOf(1, 0) }
        for (raw in frames) {
            quiet += raw.size
            val previous = zeros
            zeros = if (raw.all { it.toInt() == 0 }) zeros + raw.size else 0
            early.frame(
                quiet,
                48000 + quiet,
                zeros > 0,
                zeroTail = zeros,
                previousZeros = previous,
                raw = raw,
            ) {
                error("duplicate")
            }
        }
        if (resume) early.frame(0, 56000, false) { error("resumed") }
        if (hum) early.frame(quiet + 640, 52000, true, zeroTail = 0) { error("hum") }
        assertEquals(1, requests)
        return requireNotNull(early.take(stop))
    }

    @Test
    fun replaySparseCountsFromThreeFailedTentativeUploads() {
        // Preserve measured per-frame counts and peak amplitudes, not the original waveform.
        for ((count, ticket) in
            listOf(
                14 to probe(zero, zero, zero, zero, pulse(14), zero),
                25 to probe(pulse(14), zero, pulse(11), zero, zero, zero, zero),
                18 to probe(zero, zero, zero, pulse(7), pulse(11), zero, zero),
                32 to probe(pulse(16), pulse(16), zero),
            )) {
            assertFalse(ticket.token.cancelled)
            assertEquals(count, ticket.sparseSamples)
            assertEquals("ok", ticket.result())
        }
    }

    @Test
    fun keepRealSpeechAndRequireDigitalSilenceOnBothSides() {
        for (ticket in
            listOf(
                probe(pulse(14), zero, prefix = 639),
                probe(pulse(14)),
                probe(pulse(14), ShortArray(639)),
                probe(pulse(14), hum = true),
                probe(pulse(14), pulse(1, 3), zero),
                probe(pulse(14), pulse(4), pulse(1), zero),
                probe(pulse(14), zero, pulse(11), zero, pulse(1), zero),
                probe(pulse(17), zero),
                probe(pulse(14), ShortArray(640) { 1 }, zero),
                probe(pulse(14), zero, pulse(17, 1), zero),
            )) {
            assertEquals(EarlyTranscript.Discard.SIGNAL_CHANGE, ticket.reason)
            assertTrue(ticket.token.cancelled)
        }
        assertEquals(EarlyTranscript.Discard.SPEECH, probe(pulse(14), resume = true).reason)
        assertEquals(EarlyTranscript.Discard.CUT, probe(pulse(14), stop = true).reason)
    }

    @Test
    fun reuseOnlyAfterConfirmationAndResubmitTheCompleteCorrection() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "qa-pulses-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("QA", "zh")
            val inline = Executor { it.run() }
            val submitted = mutableListOf<ByteArray>()
            val prefix = ByteArray(96000) { 8 }
            val correction = ByteArray(16000) { if (it % 2 == 0) 1 else 0 }
            val full = prefix + ByteArray(6400) + correction
            val provider: (ByteArray, Generation) -> String = { pcm, _ ->
                submitted.add(pcm)
                if (pcm.size > prefix.size) "改到周三，不是周五。" else "改到周五。"
            }
            val tr = CloudTranscript(db, id, inline, inline, inline, provider, {})
            val early = EarlyTranscript(inline, provider)
            val seen = mutableListOf<String>()
            for (turn in 1..2) {
                early.frame(1920, 49920, true, zeroTail = 640) { prefix }
                early.frame(2560, 50560, false, previousZeros = 640, raw = pulse(14)) {
                    error("extra")
                }
                early.frame(3200, 51200, true, zeroTail = 640, raw = zero) { error("extra") }
                if (turn == 2)
                    early.frame(
                        3840,
                        51840,
                        false,
                        previousZeros = 640,
                        raw = ShortArray(640) { 1 },
                    ) {
                        error("extra")
                    }
                val ticket = requireNotNull(early.take(false))
                val metrics = TurnMetrics(0)
                tr.appendRoom(
                    "",
                    if (turn == 1) prefix else full,
                    null,
                    { TurnAction.NOTE },
                    { fail() },
                    early = ticket,
                    metrics = metrics,
                    liveTurn = turn,
                ) { text, _, _ ->
                    seen.add(text)
                }
                val row = metrics.appendTo(obj("timings" to obj()))
                assertEquals(turn, row.getJSONObject("requests").getInt("asr"))
                assertEquals(turn - 1, row.optInt("discardedAsr"))
            }
            tr.close()
            assertEquals(3, submitted.size)
            assertArrayEquals(full, submitted.last())
            assertEquals(listOf("改到周五。", "改到周三，不是周五。"), seen)
            assertEquals(seen.joinToString("\n"), db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
