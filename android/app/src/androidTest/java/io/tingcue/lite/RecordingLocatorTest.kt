// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class RecordingLocatorTest {
    private val id = UUID.randomUUID().toString()
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, id)
    private val ref = EvidenceRef("root", "doc", 1, 0, turn = MemoryVersion("turn", 1))

    @Test
    fun persistedTurnAcrossAacBoundaryHasTwoAudibleHalves() {
        val parts = mutableListOf<AudioPart>()
        val writer = RecordingWriter(dir, { parts.add(it) }, { _, _ -> })
        val mid = segmentSamples.toLong()
        val signal =
            ShortArray(segmentSamples + 8000) {
                if (it in mid - 4000 until mid + 4000)
                    (12000 * sin(it * Math.PI / 16)).toInt().toShort()
                else 0
            }
        try {
            try {
                check(writer.offer(signal, signal.size))
            } finally {
                writer.finish()
            }
            val range = AudioRange(id, mid - 4000, mid + 4000)
            var binding = RecordingBinding(ref, range, parts)
            var deleted = false
            val locator = RecordingLocator({ binding }, { deleted })
            assertEquals(range, locator.locate(ref))
            assertEquals(2, parts.size)
            for (part in parts) {
                val output = ByteArrayOutputStream()
                AudioContinuityTest().decodedVoicedMs(part.file, output)
                val pcm =
                    ByteBuffer.wrap(output.toByteArray())
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                // Allow codec priming at each boundary. The inner 80 ms must contain the tone.
                val start = (maxOf(part.start, range.startSample) - part.start).toInt() + 2200
                assertTrue((start until start + 1280).count { abs(pcm[it].toInt()) > 3000 } > 850)
            }
            assertNull(locator.locate(ref.copy(rootId = "other")))
            assertNull(locator.locate(ref.copy(docId = "other")))
            assertNull(locator.locate(ref.copy(sourceVersion = 2)))
            assertNull(locator.locate(ref.copy(turn = MemoryVersion("turn", 2))))
            binding = binding.copy(evidence = ref.copy(audio = range.copy(recordingId = "other")))
            assertNull(locator.locate(binding.evidence))
            binding = binding.copy(evidence = ref, cuts = listOf(mid))
            assertNull(locator.locate(ref))
            binding = binding.copy(cuts = listOf(range.startSample, range.endSample))
            assertEquals(range, locator.locate(ref))
            binding = binding.copy(quiet = listOf(QuietSpan(mid - 1, mid, true)))
            assertNull(locator.locate(ref))
            binding =
                binding.copy(
                    quiet = emptyList(),
                    position = range.copy(endSample = signal.size + 1L),
                )
            assertNull(locator.locate(ref))
            binding = binding.copy(position = range)
            deleted = true
            assertNull(locator.locate(ref))
            deleted = false
            assertTrue(parts.last().file.delete())
            assertNull(locator.locate(ref))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingSourceAndReplayHaveNoInventedTranscript() {
        try {
            check(dir.mkdirs())
            val index = BeanIndex(dir)
            index.offer(BeanSpan(0, 0, 0, 320, false))
            index.offer(BeanSpan(640, 320, null, 320, true))
            index.offer(BeanSpan(960, 640, 320, 320, false))
            index.checkpoint(960)
            val parts = listOf(RecordingWriter.publish(dir, 0, ShortArray(960) { 1500 }, 960))
            fun at(clock: RecordingClock, start: Long, end: Long): AudioRange? {
                val binding = RecordingBinding(ref, AudioRange(id, start, end), parts, clock)
                return RecordingLocator({ binding }, { false }).locate(ref)
            }
            assertNull(at(RecordingClock.BEAN_SOURCE, 319, 641))
            assertNull(at(RecordingClock.BEAN_SOURCE, 320, 640))
            assertNull(at(RecordingClock.BEAN_LIVE, 319, 321))
            assertNull(at(RecordingClock.BEAN_FILE, 319, 321))
            assertEquals(AudioRange(id, 320, 640), at(RecordingClock.BEAN_SOURCE, 640, 960))
            assertEquals(AudioRange(id, 640, 960), at(RecordingClock.BEAN_LIVE, 320, 640))
            assertEquals(AudioRange(id, 320, 960), at(RecordingClock.BEAN_FILE, 320, 960))
            assertNull(at(RecordingClock.BEAN_LIVE, 640, Long.MAX_VALUE))
            assertTrue(File(dir, "bean-v1.idx").delete())
            assertNull(at(RecordingClock.BEAN_FILE, 0, 320))
        } finally {
            dir.deleteRecursively()
        }
    }
}
