// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class BeanRepairTest {
    @Test
    fun wrapStopAndDuplicate() {
        for (n in listOf(0, 1, 50, 100, 199, 200, 201, 750)) {
            val m = BeanMonitor()
            m.begin("capture")
            var missing = 0
            val saved = mutableListOf<Int>()
            val w = BeanRepair(m, { missing++ }) { data, _ -> saved.add(data.first().toInt()) }
            fun add(i: Int, replay: Boolean = false) =
                w.accept(i, ShortArray(320) { i.toShort() }, replay, 1000L + i * 20, null, 0)
            add(0)
            add(n + 1)
            assertFalse(add(n + 1))
            for (i in n downTo 1) add(i, true)
            w.freeze()
            assertFalse(add(n + 2))
            w.end(n + 2)
            w.finish()
            w.finish()
            assertEquals(listOf(0) + (maxOf(1, n - 198)..n + 1).toList(), saved)
            assertEquals(if (n >= 200) 1 else 0, missing)
            assertEquals(maxOf(0, n - 199), m.report().getInt("remaining"))
            assertEquals(minOf(n, 199), m.report().getInt("restored"))
        }
    }

    @Test
    fun unknownTailAndLateReplay() {
        val m = BeanMonitor()
        var gaps = 0
        val w = BeanRepair(m, { gaps++ }) { _, _ -> }
        w.accept(0, ShortArray(320), false, 0, null, 0)
        w.accept(2, ShortArray(320), false, 40, null, 0)
        w.freeze()
        assertTrue(w.accept(1, ShortArray(320), true, 50, null, 0))
        w.finish()
        assertEquals(1, gaps)
        assertTrue(m.report().getBoolean("unknownTail"))
        assertFalse(w.accept(3, ShortArray(320), true, 60, null, 0))
    }

    @Test
    fun stopDuringOutageDoesNotResumeOrLosePendingAudio() {
        val m = BeanMonitor()
        val saved = mutableListOf<Int>()
        var gaps = 0
        var now = 0L
        val w = BeanRepair(m, { gaps++ }) { pcm, _ -> saved.add(pcm.first().toInt()) }
        var attempts = 0
        try {
            runBeanSession(m, true, { now >= 300 }, {}, { now }, { now += it }) { _, verified ->
                attempts++
                w.accept(0, ShortArray(320), false, 0, null, 0)
                verified()
                w.accept(2, ShortArray(320) { 2 }, false, 40, null, 0)
                error("beanLost")
            }
        } finally {
            w.finish()
        }
        assertEquals(1, attempts)
        assertEquals(listOf(0, 2), saved)
        assertEquals(2, gaps)
        assertTrue(m.report().getBoolean("unknownTail"))
        assertEquals(1, m.report().getInt("remaining"))
    }

    @Test
    fun replayFirstAndDuplicateDoNotInflateTotals() {
        val m = BeanMonitor()
        val w = BeanRepair(m, { fail() }) { _, _ -> }
        w.accept(0, ShortArray(320), false, 0, null, 0)
        w.accept(2, ShortArray(320), true, 20, null, 0)
        w.accept(1, ShortArray(320), true, 40, null, 0)
        w.accept(1, ShortArray(320), true, 50, null, 0)
        w.accept(3, ShortArray(320), false, 60, null, 0)
        w.freeze()
        w.end(4)
        w.finish()
        assertEquals(2, m.report().getInt("lost"))
        assertEquals(2, m.report().getInt("restored"))
        assertEquals(2, m.report().getInt("received"))
        val rows = m.report().getJSONArray("spans")
        assertEquals(1, rows.length())
        assertEquals(320, rows.getJSONObject(0).getInt("sample"))
        assertEquals(960, rows.getJSONObject(0).getInt("end"))
    }

    @Test
    fun rejectUnsupportedLinkWithoutStartingMic() {
        assumeTrue(
            InstrumentationRegistry.getArguments().getString("oldBean") == "1" &&
                Build.HARDWARE in listOf("ranchu", "goldfish")
        )
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val w = BeanRepair(BeanMonitor(), { fail() }) { _, _ -> fail() }
        val e =
            assertThrows(IllegalStateException::class.java) {
                BeanInput(ctx) { false }
                    .run("00".repeat(16), gap = { fail() }, repair = w) { _, _ -> fail() }
            }
        w.finish()
        assertEquals("beanFirmware", e.message)
        assertFalse(w.started)
    }

    @Test
    fun netsimOrderedArchive() {
        assumeTrue(
            InstrumentationRegistry.getArguments().getString("repairNetsim") == "1" &&
                Build.HARDWARE in listOf("ranchu", "goldfish")
        )
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val app = ctx.applicationContext as TingCue
        assumeTrue(!app.beanKey.configured())
        val dir = java.io.File(ctx.cacheDir, UUID.randomUUID().toString())
        var processed = 0
        var saved = 0L
        var gaps = 0
        val writer = RecordingWriter(dir, {}, { _, count -> saved = count })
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
                        gaps++
                    }

                    override fun onset() = error("unexpected recognition")

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) = error("unexpected recognition")
                },
            ) { data, count ->
                assertEquals(320, count)
                assertEquals(processed, data.first().toInt())
                check(writer.offer(data, count))
                if (++processed == 400) capture.stop()
            }
        try {
            app.beanKey.save("00".repeat(16))
            val index = writer.beginBeanArchive()
            capture.runRetainedBean(recordOnly = true, consent = true, index = index)
            writer.finish()
            assertFalse(index.failed)
            assertEquals(saved, BeanIndex.recover(dir, saved, { false }, visit = {}))
            assertTrue(BeanIndex.recoverGaps(dir, saved).isEmpty())
            val report = app.beanMonitor.report()
            println(
                "Frames=$processed stored=$saved gaps=$gaps recovered=" + report.getInt("restored")
            )
            assertEquals(400, processed)
            assertEquals(processed * 320L, saved)
            assertEquals(0, gaps)
            assertEquals(1, report.getInt("outages"))
            assertTrue(report.getInt("restored") > 1)
            assertEquals(0, report.getInt("remaining"))
            assertEquals(report.getInt("lost"), report.getInt("restored"))
            val spans = report.getJSONArray("spans")
            assertTrue(spans.length() >= 2)
            val patched =
                (0 until spans.length()).sumOf { i ->
                    val span = spans.getJSONObject(i)
                    span.getInt("end") - span.getInt("sample")
                }
            assertEquals(report.getInt("restored") * 320, patched)
            assertFalse(report.getBoolean("unknownTail"))
        } finally {
            writer.finish()
            app.beanKey.erase()
            dir.deleteRecursively()
        }
    }
}
