// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class DenoiseTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val question by lazy {
        ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
    }

    private fun process(cleaner: SpeechCleaner, raw: ByteArray): SpeechCleaner.Result {
        cleaner.begin()
        for (i in raw.indices step 1280) cleaner.feed(raw.copyOfRange(i, minOf(i + 1280, raw.size)))
        return cleaner.finish(raw)
    }

    @Test
    fun preservesTailWithoutCrossTurnAudio() {
        SpeechCleaner(ctx.assets).use { cleaner ->
            val original = question.copyOf()
            val first = requireNotNull(process(cleaner, question).audio)
            assertEquals(question.size, first.size)
            for (n in listOf(0, 1, 15, 127, 255, 256, 257, 511, 512, 639)) {
                val raw = question.copyOfRange(0, 32000 + 2 * n)
                raw[raw.lastIndex] = 82
                val result = requireNotNull(process(cleaner, raw).audio)
                assertEquals(raw.size, result.size)
                val boundary = raw.size - 400 * 32
                assertArrayEquals(
                    raw.copyOfRange(boundary, raw.size),
                    result.copyOfRange(boundary, result.size),
                )
            }
            assertArrayEquals(original, question)
            assertArrayEquals(first, process(cleaner, question).audio)
            assertNull(process(cleaner, ByteArray(32000)).audio)
            cleaner.close()
            assertNull(process(cleaner, question).audio)
        }
    }

    @Test
    fun quietSuffixAndFalsePausePreserveExactSamples() {
        SpeechCleaner(ctx.assets).use { c ->
            val speech = question.copyOfRange(16000, 16000 + 70 * 1280)
            val quiet = ByteArray(10 * 1280) { if (it % 2 == 0) 3 else 0 }
            fun push(data: ByteArray, voice: Boolean) {
                for (i in data.indices step 1280) c.feed(data.copyOfRange(i, i + 1280), voice)
            }
            fun verify(before: ByteArray, after: ByteArray) {
                assertEquals(before.size, after.size)
                assertFalse(before.contentEquals(after))
                val suffix = before.size - 400 * 32 - quiet.size
                assertArrayEquals(
                    before.copyOfRange(suffix, before.size),
                    after.copyOfRange(suffix, after.size),
                )
            }
            c.begin()
            push(speech, true)
            push(quiet, false)
            val prefix = speech + quiet
            val early = c.snapshot(prefix)
            verify(prefix, early)
            push(speech, true)
            push(quiet, false)
            val full = prefix + prefix
            val final = requireNotNull(c.finish(full).audio)
            verify(full, final)
            assertFalse(early.contentEquals(final.copyOfRange(0, early.size)))
            c.begin()
            val short = speech.copyOfRange(0, 8 * 1280)
            push(short, true)
            assertSame(short, c.snapshot(short))
            assertNull(c.finish(short).audio)
        }
    }

    @Test
    fun originalAndBoundariesStayIntactAndEarlyUploadIsEnhanced() {
        val clean = SpeechCleaner(ctx.assets)
        val earlySent = mutableListOf<ByteArray>()
        val early =
            EarlyTranscript(Executor { it.run() }) { audio, _ ->
                earlySent.add(audio)
                "test"
            }
        val full = ByteArray(16000) + question + ByteArray(32000)
        val original = ByteBuffer.wrap(full).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val raws = mutableListOf<ByteArray>()
        fun replay(enabled: Boolean) {
            original.rewind()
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
                        raws.add(pcm)
                        if (enabled) {
                            val ticket = requireNotNull(early.take(continued))
                            assertFalse(ticket.token.cancelled)
                            val result = clean.finish(pcm)
                            assertTrue(result.earlyUsed)
                            assertEquals(pcm.size, requireNotNull(result.audio).size)
                            val sent = earlySent.single()
                            assertFalse(sent.contentEquals(asrInput(pcm)))
                        }
                    }
                }
            val capture = Capture(ctx, events)
            if (enabled) {
                capture.cleaner = clean
                capture.earlyTranscript = early
            }
            capture.process { block ->
                val n = minOf(block.size, original.remaining())
                original.get(block, 0, n)
                n
            }
        }
        replay(false)
        replay(true)
        assertEquals(2, raws.size)
        assertArrayEquals(raws.first(), raws.last())
    }

    @Test
    fun moneyIsVerifiedOnOriginalAndDiagnosticsReflectActualUpload() {
        val name = "clean-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("test", "zh")
            val sync = Executor { it.run() }
            val sent = mutableListOf<ByteArray>()
            val transcript =
                CloudTranscript(
                    db,
                    id,
                    sync,
                    sync,
                    sync,
                    { pcm, _ ->
                        sent.add(pcm)
                        "预算只有五万。"
                    },
                    {},
                )
            val original = ByteArray(16000) { 1 }
            val modified = ByteArray(16000) { 2 }
            val trace = TurnDiagnostics(true, false).capture(1, 8000, 0, false, 0)
            transcript.appendRoom(
                "",
                original,
                null,
                { TurnAction.NOTE },
                { fail() },
                metrics = trace.metrics,
                cleaned = SpeechCleaner.Result(modified, false, 13, 2),
            ) { _, _, _ ->
            }
            assertEquals(2, sent.size)
            assertArrayEquals(modified, sent[0])
            assertArrayEquals(asrInput(original, 120), sent[1])
            assertTrue(trace.json().getBoolean("denoiseUsed"))
            assertEquals(2, trace.json().getInt("denoiseFinishMs"))
            trace.metrics.cleaning(SpeechCleaner.Result(null, true, 12, 1), false)
            assertFalse(trace.json().getBoolean("denoiseUsed"))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    // Local-only synthetic batch. The named fixtures never go to a provider from this test.
    @Test
    fun syntheticBatch() {
        val folder = File(ctx.cacheDir, "qa-noise")
        val inputs =
            folder
                .listFiles()
                ?.filter { it.name.matches(Regex("input[0-9]+.pcm")) }
                ?.sorted()
                .orEmpty()
        assumeTrue(inputs.isNotEmpty())
        require(inputs.size <= 30)
        val report = File(folder, "times.csv")
        report.writeText("file,workMs,finishMs\n")
        SpeechCleaner(ctx.assets).use { cleaner ->
            inputs.forEach { f ->
                require(f.length() in 16000..320000 && f.length() % 2L == 0L)
                val raw = f.readBytes()
                val result = process(cleaner, raw)
                val data = requireNotNull(result.audio)
                assertEquals(raw.size, data.size)
                File(folder, "out-" + f.name).writeBytes(data)
                report.appendText("${f.name},${result.workMs},${result.finishMs}\n")
            }
        }
    }
}
