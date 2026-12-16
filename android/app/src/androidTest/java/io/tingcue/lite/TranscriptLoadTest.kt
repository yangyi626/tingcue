// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class TranscriptLoadTest {
    @Test
    fun aStuckOldestTurnIsVisibleWhileLaterTurnsReturnAndAudioIsCurrent() {
        var at = 0L
        val health = ListeningHealth()
        val load = TranscriptLoad { at }
        health.transcript = load
        val first = load.admitted(4)
        val second = load.admitted(4)
        health.opened(at)
        at = 5900L
        val third = load.admitted(4)
        second()
        second()
        health.read(640, 0, at)
        health.frame(640, 640, false)
        assertEquals("LISTENING", health.state(at))
        at = 6100L
        third()
        health.read(1280, 0, at)
        health.frame(1280, 640, true)
        assertEquals("BEHIND", health.state(at))
        first()
        assertEquals("SPEECH", health.state(at))
        assertEquals(3, health.metrics().getInt("maxPendingTurns"))
        assertEquals(6100L, health.metrics().getLong("longestTranscriptWaitMs"))
    }

    @Test
    fun aNewSessionSeesNeitherTheOldBacklogNorLateCompletions() {
        val pool = liveWorkers(2)
        try {
            val previous = requireNotNull(TranscriptLoad.open(pool))
            val oldTurns = List(6) { previous.admitted(16) }
            assertTrue(previous.behind(0))
            val current = requireNotNull(TranscriptLoad.open(pool))
            assertSame(current, TranscriptLoad.current(pool))
            assertFalse(current.behind(0))
            val last = current.admitted(16)
            oldTurns.forEach { it() }
            assertFalse(previous.behind(Long.MAX_VALUE))
            assertTrue(current.behind(Long.MAX_VALUE))
            last()
            assertFalse(current.behind(Long.MAX_VALUE))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun exceptionalPressureWaitsOnlyOnTheDecoderAndKeepsTheEntireMicPrefix() {
        for ((count, size) in listOf(64 to 2, 8 to (1024 * 1024))) {
            val load = TranscriptLoad()
            val releases = List(count) { load.admitted(size) }
            var retained = 0
            val frames = InputFrames({ _, n -> retained += n })
            val ready = CountDownLatch(1)
            val decoder = FutureTask {
                ready.countDown()
                load.awaitCapacity()
                generateSequence { frames.next { true } }.map { it.data[0].toInt() }.toList()
            }
            val worker = thread { decoder.run() }
            try {
                assertTrue(ready.await(2, TimeUnit.SECONDS))
                repeat(1000) { i -> frames.push(ShortArray(640) { i.toShort() }, 640, i * 40L) }
                assertEquals(640000, retained)
                assertThrows(TimeoutException::class.java) {
                    decoder.get(100, TimeUnit.MILLISECONDS)
                }
                releases.last()()
                assertEquals((0 until 1000).toList(), decoder.get(3, TimeUnit.SECONDS))
            } finally {
                releases.forEach { it() }
                worker.join(3000)
            }
        }
    }

    @Test
    fun aReopenRechecksPrivacyWithoutInventingSignalOrCountingOneGapTwice() {
        val health = ListeningHealth()
        var checks = 0
        health.opened(0L)
        health.read(640, 0, 0L)
        health.read(48640, 48000, 3000L) {
            checks++
            InputPolicy.ACTIVE
        }
        health.reopened()
        health.read(49280, 48640, 3040L) {
            checks++
            InputPolicy.SILENCED
        }
        health.read(49920, 49280, 3080L) {
            fail("one policy check per recorder")
            InputPolicy.UNKNOWN
        }
        assertEquals(2, checks)
        assertEquals("ZERO", health.state(3080L))
        assertEquals("SILENCED", health.metrics().getString("faintPolicy"))
        assertEquals(1, health.metrics().getInt("zeroRunsAtLeast3s"))
        assertEquals(1, health.metrics().getInt("readStalls"))
        assertEquals(3000L, health.metrics().getLong("longestReadWaitMs"))
        health.read(50560, 0, 3120L)
        health.read(98560, 48000, 6120L)
        assertEquals(2, health.metrics().getInt("zeroRunsAtLeast3s"))
        assertEquals(2, health.metrics().getInt("readStalls"))
    }

    @Test
    fun routeChangesHaveOneBoundedGracePeriodEvenWithRepeatedLossSignals() {
        var now = 0L
        val route = TranscriptRoute { now }
        assertFalse(route.holding())
        route.lost()
        now = 5999L
        route.lost()
        assertTrue(route.holding())
        now++
        assertFalse(route.holding())
        route.available()
        route.lost()
        assertTrue(route.holding())
        route.available()
        assertFalse(route.holding())
    }
}
