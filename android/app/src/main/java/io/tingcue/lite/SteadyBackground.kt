// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Recognize stationary hum or near-zero quantization noise before speech. Never denoise or alter
 * captured samples. A changed frame cancels speculative ASR even when VAD misses it. Ordinary
 * variable noise keeps the full endpoint wait.
 */
internal class SteadyBackground {
    private var level = 0.0
    private var slope = 0.0
    private var learnedResidual = 0.0
    private var learned = 0
    private var matching = 0
    private var stale = 0
    private var pureTone = 0
    val cleanTone
        get() = pureTone >= 2560

    fun reset() {
        stale = 0
        learned = 0
        pureTone = 0
        matching = 0
    }

    // A sinusoid satisfies x[t-d]+x[t+d] = 2*cos(w*d)*x[t].
    // Fit that coefficient outside the glitch. A second quiet sound can
    // change the residual even when peak, power and slope all still match.
    private fun residualPower(block: ShortArray, n: Int, first: Int, last: Int): Double {
        val lag = 14
        var xx = 0.0
        var xy = 0.0
        var yy = 0.0
        var count = 0
        for (i in lag until (n - lag)) {
            if (first >= 0 && i + lag >= first - 2 && i - lag <= last) continue
            val x = block[i].toDouble()
            val y = (block[i - lag] + block[i + lag]).toDouble()
            xx += x * x
            xy += x * y
            yy += y * y
            count++
        }
        return if (xx > 0 && count > 0) (yy - xy * xy / xx) / count else Double.POSITIVE_INFINITY
    }

    fun frame(block: ShortArray, n: Int, inTurn: Boolean, voiced: Boolean, rms: Double): Boolean {
        // VAD can hold the voiced state for several frames after the last
        // sample of speech. Accumulate matching frames but never signal a
        // pause until VAD also agrees. Do not learn on a voice onset.
        if (!inTurn) pureTone = 0
        if (voiced && !inTurn) {
            matching = 0
            return false
        }
        val power = rms * 32768
        fun reject(): Boolean {
            // The first speech frames precede VAD onset. Keep an established
            // floor through the same 320 ms pre-roll used by the decoder.
            if (!inTurn) {
                stale += n
                if (learned < 6400 || stale > 5120) learned = 0
            }
            matching = 0
            pureTone = 0
            return false
        }
        // Some devices deliver small non-zero values even in digital silence.
        // Use the same pre-speech learning and cancellation as for a hum. A low
        // level alone never authorizes a shortened upload.
        val floor = power in 0.5..4.0
        if (n != 640 || (!floor && power !in 30.0..620.0)) return reject()
        var peak = maxOf(abs(block[0].toInt()), abs(block[1].toInt()))
        var delta = 0L
        var first = -1
        var last = -1
        var changes = 0
        var previous = block[1].toInt() - block[0].toInt()
        for (i in 2 until n) {
            val sample = block[i].toInt()
            peak = maxOf(peak, abs(sample))
            val difference = sample - block[i - 1].toInt()
            if (abs(difference - previous) > 24) {
                // Tolerate at most one localized discontinuity (<=1.5 ms)
                // in an already learned tone. Never learn from the artifact.
                if (!inTurn || floor || learned < 6400 || ++changes > 4) return reject()
                if (first < 0) first = i
                if (i - first >= 24) return reject()
                last = i
            } else delta += difference.toLong() * difference
            previous = difference
        }
        val rate = sqrt(delta.toDouble() / (n - 2)) / power
        var residual = 0.0
        var pure = false
        if (floor) {
            if (peak > 8 || rate !in 0.8..1.9) return reject()
        } else {
            if (rate !in 0.014..0.115 || peak / power !in 1.31..1.54) return reject()
            residual = residualPower(block, n, first, last)
            val tolerance = maxOf(4.0, power * 0.025)
            if (residual > tolerance * tolerance) return reject()
            // A weak extra voice can fit the absolute tolerance of a loud hum.
            // Bound the change from the pre-speech fit too. The fit already
            // excludes a localized click. Never adapt this baseline in a turn.
            if (inTurn && residual > maxOf(4.0, learnedResidual * 4)) return reject()
            // Only a clean sinusoid within one PCM unit RMS counts during
            // VAD hangover. The ordinary tolerance can hide a very soft tail.
            pure = first < 0 && residual <= 1.0
        }
        val same = abs(power - level) < level * 0.06 && abs(rate - slope) < slope * 0.09
        if (!inTurn) {
            if (!same && learned >= 6400) return reject()
            stale = 0
            if (!same || learned == 0) {
                level = power
                slope = rate
                learned = 0
            }
            learnedResidual += (residual - learnedResidual) * n / (learned + n)
            learned = (learned + n).coerceAtMost(recordingRate)
            matching = 0
            return false
        }
        if (!same || learned < 6400) return reject()
        matching = if (voiced) 0 else matching + n
        pureTone = if (pure) pureTone + n else 0
        return !voiced && (matching >= 2560 || cleanTone)
    }
}
