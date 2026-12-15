// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Accelerated PCM replay, separate from the real-time AudioRecord and earbud trials. */
class LongRecordingTest {
    @Test
    fun thirtyMinutesWithSpeechAcrossFiveMinuteBoundaries() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val bytes = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val source = ShortArray(buf.remaining()) { buf.get() }
        val question = source.copyOf(source.indexOfLast { kotlin.math.abs(it.toInt()) > 100 } + 1)
        val starts = listOf(recordingRate) + (1..6).map { (300 * it - 2) * recordingRate }
        val limit = starts.last() + question.size
        val dir = File(ctx.cacheDir, "long-" + UUID.randomUUID())
        val parts = mutableListOf<AudioPart>()
        val backpressure = Semaphore(2)
        var status = ""
        var saved = 0L
        val writer =
            RecordingWriter(
                dir,
                {
                    parts.add(it)
                    backpressure.release()
                },
                { s, n ->
                    status = s
                    saved = n
                },
            )
        var cursor = 0
        var turns = 0
        var onsets = 0
        val events =
            object : CaptureEvents {
                override fun ready() {}

                override fun onset() {
                    onsets++
                }

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    assertFalse(continued)
                    val raw = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val offset = starts[turns] - range.first.toInt()
                    assertTrue("Start of question was lost", offset >= 0)
                    assertTrue(
                        "Tail missing at turn $turns",
                        offset + question.size <= raw.remaining(),
                    )
                    raw.position(offset)
                    assertArrayEquals(question, ShortArray(question.size) { raw.get() })
                    turns++
                }
            }
        try {
            try {
                Capture(ctx, events).process { block ->
                    if (cursor >= limit) return@process 0
                    // An accelerated producer must not outrun the AAC codec by minutes.
                    if (cursor % segmentSamples == 0)
                        assertTrue(backpressure.tryAcquire(30, TimeUnit.SECONDS))
                    val n = minOf(block.size, limit - cursor)
                    block.fill(0)
                    for (start in starts) {
                        val lo = maxOf(start, cursor)
                        val hi = minOf(start + question.size, cursor + n)
                        if (hi > lo) question.copyInto(block, lo - cursor, lo - start, hi - start)
                    }
                    assertTrue(writer.offer(block, n))
                    cursor += n
                    n
                }
            } finally {
                writer.finish()
            }
            assertEquals("ready", status)
            assertEquals(limit.toLong(), saved)
            assertEquals(61, parts.size)
            assertEquals(starts.size, turns)
            assertEquals(turns, onsets)
            val decoder = AudioContinuityTest()
            for ((i, part) in parts.withIndex()) {
                assertEquals(i.toLong() * segmentSamples, part.start)
                assertEquals(minOf(segmentSamples, limit - i * segmentSamples), part.count)
            }
            for (start in starts) {
                val first = start / segmentSamples
                val last = (start + question.size - 1) / segmentSamples
                val voiced = (first..last).sumOf { decoder.decodedVoicedMs(parts[it].file) }
                assertTrue("Incomplete AAC at $start: $voiced ms", voiced >= 3200)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
