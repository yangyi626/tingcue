// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Detect a cluster of abrupt digital holes in strong signal. An isolated pause, a noise gate after
 * one word or a quiet room is not enough. All positions are sample positions, independent of
 * recorder block size and VAD alignment.
 */
internal class DigitalBreaks {
    private val edge = IntArray(4 * 16)
    private var power = 0L
    private var loudSamples = 0
    private var position = 0L
    private var zeros = 0
    private var hardEdge = false
    private var shortEnd = -10000L
    private var confirmedEnd = -10000L
    private var clusterEnd = -10000L

    // True only for the current zero run, never for the next speaker's pause.
    var flatline = false
        private set

    // A *single* verified hole followed closely by another hard cut is weaker
    // evidence than a cluster. Never use this alone to reject speech or shorten
    // the ordinary six-second gate.
    var interruptedTail = false
        private set

    var damaged = false
        private set

    fun read(data: ShortArray, n: Int) {
        for (i in 0 until n) sample(data[i].toInt())
    }

    private fun strongEdge(leading: Boolean): Boolean {
        if (power < 1100L * 1100 * edge.size || loudSamples < 16) return false
        // Reject a loud syllable fading into a noise gate. Compare the
        // millisecond touching the gap with all four milliseconds.
        val start = position.toInt() - if (leading) edge.size else 16
        var atGap = 0L
        for (i in 0 until 16) atGap += edge[(start + i) and (edge.size - 1)]
        return atGap * 24 >= power
    }

    private fun sample(value: Int) {
        if (value == 0) {
            if (zeros++ == 0) hardEdge = strongEdge(false)
            // A gap needs strong audio on BOTH sides. A following flatline
            // needs two such gaps nearby and its own strong falling edge.
            if (zeros == 120 * 16 && hardEdge) {
                val cut = position + 1 - zeros
                interruptedTail = cut - confirmedEnd in 0L..120L * 16
                flatline = cut - clusterEnd in 0L..120L * 16
            }
        } else {
            if (zeros >= 8 * 16) {
                if (hardEdge && zeros <= 80 * 16) shortEnd = position else shortEnd = -10000L
            }
            zeros = 0
            flatline = false
            interruptedTail = false
        }
        val slot = position.toInt() and (edge.size - 1)
        val square = value * value
        // A single full-scale click can exceed the RMS threshold.
        if (edge[slot] >= 700 * 700) loudSamples--
        if (square >= 700 * 700) loudSamples++
        power += square.toLong() - edge[slot]
        edge[slot] = square
        position++
        if (position - shortEnd == edge.size.toLong() && strongEdge(true)) {
            if (shortEnd - confirmedEnd <= 140 * 16) {
                damaged = true
                clusterEnd = shortEnd
            }
            confirmedEnd = shortEnd
        }
    }

    companion object {
        // Run on the decoder, before padding and before a possible reopen.
        // Only a few numbers survive a call. Nothing is retained between turns.
        fun damaged(pcm: ByteArray): Boolean {
            if (pcm.size % 2 != 0) return false
            val raw = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val detector = DigitalBreaks()
            while (raw.hasRemaining()) {
                detector.sample(raw.get().toInt())
                if (detector.damaged) return true
            }
            return false
        }
    }
}
