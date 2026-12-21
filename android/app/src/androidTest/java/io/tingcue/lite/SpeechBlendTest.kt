// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class SpeechBlendTest {
    private fun samples(raw: ByteArray) =
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

    // Inject complete model dropout, including during a soft middle syllable.
    // Compare samples, not words. No ASR or model runs in this test.
    @Test
    fun thirtyPairsKeepQuietOnsetsMiddleAndTailWithoutMutatingCapture() {
        repeat(30) { trial ->
            val onset = trial % 9 * 640
            val end = 32000 + trial * 17
            val raw = ByteArray((end + 3200) * 2)
            val pcm = samples(raw)
            val quiet = 12000 until 16000
            val gap = 18001 until 19333
            for (i in 0 until pcm.limit()) {
                val amplitude =
                    when (i) {
                        in gap -> 0
                        in quiet -> 40 + trial
                        in 0..(onset + 1600),
                        in (end - 6400)..pcm.limit() -> 60
                        else -> 1000
                    }
                pcm.put(
                    i,
                    (amplitude * sin(2 * Math.PI * (130 + trial) * i / recordingRate))
                        .toInt()
                        .toShort(),
                )
            }
            val off = raw.copyOf()
            val model = FloatArray(pcm.limit())
            val on = requireNotNull(SpeechBlend(model).mix(raw, onset, end))
            assertArrayEquals(off, raw)
            assertEquals(off.size, on.size)
            val output = samples(on)
            for (i in maxOf(0, onset - 1920) until onset + 1600) assertEquals(pcm[i], output[i])
            for (i in end - 6400 until pcm.limit()) assertEquals(pcm[i], output[i])
            for (i in gap) assertEquals(0, output[i].toInt())
            for (i in 12320 until 15680) assertTrue(
                abs(output[i] - pcm[i]) <= abs(pcm[i].toInt()) * 0.1 + 1
            )
            assertTrue(
                (20000 until 23000).any { abs(output[it].toInt()) < abs(pcm[it].toInt()) * 0.6 }
            )
        }
    }

    // The reference is an injected ideal model output. These labels exercise the
    // upload / verification / archive path, not acoustic recognition accuracy.
    @Test
    fun pairedUploadsKeepTheSameVerificationBudgetAndLiteralFields() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val original = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val clean = samples(original)
        val ideal = FloatArray(clean.limit()) { clean[it] / 32768f }
        val dbName = "blend-" + UUID.randomUUID() + ".db"
        val db = Library(ins.targetContext, dbName)
        val inline = Executor { it.run() }
        try {
            val id = db.start("试点", "zh")
            val notes = mutableListOf<String>()
            val sent = mutableListOf<ByteArray>()
            var label = ""
            val pipe =
                CloudTranscript(
                    db,
                    id,
                    inline,
                    inline,
                    inline,
                    { pcm, _ ->
                        sent += pcm
                        label
                    },
                    {},
                )
            repeat(30) { trial ->
                val noisy = original.copyOf()
                val data = samples(noisy)
                val noise = Random(trial.toLong())
                for (i in 0 until data.limit()) {
                    val hum = 440 * sin(2 * Math.PI * (60 + trial) * i / recordingRate)
                    val burst = if (i % 8000 < 2400) noise.nextGaussian() * 1300 else 0.0
                    data.put(i, (clean[i] + hum + burst).toInt().coerceIn(-32768, 32767).toShort())
                }
                val off = noisy.copyOf()
                val on = requireNotNull(SpeechBlend(ideal).mix(noisy, 0, data.limit()))
                fun errorPower(buffer: ByteArray): Double {
                    val pcm = samples(buffer)
                    return (0 until pcm.limit()).sumOf {
                        val difference = (pcm[it] - clean[it]).toDouble()
                        difference * difference
                    }
                }
                assertTrue(errorPower(on) < 0.75 * errorPower(off))
                label = if (trial % 3 == 0) "李珊没有批准，预算上限是五万。" else "王芳不接受第${trial + 1}版，周五再确认。"
                for (enabled in listOf(trial % 2 == 0, trial % 2 != 0)) {
                    sent.clear()
                    val result = if (enabled) SpeechCleaner.Result(on, false, 0, 0) else null
                    pipe.appendRoom(
                        "",
                        noisy,
                        null,
                        { TurnAction.NOTE },
                        { fail() },
                        cleaned = result,
                    ) { text, _, action ->
                        assertEquals(label, text)
                        assertEquals(TurnAction.NOTE, action)
                        notes += text
                    }
                    assertArrayEquals(off, noisy)
                    assertArrayEquals(asrInput(if (enabled) on else off), sent.first())
                    assertEquals(if (trial % 3 == 0) 2 else 1, sent.size)
                    if (sent.size == 2) assertArrayEquals(asrInput(off, 120), sent.last())
                }
            }
            pipe.close()
            assertEquals(60, notes.size)
            assertEquals(notes.joinToString("\n"), db.pending().single().text)
        } finally {
            db.close()
            ins.targetContext.deleteDatabase(dbName)
        }
    }
}
