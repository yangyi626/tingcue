// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class RecordingSilenceTest {
    @Test
    fun separateDigitalRunsSurviveTheSameFaintIntervalAndTailClipping() {
        val health = ListeningHealth()
        var total = 0L
        fun read(ms: Int, zero: Boolean = false, faint: Boolean = false) {
            total += ms * 16L
            health.read(total, if (zero) ms * 16L else 0, total / 16, faint || zero)
        }
        read(200)
        read(2999, true)
        read(100)
        read(3000, true)
        read(400, faint = true)
        read(6100, true)
        val first = QuietSpan(3299 * 16L, 6299 * 16L, true)
        val last = QuietSpan(6699 * 16L, total, true)
        assertEquals(listOf(first), health.bookmarks(total - 3101 * 16))
        assertEquals(listOf(first, last.copy(end = total - 16)), health.bookmarks(total - 16))
        assertEquals(listOf(first, last), health.bookmarks(total))
    }

    @Test
    fun bothHistoricalSilentIntervalsAreMarkedOnTheOriginalClock() {
        val health = ListeningHealth()
        val gaps =
            listOf(
                QuietSpan(937640 * 16L, 945680 * 16L, true),
                QuietSpan(1497840 * 16L, 1503840 * 16L, true),
            )
        var run = 0L
        for (ms in 0L until 1801500L step 40) {
            val start = ms * 16
            val count = minOf(640L, 1801500 * 16L - start)
            run = if (gaps.any { start >= it.sample && start < it.end }) run + count else 0L
            health.read(start + count, run, ms + count / 16)
        }
        assertEquals(gaps, health.bookmarks(1801500 * 16L))
    }
}
