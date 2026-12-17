// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

class StartupRelapseTest {
    // Reproduce the timing of the early outage, without assuming that the original
    // 40 ms level log proves the shape of a particular sample. The signal is synthetic.
    private class Trial {
        val input = InputWatchdog()
        val cuts = mutableListOf<Long>()
        var muted = false
        var playing = false
        var queued = false

        fun feed(ms: Int, amplitude: Int = 0) {
            require(ms % 40 == 0)
            val data = ShortArray(640) { (if (it % 64 < 32) amplitude else -amplitude).toShort() }
            val original = data.copyOf()
            repeat(ms / 40) {
                val now = input.total / 16 + 40
                if (input.shouldRestart(data, 640, now, playing, { queued }) { muted }) cuts += now
                assertArrayEquals(original, data)
            }
        }

        fun startup() {
            feed(400, 8)
            feed(1440)
            assertEquals(listOf(1840L), cuts)
        }

        fun relapse(hole: Int = 40, restored: Int = 40, amplitude: Int = 4200) {
            feed(1800, amplitude)
            feed(hole)
            feed(restored, amplitude)
        }
    }

    @Test
    fun brokenStartupRecoveryUsesOneExtraAttemptAtSixSeconds() {
        val t = Trial()
        t.startup()
        t.relapse()
        t.feed(5960)
        assertEquals(listOf(1840L), t.cuts)
        t.feed(40)
        assertEquals(listOf(1840L, 9720L), t.cuts)
        t.feed(200, 2400)
        t.feed(3200)
        t.relapse()
        t.feed(8000)
        assertEquals(listOf(1840L, 9720L), t.cuts)
    }

    @Test
    fun stalledInputGetsNoMoreAttemptsUntilNewSignal() {
        val t = Trial()
        t.startup()
        t.relapse()
        t.feed(70000)
        assertEquals(listOf(1840L, 9720L), t.cuts)
    }

    @Test
    fun ordinaryGatesAndQuietAudioDoNotBypassCooldown() {
        for (scenario in
            listOf(
                "single",
                "wide",
                "late",
                "quiet",
                "faint",
                "returned",
                "mute",
                "queue",
                "play",
            )) {
            val t = Trial()
            t.startup()
            when (scenario) {
                "single" -> t.feed(1880, 4200)
                "wide" -> t.relapse(hole = 160)
                "late" -> t.relapse(restored = 160)
                "faint" -> {
                    t.feed(1600, 8)
                    t.feed(200, 4200)
                    t.feed(40)
                    t.feed(40, 4200)
                }
                "quiet" -> t.relapse(amplitude = 850)
                "returned" -> {
                    t.relapse()
                    t.feed(5000)
                    t.feed(160, 4000)
                }
                else -> t.relapse()
            }
            t.muted = scenario == "mute"
            t.queued = scenario == "queue"
            t.playing = scenario == "play"
            t.feed(10000)
            assertEquals(scenario, listOf(1840L), t.cuts)
        }
    }

    @Test
    fun queuedSpeechSurvivesAndPermissionIsRecheckedWithoutSpinning() {
        val q = Trial()
        q.startup()
        q.relapse()
        q.queued = true
        q.feed(6000)
        q.queued = false
        q.feed(400, 3000)
        q.feed(6120)
        assertEquals(listOf(1840L), q.cuts)
        val m = Trial()
        m.startup()
        m.relapse()
        m.muted = true
        m.feed(6000)
        m.muted = false
        m.feed(960)
        assertEquals(listOf(1840L), m.cuts)
        m.feed(40)
        assertEquals(listOf(1840L, 10720L), m.cuts)
    }
}
