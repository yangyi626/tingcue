// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioRecord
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
}
