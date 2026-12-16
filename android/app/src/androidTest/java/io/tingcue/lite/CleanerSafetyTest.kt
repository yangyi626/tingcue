// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class CleanerSafetyTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val speech by lazy {
        ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
    }

    @Test
    fun keepCleanSpeechAndStillSuppressStationaryNoise() {
        fun samples(pcm: ByteArray) =
            ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val clean = ByteArray(300 * 32) + speech
        val reference = samples(clean)
        val noisy = clean.copyOf()
        val added = samples(noisy)
        val random = Random(3711)
        for (i in 0 until reference.limit()) {
            val value = reference[i] + (random.nextGaussian() * 1200).roundToInt()
            added.put(i, value.coerceIn(-32768, 32767).toShort())
        }
        fun errorEnergy(pcm: ByteArray): Double {
            val output = samples(pcm)
            return (0 until reference.limit()).sumOf {
                val delta = (reference[it] - output[it]).toDouble()
                delta * delta
            }
        }
        SpeechCleaner(ins.targetContext.assets).use { cleaner ->
            fun render(input: ByteArray): ByteArray {
                cleaner.begin()
                for (i in input.indices step 1280) {
                    cleaner.feed(input.copyOfRange(i, minOf(i + 1280, input.size)))
                }
                return requireNotNull(cleaner.finish(input).audio)
            }
            val quiet = errorEnergy(render(clean))
            val signal = errorEnergy(ByteArray(clean.size))
            assertTrue("clean error power: ${quiet/signal}", quiet < signal * 0.000025)
            val processed = errorEnergy(render(noisy))
            val initial = errorEnergy(noisy)
            assertTrue("noise power: ${processed/initial}", processed < initial * 0.75)
        }
    }

    @Test
    fun pureDigitalGapsNeverAcquireSpeechFromTheModel() {
        SpeechCleaner(ins.targetContext.assets).use { cleaner ->
            // Neither the silence nor its edges align with a model hop or a 40 ms capture.
            val cut = 32000 + 222
            val silence = ByteArray(6400 + 18)
            val raw = speech.copyOfRange(0, cut) + silence + speech.copyOfRange(cut, speech.size)
            val copy = raw.copyOf()
            cleaner.begin()
            for (i in raw.indices step 1280) cleaner.feed(
                raw.copyOfRange(i, minOf(raw.size, i + 1280))
            )
            val snapshot = cleaner.snapshot(raw)
            val result = cleaner.finish(raw)
            val audio = requireNotNull(result.audio)
            assertTrue(result.earlyUsed)
            assertArrayEquals(copy, raw)
            assertArrayEquals(snapshot, audio)
            assertFalse(audio.contentEquals(raw))
            assertArrayEquals(silence, audio.copyOfRange(cut, cut + silence.size))
        }
    }

    @Test
    fun invalidLengthOrMissingOutputFallsBackWithoutChangingRaw() {
        SpeechCleaner(ins.targetContext.assets).use { cleaner ->
            val raw = speech.copyOfRange(0, 32000)
            cleaner.begin()
            cleaner.feed(raw)
            val short = raw.copyOf(raw.size - 2)
            assertSame(short, cleaner.snapshot(short))
            assertNull(cleaner.finish(short).audio)
            assertNotNull(cleaner.finish(raw).audio)
            cleaner.begin()
            assertSame(raw, cleaner.snapshot(raw))
            assertNull(cleaner.finish(raw).audio)
        }
    }
}
