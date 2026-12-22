// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only run with the numbered synthetic peripheral in firmware/bean/virtual_matrix.py. */
class BeanRadioTest {
    @Test
    fun numberedArchive() {
        val scenario = InstrumentationRegistry.getArguments().getString("beanMatrix")
        assumeTrue(scenario != null && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val app = ctx.applicationContext as TingCue
        check(!app.beanKey.configured())
        val gap =
            scenario!!.removePrefix("gap-").toIntOrNull().takeIf { scenario.startsWith("gap-") }
        val failed = scenario in listOf("power", "wrong", "expired")
        val frames =
            when {
                gap != null -> 51 + gap
                scenario.startsWith("stop-") -> scenario.substringAfter('-').toInt()
                failed -> 50
                scenario == "legacy" -> 100
                scenario == "reconnect" -> 300
                else -> error("Unsupported radio fixture")
            }
        val missing = maxOf(0, (gap ?: 0) - 199)
        val expected = (0 until frames).filter { it !in 50 until 50 + missing }
        val dir = File(ctx.cacheDir, UUID.randomUUID().toString())
        val parts = mutableListOf<AudioPart>()
        val received = mutableListOf<Int>()
        val cuts = mutableListOf<Long>()
        var saved = 0L
        var state = ""
        val writer =
            RecordingWriter(
                dir,
                { parts.add(it) },
                { status, count ->
                    state = status
                    saved = count
                },
            )
        lateinit var capture: Capture
        capture =
            Capture(
                ctx,
                object : CaptureEvents {
                    override fun ready() {}

                    override fun inputReopened(
                        reason: InputRecovery,
                        samplesRead: Long,
                        silentSamples: Long,
                    ) {
                        cuts.add(samplesRead)
                    }

                    override fun onset() = error("record-only onset")

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) = error("record-only recognition")
                },
            ) { data, count ->
                check(count == 320)
                received.add(data.first().toInt())
                check(writer.offer(data, count))
                if (!failed && received.last() == frames - 1) capture.stop()
            }
        try {
            val index = writer.beginBeanArchive()
            app.beanKey.save("00".repeat(16))
            val result = runCatching {
                capture.runRetainedBean(recordOnly = true, consent = true, index = index)
            }
            writer.finish(cuts.isNotEmpty() || result.isFailure)
            val report = app.beanMonitor.report()
            val error = result.exceptionOrNull()?.message
            ins.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        "RADIO $scenario frames=${received.size} saved=$saved ack=${index.durable} cuts=$cuts status=$state error=$error report=$report\n",
                    )
                },
            )
            if (failed) {
                assertTrue(error, error in listOf("beanPair", "beanLost"))
                assertTrue(report.getBoolean("unknownTail"))
                assertEquals(listOf(50 * 320L), cuts)
            } else {
                result.getOrThrow()
                assertFalse(report.getBoolean("unknownTail"))
                assertEquals(if (missing > 0) listOf(50 * 320L) else emptyList(), cuts)
            }
            assertEquals(if (cuts.isEmpty()) "ready" else "interrupted", state)
            assertEquals(expected, received)
            assertEquals(expected.size * 320L, saved)
            assertFalse(index.failed)
            assertEquals(if (missing > 0) 50 else expected.size, index.durable)
            assertEquals(missing, report.getInt("remaining"))
            assertEquals(0, report.getInt("pending"))
            if (scenario == "reconnect") {
                assertEquals(1, report.getInt("outages"))
                assertTrue(report.getLong("longestMs") in 1..3999L)
                assertTrue(report.getInt("restored") > 0)
                assertEquals(report.getInt("lost"), report.getInt("restored"))
            } else assertEquals((gap ?: 0) - missing, report.getInt("restored"))
            val rows = mutableListOf<BeanSpan>()
            assertEquals(saved, BeanIndex.recover(dir, saved, { false }) { rows.add(it) })
            assertEquals(if (missing > 0) cuts else emptyList(), BeanIndex.recoverGaps(dir, saved))
            for ((i, seq) in expected.withIndex()) {
                assertEquals(i * 320, rows.mapNotNull { it.forSource(seq * 320) }.single())
            }
            val ref = EvidenceRef("qa", "radio", 1, 0, turn = MemoryVersion("last", 1))
            val last = AudioRange(dir.name, (frames - 1) * 320L, frames * 320L)
            val binding = RecordingBinding(ref, last, parts, RecordingClock.BEAN_SOURCE, cuts)
            val located = RecordingLocator({ binding }, { index.revoked }).locate(ref)
            assertEquals(AudioRange(dir.name, saved - 320, saved), located)
            val decoder = AudioContinuityTest()
            for (part in parts) {
                assertTrue(decoder.decodedVoicedMs(part.file) >= part.count / 16 - 64)
            }
            ins.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        "VERIFIED $scenario unique=${received.distinct().size} tail=[${located?.startSample},$saved) parts=${parts.map { it.count }}\n",
                    )
                },
            )
        } finally {
            writer.finish()
            app.beanKey.erase()
            dir.deleteRecursively()
        }
    }
}
