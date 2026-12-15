// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.FloatBuffer
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class OverlapTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(ctx.cacheDir, "qa-overlap")

    @Test
    fun consecutivePairsAndProportionBothMatter() {
        fun evaluate(hits: Set<Int>): OverlapEvidence {
            val buffer = FloatBuffer.allocate(700)
            repeat(100) { i ->
                val clazz = if (i in hits) 4 + i % 3 else i % 4
                repeat(7) { buffer.put(if (it == clazz) 0f else -100f) }
            }
            buffer.flip()
            return OverlapDetector.summarize(buffer)
        }
        assertFalse(evaluate((0..99 step 3).toSet()).detected)
        assertFalse(evaluate((0..13).toSet()).detected)
        assertTrue(evaluate((0..14).toSet()).detected)
        assertEquals(0, evaluate(emptySet()).sharePermille)
        assertTrue(
            runCatching { OverlapDetector.summarize(FloatBuffer.wrap(FloatArray(7) { Float.NaN })) }
                .isFailure
        )
    }

    @Test
    fun silenceAndInvalidInputs() {
        val detector = OverlapDetector(ctx.assets)
        assertNull(detector.inspect(ByteArray(31998)))
        assertNull(detector.inspect(ByteArray(52001)))
        assertNull(detector.inspect(ByteArray(23 * 32000)))
        assertFalse(requireNotNull(detector.inspect(ByteArray(32000 * 11))).detected)
    }

    @Test
    fun noEditableMiddleAndNoStalePremise() {
        val q = "那现在报告最晚哪天交？"
        for (code in listOf("WHOLE", "EXCERPT", "OUTSIDE", "UNSURE")) assertTrue(
            MixedSpeech.choose(MixedSpeech.Choice(q, q), code).text.isEmpty()
        )
        val complete = "预算减半，那现在保留哪个功能？"
        assertEquals(
            complete,
            MixedSpeech.choose(MixedSpeech.Choice(complete, complete), "WHOLE").text,
        )
        val direct = "请针对项目延期给出解释。"
        val checked = MixedSpeech.Choice(direct, direct)
        assertEquals(direct, MixedSpeech.choose(checked, "WHOLE").text)
        assertEquals("", MixedSpeech.choose(checked, "EXCERPT").text)
    }

    @Test
    fun highOverlapStaysVisibleButOutOfTheArchive() {
        assertFalse(OverlapEvidence(499, 20, 10).sessionOnly)
        assertTrue(OverlapEvidence(500, 20, 10).sessionOnly)
        val name = "overlap-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val tr =
                CloudTranscript(db, db.start("", "zh"), inline, inline, inline, { _, _ -> "" }, {})
            val shown = mutableListOf<String>()
            val answer = "按周三交付。"
            val possible = "十点报告定在周三提交。"
            val clean = "本周确定继续试点。"
            tr.appendRoom(
                possible,
                null,
                null,
                { TurnAction.REPLY },
                { fail() },
                liveTurn = 1,
                isolate = { MixedSpeech.Selection(it, sessionOnly = true) },
            ) { text, _, action ->
                assertEquals(TurnAction.REPLY, action)
                shown.add(text)
                tr.coach(1, answer)
            }
            tr.appendRoom(clean, null, null, { TurnAction.NOTE }, { fail() }, liveTurn = 2) {
                text,
                _,
                _ ->
                shown.add(text)
            }
            tr.close()
            assertEquals(listOf(possible, clean), shown)
            assertEquals(clean, db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun syntheticBatch() {
        val files = dir.listFiles()?.filter { it.extension == "pcm" }?.sorted().orEmpty()
        assumeTrue(files.isNotEmpty())
        assertEquals(72, files.size)
        val detector = OverlapDetector(ctx.assets)
        val warm = SystemClock.elapsedRealtime()
        detector.warm()
        val setup = SystemClock.elapsedRealtime() - warm
        File(ctx.cacheDir, "qa-overlap.csv").printWriter().use { out ->
            out.println("id,detected,sharePermille,longest,ms,warmMs")
            for (file in files) {
                val result = requireNotNull(detector.inspect(file.readBytes()))
                out.println(
                    listOf(
                            file.nameWithoutExtension,
                            result.detected,
                            result.sharePermille,
                            result.longestFrames,
                            result.workMs,
                            setup,
                        )
                        .joinToString(",")
                )
            }
        }
    }
}
