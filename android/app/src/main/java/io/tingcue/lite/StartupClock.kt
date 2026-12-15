// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioRecord
import android.media.AudioTimestamp

/**
 * A gated microphone and a broken HAL can both deliver zeros. Check the capture clock before a
 * restart for diagnostics only. Even a plausible clock cannot establish that audio is intact.
 */
internal class StartupClock(private val sample: () -> Stamp?) {
    data class Stamp(val position: Long, val nanos: Long)

    companion object {
        fun from(recorder: AudioRecord): StartupClock {
            val time = AudioTimestamp()
            return StartupClock {
                if (
                    recorder.getTimestamp(time, AudioTimestamp.TIMEBASE_MONOTONIC) ==
                        AudioRecord.SUCCESS
                )
                    Stamp(time.framePosition, time.nanoTime)
                else null
            }
        }
    }

    private var previous: Stamp? = null
    private var previousAt = 0L
    private var disabled = false

    // Diagnostics may outlive this recorder. Share only the coarse result.
    class Evidence {
        @Volatile var status: String? = null
    }

    val evidence = Evidence()

    fun stop() {
        disabled = true
    }

    private fun read(): Stamp? =
        try {
            sample()?.takeIf { it.position >= 0 && it.nanos > 0 }
        } catch (_: RuntimeException) {
            null
        }

    fun observe(total: Long, quiet: Boolean) {
        if (!quiet) stop()
        if (
            disabled ||
                previous != null ||
                total < 320L * 16 ||
                total >= 1120L * 16 ||
                total - previousAt < 240L * 16
        )
            return
        previousAt = total
        previous = read()
    }

    fun check(total: Long) {
        if (disabled) return
        stop()
        val before = previous
        val after = read()
        val elapsedMs = (total - previousAt) / 16
        val next =
            when {
                before == null || after == null -> "UNAVAILABLE"
                after.position <= before.position || after.nanos <= before.nanos -> "STALLED"
                else -> {
                    val audioMs = (after.position - before.position) / 16
                    val clockMs = (after.nanos - before.nanos) / 1_000_000
                    val tolerance = maxOf(100L, elapsedMs / 4)
                    if (
                        kotlin.math.abs(clockMs - elapsedMs) <= tolerance &&
                            kotlin.math.abs(audioMs - elapsedMs) <= tolerance &&
                            kotlin.math.abs(audioMs - clockMs) <= 100L
                    )
                        "MOVING"
                    else "INCONSISTENT"
                }
            }
        evidence.status = next
    }
}
