// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioRecord
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class CaptureDrainTest {
    @Test
    fun decoderGetsEveryFrameAndTheCutEvenWhenTheReaderRunsAhead() {
        val saved = mutableListOf<Short>()
        val frames = InputFrames({ data, n -> saved.addAll(data.take(n)) }, capacity = 2)
        for (i in 1..50) {
            if (i == 21) frames.cut()
            frames.push(shortArrayOf(i.toShort(), -1), 1, i * 40L)
        }
        assertEquals((1..50).map(Int::toShort), saved)
        val all = generateSequence { frames.next { true } }.toList()
        assertEquals(51, all.size)
        assertEquals(0, all[20].size)
        assertEquals(20L, all[20].offset)
        val data = all.filter { it.size > 0 }
        assertEquals(saved, data.map { it.data[0] })
        assertEquals((0L..49L).toList(), data.map { it.offset })
        assertEquals((1L..50L).map { it * 40 }, data.map { it.at })
    }

    @Test
    fun stopSnapshotDriverFailureCannotEraseTheLastShortRead() {
        for (throws in listOf(false, true)) {
            var stop = false
            val saved = mutableListOf<Short>()
            val outcome = runCatching {
                MicPump()
                    .run(
                        stopped = { stop },
                        read = { data, _ ->
                            if (!stop) {
                                stop = true
                                data.fill(42)
                                123
                            } else if (throws) throw IllegalStateException("recorder stopped")
                            else AudioRecord.ERROR_DEAD_OBJECT
                        },
                        restricted = { false },
                        emit = { data, n, _ ->
                            saved.addAll(data.take(n))
                            false
                        },
                        cut = { fail() },
                        reopen = { fail() },
                    )
            }
            assertArrayEquals("throw=$throws", ShortArray(123) { 42 }, saved.toShortArray())
            outcome.getOrThrow()
        }
    }

    @Test
    fun terminalOverloadIsExplicitAndTheAcceptedPrefixStillDrains() {
        val saved = mutableListOf<Short>()
        val frames = InputFrames({ data, _ -> saved.add(data[0]) }, capacity = 2, maxFrames = 3)
        val error =
            assertThrows(IllegalStateException::class.java) {
                for (i in 1..10) frames.push(shortArrayOf(i.toShort()), 1, i.toLong())
            }
        assertEquals("recordingFailed", error.message)
        val drained = generateSequence { frames.next { true } }.toList()
        assertEquals(listOf<Short>(1, 2, 3, 4), saved)
        assertEquals(saved, drained.map { it.data[0] })
        assertEquals((0L..3L).toList(), drained.map { it.offset })
    }

    @Test
    fun aStopKeepsTheZeroProbeAndTheNewHardwareBufferInOrder() {
        for (fault in listOf(false, true)) {
            val prefix = ShortArray(MicPump.bufferSamples - 23) { 37 }
            val tail = ShortArray(MicPump.bufferSamples) { (it + 1).toShort() }
            val expected = if (fault) prefix else prefix + tail
            var reads = 0
            val input = QueuedInput { dest, at ->
                val part = if (reads++ == 0) prefix else tail
                if (reads == 2 && fault) throw IllegalStateException()
                part.copyInto(dest, at)
                part.size
            }
            assertTrue(input.checkQueue(0L) {})
            val saved = ShortArray(expected.size)
            var copied = 0
            MicPump(stagedSamples = input::stagedSamples)
                .run(
                    stopped = { true },
                    read = input::read,
                    restricted = { false },
                    emit = { data, size, _ ->
                        data.copyInto(saved, copied, 0, size)
                        copied += size
                        false
                    },
                    cut = { fail() },
                    reopen = { fail() },
                )
            assertEquals(2, reads)
            assertEquals(expected.size, copied)
            assertArrayEquals(expected, saved)
        }
    }

    @Test
    fun brokenDriverExceptionsUseTheSameBoundedRecoveryAsReadErrors() {
        val probe = QueuedInput { _, _ -> throw IllegalStateException() }
        assertTrue(probe.checkQueue(0) { fail() })
        assertEquals(AudioRecord.ERROR, probe.read(ShortArray(640), 0))
        var first = true
        val cuts = mutableListOf<Int>()
        var samples = 0
        val reopened = mutableListOf<InputRecovery>()
        assertThrows(IllegalStateException::class.java) {
            MicPump()
                .run(
                    stopped = { false },
                    read = { _, _ ->
                        if (!first) throw IllegalStateException()
                        first = false
                        133
                    },
                    restricted = { false },
                    emit = { _, n, _ ->
                        samples += n
                        false
                    },
                    cut = { cuts.add(samples) },
                    reopen = { reopened.add(it) },
                )
        }
        assertEquals(133, samples)
        assertEquals(listOf(133, 133), cuts)
        assertEquals(listOf(InputRecovery.READ_ERROR), reopened)
    }

    @Test
    fun revokedPermissionDuringAProbePreservesTheTriggeringReadButNeverReopens() {
        var sourceReads = 0
        val input = QueuedInput { _, _ ->
            if (sourceReads++ == 0) 640 else throw SecurityException()
        }
        var saved = 0
        var cuts = 0
        assertThrows(SecurityException::class.java) {
            MicPump()
                .run(
                    stopped = { false },
                    read = input::read,
                    restricted = { true },
                    emit = { _, n, _ ->
                        val buffered = input.checkQueue(0) { fail() }
                        saved += n
                        !buffered
                    },
                    cut = { cuts++ },
                    reopen = { fail() },
                )
        }
        assertEquals(640, saved)
        assertEquals(1, cuts)
        assertEquals(2, sourceReads)
    }

    @Test
    fun stopKeepsAnAlreadyStagedPrefixAfterPermissionRevocation() {
        var reads = 0
        val input = QueuedInput { data, at ->
            if (reads++ > 0) throw SecurityException()
            data.fill(7, at, at + 517)
            517
        }
        assertTrue(input.checkQueue(0) {})
        val kept = mutableListOf<Short>()
        MicPump(stagedSamples = input::stagedSamples)
            .run(
                stopped = { true },
                read = input::read,
                restricted = { true },
                emit = { data, n, _ ->
                    kept.addAll(data.take(n))
                    false
                },
                cut = { fail() },
                reopen = { fail() },
            )
        assertArrayEquals(ShortArray(517) { 7 }, kept.toShortArray())
        assertEquals(2, reads)
    }

    @Test
    fun interruptDuringAnEmptyPollFlushesAShortReadExactlyOnce() {
        val saved = mutableListOf<Int>()
        var reads = 0
        assertThrows(InterruptedException::class.java) {
            MicPump(sleep = { throw InterruptedException() })
                .run(
                    stopped = { false },
                    read = { _, _ -> if (reads++ == 0) 113 else 0 },
                    restricted = { false },
                    emit = { _, n, _ ->
                        saved.add(n)
                        false
                    },
                    cut = { saved.add(0) },
                    reopen = { fail() },
                )
        }
        assertEquals(listOf(113, 0), saved)
    }

    @Test
    fun fullMeetingBacklogFitsWithoutDiscardingSpeechOnAStandardHeap() {
        val blocks = 30 * 60 * 25
        org.junit.Assume.assumeTrue(Runtime.getRuntime().maxMemory() >= 192L * 1024 * 1024)
        var retained = 0L
        val frames = InputFrames({ _, count -> retained += count })
        repeat(blocks) { i ->
            val pcm = ShortArray(640)
            pcm[0] = i.toShort()
            pcm[639] = (i + 1).toShort()
            frames.push(pcm, pcm.size, i * 40L)
        }
        assertEquals(1800L * recordingRate, retained)
        repeat(blocks) { i ->
            val frame = requireNotNull(frames.next { true })
            assertEquals(i * 640L, frame.offset)
            assertEquals(i.toShort(), frame.data.first())
            assertEquals((i + 1).toShort(), frame.data.last())
        }
        assertNull(frames.next { true })
    }

    @Test
    fun interruptedSessionStillWaitsForTheLastHardwareReadInBothModes() {
        for (local in listOf(false, true)) {
            val stopped = CountDownLatch(1)
            val release = CountDownLatch(1)
            val frames = InputFrames(null)
            var written = 0
            val task = FutureTask {
                check(stopped.await(3, TimeUnit.SECONDS))
                check(release.await(3, TimeUnit.SECONDS))
                written = 123
                if (!local) frames.push(ShortArray(written) { 73 }, written, 40L)
            }
            val mic = thread { task.run() }
            val session = FutureTask {
                val drain = CaptureReader(task, stopped::countDown)
                Thread.currentThread().interrupt()
                if (!local) {
                    val last = requireNotNull(drain.next(frames))
                    assertEquals(123, last.size)
                    assertEquals(73, last.data.last().toInt())
                    assertNull(drain.next(frames))
                }
                assertThrows(InterruptedException::class.java) { drain.join() }
                assertTrue(Thread.interrupted())
                written
            }
            val controller = thread { session.run() }
            try {
                assertTrue(stopped.await(3, TimeUnit.SECONDS))
                assertFalse(session.isDone)
                release.countDown()
                assertEquals(123, session.get(3, TimeUnit.SECONDS))
            } finally {
                release.countDown()
                mic.join(3000)
                controller.join(3000)
            }
        }
    }

    @Test
    fun highLevelNoiseAfterAReopenCannotConfirmSpeechOrCauseAnotherRestart() {
        val input = InputWatchdog()
        val health = ListeningHealth()
        health.opened(0)
        val returns = mutableListOf<Long>()
        val signal = ReopenSignal { _, wait -> returns.add(wait) }
        signal.opened(0)
        fun emit(block: ShortArray) {
            val at = (input.total + block.size) / 16
            val original = block.copyOf()
            assertFalse(input.shouldRestart(block, block.size, at) { false })
            assertArrayEquals(original, block)
            health.read(input.total, input.silentSamples, at, input.nearSilent, input.overloaded)
            signal.read(input.total, block.size, input.nearSilent || input.overloaded, at)
        }
        repeat(50) { emit(ShortArray(640) { if (it % 2 == 0) 26800 else -26800 }) }
        assertTrue(returns.isEmpty())
        assertEquals(2000L, health.metrics().getLong("overloadedMs"))
        assertTrue(health.metrics().isNull("firstLevelMs"))
        // Equally loud low-frequency audio is not sufficient evidence of corruption.
        repeat(3) { emit(ShortArray(640) { if (it % 64 < 32) 26800 else -26800 }) }
        assertEquals(listOf(2120L), returns)
        assertEquals(2040L, health.metrics().getLong("firstLevelMs"))
        assertEquals(2000L, health.metrics().getLong("overloadedMs"))
    }

    @Test
    fun afterAnAbruptMidMeetingLossOnlyAnImmediateFailedReopenGetsOneExtraProbe() {
        for (mode in listOf("burst", "muted", "normal", "continuous", "late", "buffered")) {
            val watchdog = InputWatchdog()
            val loud = ShortArray(640) { 2400 }
            val quiet = ShortArray(640)
            var frame = 0L
            val restarts = mutableListOf<Long>()
            fun feed(samples: ShortArray, n: Int) {
                repeat(n) {
                    frame++
                    if (
                        watchdog.shouldRestart(
                            samples,
                            640,
                            frame * 40,
                            buffered = { mode == "buffered" && frame >= 280 },
                            muted = { mode == "muted" && frame > 200 },
                        )
                    )
                        restarts.add(frame)
                }
            }
            feed(loud, 50)
            feed(quiet, 150) // A hard six-second loss with the input route still open.
            if (mode == "late") feed(quiet, 150)
            if (mode != "continuous") feed(loud, if (mode == "normal") 25 else 5)
            feed(quiet, 75)
            if (mode == "burst") feed(loud, 5)
            feed(quiet, 200)
            assertEquals(mode, if (mode == "burst") listOf(200L, 280L) else listOf(200L), restarts)
        }
    }
}
