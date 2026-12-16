// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioRecord
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class MicPumpTest {
    private var time = 0L
    private var done = false
    private val frames = mutableListOf<ShortArray>()
    private val times = mutableListOf<Long>()
    private val reasons = mutableListOf<InputRecovery>()
    private val cuts = mutableListOf<Int>()

    private fun pump(muted: Boolean = false, read: (ShortArray, Int) -> Int) {
        MicPump(
                { time },
                {
                    time += it
                    check(time < 15000)
                },
            )
            .run(
                { done },
                { data, offset -> if (done) 0 else read(data, offset) },
                { muted },
                { data, n, at ->
                    frames.add(data.copyOf(n))
                    times.add(at)
                    false
                },
                { cuts.add(frames.sumOf { it.size }) },
                { reasons.add(it) },
            )
    }

    @Test
    fun queuedOnsetIsReadBeforeAnyDestructiveRestart() {
        for (silent in listOf(false, true)) for (stopDuringCheck in listOf(false, true)) {
            val lead = ShortArray(240 * 16) { if (it % 2 == 0) 8 else -8 } + ShortArray(1440 * 16)
            val speech = ShortArray(1403) { if (silent) 0 else (500 + it).toShort() }
            val raw = lead + ShortArray(640) + speech + ShortArray(1488)
            val saved = mutableListOf<Short>()
            var at = 0
            var stop = false
            var wideReads = 0
            val cuts = mutableListOf<Int>()
            val health = ListeningHealth()
            val wd = InputWatchdog()
            val input = QueuedInput { out, offset ->
                val size =
                    if (out.size == MicPump.bufferSamples && wideReads++ == 0) 1923
                    else out.size - offset
                val n = minOf(raw.size - at, size)
                raw.copyInto(out, offset, at, at + n)
                at += n
                if (at == raw.size || (stopDuringCheck && wideReads == 1)) stop = true
                n
            }
            MicPump({ at / 16L }, { error("unexpected idle read") })
                .run(
                    stopped = { stop },
                    read = input::read,
                    restricted = { false },
                    emit = { data, n, now ->
                        saved.addAll(data.take(n))
                        wd.shouldRestart(
                            data,
                            n,
                            now,
                            buffered = {
                                stop ||
                                    input.checkQueue(wd.total - wd.silentSamples, health::buffered)
                            },
                        ) {
                            false
                        }
                    },
                    cut = { cuts.add(saved.size) },
                    reopen = { assertEquals(InputRecovery.DIGITAL_SILENCE, it) },
                )
            assertArrayEquals(raw, saved.toShortArray())
            assertEquals(1923, health.metrics().getInt("beforeRestartSamples"))
            if (silent && !stopDuringCheck) assertEquals(listOf(lead.size + 2560), cuts)
            else assertTrue(cuts.toString(), cuts.isEmpty())
        }
    }

    @Test
    fun aFailedQueueReadPreservesTheDriverError() {
        var calls = 0
        val source = QueuedInput { _, _ -> if (calls++ == 0) AudioRecord.ERROR_DEAD_OBJECT else 0 }
        assertTrue(source.checkQueue(0L) { fail() })
        assertEquals(AudioRecord.ERROR_DEAD_OBJECT, source.read(ShortArray(640), 0))
        assertEquals(1, calls)
        assertFalse(source.checkQueue(0L) { fail() })
        assertEquals(0, source.read(ShortArray(640), 0))
        assertEquals(2, calls)
    }

    @Test
    fun normalPollingAndShortFinalFrameRetainEverySample() {
        val pcm = ShortArray(2609) { it.toShort() }
        var i = 0
        var polls = 0
        pump { data, offset ->
            if (polls++ % 3 == 0) 0
            else {
                val n = minOf(pcm.size - i, 87, data.size - offset)
                pcm.copyInto(data, offset, i, i + n)
                i += n
                done = i == pcm.size
                n
            }
        }
        assertEquals(listOf(640, 640, 640, 640, 49), frames.map { it.size })
        assertArrayEquals(pcm, frames.fold(ShortArray(0)) { a, b -> a + b })
        assertTrue(cuts.isEmpty())
        assertTrue(reasons.isEmpty())
    }

    @Test
    fun stoppingBetweenPollsTakesTheWholeAvailableTailInOneSnapshot() {
        val original = ShortArray(5231) { (it + 1).toShort() }
        val received = mutableListOf<ShortArray>()
        val readTimes = mutableListOf<Long>()
        var stop = false
        var snapshotReads = 0
        var offset = 0
        MicPump(
                { time },
                {
                    time += 320
                    stop = true
                },
            )
            .run(
                stopped = { stop },
                read = { block, start ->
                    if (stop) check(++snapshotReads == 1)
                    val available = if (stop) original.size else 111
                    val count = minOf(block.size - start, available - offset)
                    original.copyInto(block, start, offset, offset + count)
                    offset += count
                    count
                },
                restricted = { false },
                emit = { data, n, at ->
                    readTimes.add(at)
                    received.add(data.copyOf(n))
                    false
                },
                cut = { error("Unexpected cut") },
                reopen = { error("Unexpected reopen") },
            )
        assertEquals(1, snapshotReads)
        assertEquals(listOf(320L), readTimes.distinct())
        assertEquals(original.size, received.sumOf { it.size })
        assertEquals(111, received.last().size)
        assertTrue(received.dropLast(1).all { it.size == 640 })
        assertArrayEquals(original, received.fold(ShortArray(0)) { a, b -> a + b })
    }

    @Test
    fun stopDuringAReadOrTheLastEmitDoesNotSkipTheSnapshot() {
        for (first in listOf(0, 37, 640)) {
            val original = ShortArray(7501) { (it + 1).toShort() }
            var stop = false
            var calls = 0
            val saved = mutableListOf<ShortArray>()
            MicPump({ time }, { error("must not wait") })
                .run(
                    stopped = { stop },
                    read = { block, start ->
                        when (++calls) {
                            1 -> {
                                original.copyInto(block, start, 0, first)
                                stop = first < 640
                                first
                            }
                            2 -> {
                                original.copyInto(block, start, first)
                                original.size - first
                            }
                            else -> error("multiple reads after stop")
                        }
                    },
                    restricted = { false },
                    emit = { data, n, _ ->
                        saved.add(data.copyOf(n))
                        stop = true
                        true
                    },
                    cut = { error("must not reopen") },
                    reopen = { error("must not reopen") },
                )
            assertEquals(2, calls)
            assertArrayEquals(original, saved.fold(ShortArray(0)) { a, b -> a + b })
        }
    }

    @Test
    fun aGatedMicStillHasRealFrames() {
        var n = 0
        pump { _, _ ->
            time += 40
            done = ++n == 150
            640
        }
        assertEquals(150, frames.size)
        assertTrue(reasons.isEmpty())
        assertTrue(cuts.isEmpty())
    }

    @Test
    fun stallFlushesOnlyReceivedAudioAndResumesAfterReopen() {
        var first = true
        pump { data, _ ->
            when {
                first -> {
                    first = false
                    data.fill(91)
                    time = 40
                    123
                }
                reasons.isEmpty() -> 0
                else -> {
                    data.fill(44)
                    done = true
                    640
                }
            }
        }
        assertEquals(listOf(123), cuts)
        assertEquals(listOf(InputRecovery.NO_FRAMES), reasons)
        assertEquals(40L, times.first())
        assertTrue(time in 2540L..2560L)
        assertArrayEquals(ShortArray(123) { 91 }, frames[0])
        assertArrayEquals(ShortArray(640) { 44 }, frames[1])
    }

    @Test
    fun persistentFailureEndsInsteadOfLooping() {
        val error = runCatching { pump { _, _ -> 0 } }.exceptionOrNull()
        assertEquals("micStalled", error?.message)
        assertEquals(listOf(InputRecovery.NO_FRAMES), reasons)
        assertTrue(frames.isEmpty())
        assertTrue(time in 5000L..5040L)
    }

    @Test
    fun privacyMuteDoesNotCauseAutomaticReopen() {
        val error = runCatching { pump(true) { _, _ -> 0 } }.exceptionOrNull()
        assertEquals("micStalled", error?.message)
        assertTrue(reasons.isEmpty())
    }

    @Test
    fun hardwareFailureRequiresSustainedDataToRearm() {
        var emitted = 0
        var burst = false
        val error =
            runCatching {
                    pump { _, _ ->
                        when {
                            reasons.isEmpty() -> AudioRecord.ERROR_DEAD_OBJECT
                            emitted++ < 25 -> 640
                            reasons.size == 1 -> AudioRecord.ERROR
                            !burst -> {
                                burst = true
                                640
                            }
                            else -> AudioRecord.ERROR
                        }
                    }
                }
                .exceptionOrNull()
        assertNotNull(error)
        assertEquals(listOf(InputRecovery.DEAD_OBJECT, InputRecovery.READ_ERROR), reasons)
        assertEquals(26, frames.size)
    }

    @Test
    fun cutDuringSpeechResetsVadAndDoesNotSpliceTwoQuestions() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val bytes = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val pcm = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        val first = pcm.copyOf(31234)
        val next = ShortArray(recordingRate) + pcm + ShortArray(recordingRate)
        var saved = 0
        val input = InputFrames({ _, n -> saved += n })
        fun enqueue(data: ShortArray) {
            for (i in data.indices step 640) {
                val part = data.copyOfRange(i, minOf(i + 640, data.size))
                input.push(part, part.size, saved / 16L)
            }
        }
        enqueue(first)
        input.cut()
        enqueue(next)
        val fragments = mutableListOf<LongRange>()
        val turns = mutableListOf<LongRange>()
        val events =
            object : CaptureEvents {
                override fun ready() {}

                override fun onset() {}

                override fun fragment(end: Long, pcm: ByteArray, range: LongRange) {
                    fragments.add(range)
                }

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    turns.add(range)
                }
            }
        Capture(ins.targetContext, events).decodeFrames { input.next { true } }
        assertEquals(first.size + next.size, saved)
        assertEquals(1, fragments.size)
        assertTrue(fragments.single().last < first.size)
        assertEquals(1, turns.size)
        assertTrue(turns.single().first > first.size)
        assertTrue(turns.single().count() > 3 * recordingRate)
    }
}
