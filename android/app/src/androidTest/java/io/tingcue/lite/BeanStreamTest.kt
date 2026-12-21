// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class BeanStreamTest {
    private val code = "00".repeat(16)
    private val hello =
        ByteArray(14).apply {
            this[12] = 1
            this[13] = 1
        }

    private fun packet(i: Int): ByteArray {
        val body =
            ByteArray(164).apply {
                this[3] = 1
                this[0] = 42
            }
        val iv = ByteArray(12).apply { this[8] = i.toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(ByteArray(16), "AES"),
            GCMParameterSpec(128, iv),
        )
        cipher.updateAAD(hello)
        return byteArrayOf(i.toByte(), 0, 0, 0) + cipher.doFinal(body)
    }

    @Test
    fun blocksSplitAtLossAndDrainTail() {
        val stream = BeanStream(code, hello)
        val proof = stream.start()
        assertEquals(29, proof.size)
        assertEquals(1, proof.last().toInt())
        assertEquals(0, BeanStream(code, hello, true).start().last().toInt())
        assertTrue(proof[0] < 0)
        val order = mutableListOf<Int>()
        val emit = { samples: ShortArray, _: Long ->
            assertTrue(samples.all { it.toInt() == 42 })
            order.add(samples.size)
            Unit
        }
        for (i in listOf(0, 0, 2, 3, 2, 4)) stream.accept(
            packet(i),
            i * 20L,
            { order.add(-1) },
            emit,
        )
        stream.flush(emit)
        stream.flush(emit)
        assertEquals(listOf(320, -1, 640, 320), order)
    }

    @Test
    fun refuseToneBadPayloadAndInvalidVersion() {
        assertThrows(IllegalStateException::class.java) {
            BeanStream(code, hello.clone().apply { this[13] = 0 })
        }
        assertThrows(IllegalStateException::class.java) {
            BeanStream(code, hello.clone().apply { this[12] = 2 })
        }
        val stream = BeanStream(code, hello)
        val bad = packet(0).apply { this[18] = 1 }
        for (data in listOf(bad, ByteArray(20), packet(90))) {
            assertThrows(IllegalStateException::class.java) {
                stream.accept(data, 0, { fail() }, { _, _ -> fail() })
            }
        }
    }

    @Test
    fun virtualSelfTest() {
        assumeTrue(
            InstrumentationRegistry.getArguments().getString("beanSelf") == "1" &&
                Build.HARDWARE in listOf("ranchu", "goldfish")
        )
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("beanOk", testBean(ctx, code) { false })
    }

    @Test
    fun virtualPeripheralToAac() {
        assumeTrue(
            InstrumentationRegistry.getArguments().getString("beanNetsim") == "1" &&
                Build.HARDWARE in listOf("ranchu", "goldfish")
        )
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val minute = InstrumentationRegistry.getArguments().getString("beanMinute") == "1"
        val seconds = InstrumentationRegistry.getArguments().getString("beanSeconds")?.toInt()
            ?: if (minute) 60 else 6
        require(seconds in 6..28800)
        val expectedFrames = seconds * 50 + 1
        val app = ctx.applicationContext as TingCue
        assumeTrue(!app.beanKey.configured())
        val dir = File(ctx.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val parts = mutableListOf<AudioPart>()
        val quality = RecordingQuality()
        val writer = RecordingWriter(dir, { parts.add(it) }, { _, _ -> }, quality)
        var samples = 0
        var gaps = 0
        var peaks = 0
        var first = 0L
        var last = 0L
        var started = 0
        var received = 0L
        val capture =
            Capture(
                ctx,
                object : CaptureEvents {
                    override fun ready() {
                        started++
                    }

                    override fun onset() {}

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) {}

                    override fun inputSummary(total: Long, zeroSamples: Long) {
                        received = total
                    }

                    override fun inputReopened(
                        reason: InputRecovery,
                        samplesRead: Long,
                        silentSamples: Long,
                    ) {
                        assertEquals(InputRecovery.NO_FRAMES, reason)
                        assertEquals(101 * 320L, samplesRead)
                        gaps++
                    }
                },
            ) { data, count ->
                val at = android.os.SystemClock.elapsedRealtime()
                if (first == 0L) first = at
                last = at
                samples += count
                peaks += data.count { abs(it.toInt()) > 5000 }
                check(writer.offer(data, count))
            }
        try {
            val issue =
                try {
                    app.beanKey.save(code)
                    capture.run(bean = true)
                    ""
                } catch (e: IllegalStateException) {
                    e.message
                } finally {
                    writer.finish()
                }
            val info = "issue=$issue samples=$samples gaps=$gaps elapsed=${last-first}"
            println(info)
            assertEquals(info, "beanLost", issue)
            assertEquals(info, 1, started)
            assertEquals(info, samples.toLong(), received)
            assertEquals(info, expectedFrames * 320, samples)
            assertEquals(info, 1, gaps)
            assertEquals(samples, quality.report().getInt("samples"))
            val report = app.beanMonitor.report()
            assertEquals(expectedFrames, report.getInt("received"))
            assertEquals(1, report.getInt("lost"))
            assertEquals(1, report.getInt("outages"))
            val events = report.getJSONArray("gaps")
            assertEquals(2, events.length())
            assertEquals(101 * 320, events.getJSONObject(0).getInt("sample"))
            assertEquals(20, events.getJSONObject(0).getInt("ms"))
            assertTrue(events.getJSONObject(1).isNull("ms"))
            assertTrue(info, peaks > samples / 3 && abs(last - first - expectedFrames * 20L) < 1500L)
            assertEquals(samples, parts.sumOf { it.count })
            val voiced = parts.sumOf { AudioContinuityTest().decodedVoicedMs(it.file) }
            assertTrue(info, voiced > expectedFrames * 18)
        } finally {
            app.beanKey.erase()
            dir.deleteRecursively()
        }
    }
}
