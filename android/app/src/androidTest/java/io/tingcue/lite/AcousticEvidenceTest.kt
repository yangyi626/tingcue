// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.nio.FloatBuffer
import java.util.concurrent.FutureTask
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AcousticEvidenceTest {
    @Test
    fun invalidPowersetsAreNeverSingleSpeakerEvidence() {
        val clear = FloatArray(7) { if (it == 1) 0f else -100f }
        for (i in clear.indices) {
            for (value in listOf(Float.NaN, Float.NEGATIVE_INFINITY, 0.1f)) {
                val invalid = clear.copyOf().also { it[i] = value }
                assertTrue(
                    runCatching { OverlapDetector.summarize(FloatBuffer.wrap(clear + invalid)) }
                        .isFailure
                )
            }
        }
        for (invalid in listOf(FloatArray(7) { -100f }, clear.copyOf().also { it[0] = 0f })) {
            assertTrue(
                runCatching { OverlapDetector.summarize(FloatBuffer.wrap(invalid)) }.isFailure
            )
        }
        assertFalse(OverlapDetector.summarize(FloatBuffer.wrap(clear)).detected)
    }

    @Test
    fun malformedVectorsAreUnavailableEvenWhenTheJobFinished() {
        val matcher = OwnerMatcher()
        val ref = floatArrayOf(1f, 0f)
        val ticket = matcher.clear()
        matcher.install(ticket, ref)
        for (bad in
            listOf(
                floatArrayOf(),
                FloatArray(2),
                floatArrayOf(2f, 0f),
                floatArrayOf(0.1f, 0f),
                floatArrayOf(Float.NaN, 1f),
                floatArrayOf(0f, Float.POSITIVE_INFINITY),
            )) {
            val probe = OwnerProbe()
            val metrics = TurnMetrics(0)
            val job = FutureTask<FloatArray?> { probe.encode { bad } }.apply { run() }
            assertEquals(Identity.UNKNOWN, matcher.identify(ticket, bad, true))
            assertEquals(
                Identity.UNKNOWN,
                probe.check(matcher, ticket, probe.sample(job), true, metrics),
            )
            val row = metrics.appendTo(JSONObject().put("timings", JSONObject()))
            assertEquals("UNAVAILABLE", row.getJSONObject("ownerCheck").getString("status"))
            assertTrue(runCatching { averageVoice(listOf(ref, bad)) }.isFailure)
        }
        assertFalse(OwnerPolicy.live)
        assertEquals(Identity.UNKNOWN, OwnerPolicy().classify(1.1))
        assertEquals(Identity.UNKNOWN, OwnerPolicy().classify(-1.1))
    }

    @Test
    fun quietSecondToneBreaksALearnedHumEvenWhenVadMissesIt() {
        val background = SteadyBackground()
        fun frame(n: Int, added: Int): Boolean {
            val block =
                ShortArray(640) {
                    val t = 2 * Math.PI * (640 * n + it) / recordingRate
                    (780 * kotlin.math.sin(120 * t) + added * kotlin.math.sin(220 * t))
                        .toInt()
                        .toShort()
                }
            val rms = kotlin.math.sqrt(block.sumOf { it.toDouble() * it } / block.size) / 32768
            return background.frame(block, block.size, n >= 16, false, rms)
        }
        repeat(20) { frame(it, 0) }
        assertTrue(frame(20, 0))
        assertFalse(frame(21, 12))
        assertFalse(background.cleanTone)
        assertFalse(frame(22, 0))
    }

    @Test
    fun sequentialSpeakersAreNotDoubleTalkOrOnePersonsVoice() {
        fun scores(vararg slots: Int): OverlapEvidence {
            val frames = FloatBuffer.allocate(7 * 20 * slots.size)
            for (slot in slots) repeat(20) {
                repeat(7) { frames.put(if (it == slot) 0f else -100f) }
            }
            frames.flip()
            return OverlapDetector.summarize(frames)
        }
        val one = scores(0, 1, 0, 1)
        val switched = scores(1, 0, 2)
        assertTrue(one.canIdentify)
        assertFalse(scores(0, 0).canIdentify)
        assertFalse(scores(1, 4, 1).canIdentify)
        assertFalse(switched.canIdentify)
        assertFalse(switched.detected)
        assertFalse(switched.sessionOnly)
        // Slot numbering may change between windows. Only within-window switches count.
        assertTrue(
            checkNotNull(
                    OverlapDetector.scan(18 * recordingRate) { offset, _ ->
                        if (offset == 0) one else scores(3, 3)
                    }
                )
                .canIdentify
        )
        assertFalse(
            checkNotNull(
                    OverlapDetector.scan(18 * recordingRate) { offset, _ ->
                        if (offset == 0) switched else one
                    }
                )
                .canIdentify
        )
    }
}
