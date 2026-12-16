// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class ContinuousSpeechTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val voice by lazy {
        val bytes = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val source = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val speech = ShortArray(source.remaining()) { source.get() }
        speech.copyOfRange(
            speech.indexOfFirst { abs(it.toInt()) > 300 },
            speech.indexOfLast { abs(it.toInt()) > 300 } + 1,
        )
    }

    private data class Clip(
        val start: Int,
        val stop: Int,
        val continued: Boolean,
        val raw: ShortArray,
    )

    private fun replay(input: ShortArray): List<Clip> {
        val clips = mutableListOf<Clip>()
        val events =
            object : CaptureEvents {
                override fun ready() {}

                override fun onset() {}

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    val raw = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    clips.add(
                        Clip(
                            range.first.toInt(),
                            range.last.toInt() + 1,
                            continued,
                            ShortArray(raw.remaining()) { raw.get() },
                        )
                    )
                }
            }
        var i = 0
        Capture(ins.targetContext, events).process { block ->
            val n = minOf(block.size, input.size - i)
            input.copyInto(block, 0, i, i + n)
            i += n
            n
        }
        return clips
    }

    @Test
    fun continuousSpeechAcrossThreeForcedBoundariesKeepsEachSampleOnce() {
        val input = ShortArray(recordingRate * 63 + 123) { voice[it % voice.size] }
        val clips = replay(input)
        assertEquals(clips.map { it.start to it.stop }.toString(), 4, clips.size)
        var cursor = 0
        for ((n, clip) in clips.withIndex()) {
            assertEquals(cursor, clip.start)
            assertEquals(n < clips.lastIndex, clip.continued)
            assertEquals(clip.start + clip.raw.size, clip.stop)
            assertArrayEquals(input.copyOfRange(clip.start, clip.stop), clip.raw)
            cursor = clip.stop
        }
        assertEquals(input.size, cursor)
    }

    @Test
    fun stopOnTheCutOrJustIntoDigitalSilenceDoesNotUploadAnEmptyContinuation() {
        val prefix = ShortArray(recordingRate * 22) { voice[it % voice.size] }
        val boundary = replay(prefix).first().stop
        assertTrue(boundary >= 20 * recordingRate)
        for (count in listOf(0, 123, 640, 8000)) {
            val input = prefix.copyOf(boundary) + ShortArray(count)
            val clips = replay(input)
            assertEquals("silence=$count clips=${clips.map { it.raw.size }}", 1, clips.size)
            val last = clips.single()
            assertFalse("no continuing speaker after stop", last.continued)
            assertArrayEquals(prefix.copyOf(boundary), last.raw.copyOf(boundary))
        }
    }

    @Test
    fun aQuietEndingBelowVadStillHasAnAccurateDatabaseRange() {
        val input = voice + ShortArray(2 * recordingRate)
        val lastFrame = replay(input).single()
        // The last 40 ms before the endpoint are still uploaded. The database interval
        // used for replay and evidence must include those samples, even below VAD.
        val mark = lastFrame.start + lastFrame.raw.size - 137
        input[mark] = 7
        val final = replay(input).single()
        assertEquals(7, final.raw[mark - final.start].toInt())
        assertTrue("last sample=$mark, stop=${final.stop}", final.stop > mark)
    }
}
