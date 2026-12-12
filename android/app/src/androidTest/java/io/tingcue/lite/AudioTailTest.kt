package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class AudioTailTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext

    private fun question(name: String = "budget-question.pcm"): ShortArray {
        val raw = ins.context.assets.open(name).use { it.readBytes() }
        val shorts = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(shorts.remaining()) { shorts.get() }
    }

    private val uploads = mutableListOf<ByteArray>()
    private val texts = mutableListOf<String>()
    private val gaps = mutableListOf<Long>()
    private val events =
        object : CaptureEvents {
            override fun ready() {}

            override fun onset() {}

            override fun partial(text: String) {}

            override fun candidate(text: String) {}

            override fun resume() {}

            override fun decoderGap(start: Long, count: Long) {
                gaps.add(count)
            }

            override fun final(
                text: String,
                end: Long,
                continued: Boolean,
                pcm: ByteArray?,
                range: LongRange,
            ) {
                texts.add(text)
                if (pcm != null) uploads.add(pcm)
            }
        }

    private fun push(frames: InputFrames, input: ShortArray) {
        for (start in input.indices step 640) {
            val part = input.copyOfRange(start, minOf(start + 640, input.size))
            frames.push(part, part.size, 0)
        }
    }

    @Test
    fun lastWordSurvivesImmediateStopAndQuietInput() {
        val model = Capture.recognizer(ctx)
        try {
            val original = question()
            val trimmed =
                original.copyOf(original.indexOfLast { kotlin.math.abs(it.toInt()) > 100 } + 1)
            for (shift in listOf(0, 160, 320, 480, 640, 3200, 8192, 16000)) {
                val input =
                    ShortArray(shift) +
                        ShortArray(trimmed.size) {
                            (trimmed[it] / (if (shift % 320 == 0) 20 else 1)).toShort()
                        }
                val frames = InputFrames(null)
                push(frames, input)
                texts.clear()
                Capture(ctx, events).decodeFrames(model) { frames.next { true } }
                val result = texts.joinToString("")
                android.util.Log.i("TailTest", "shift=$shift result=$result")
                assertTrue("offset $shift: $result", "一半" in result && result.endsWith("功能"))
            }
        } finally {
            model.release()
        }
    }

    @Test
    fun alternateVoicePreservesBothClausesForOptionalCorrection() {
        val source = question("budget-half.pcm")
        val first = source.indexOfFirst { kotlin.math.abs(it.toInt()) > 100 }
        val last = source.indexOfLast { kotlin.math.abs(it.toInt()) > 100 }
        val input = ShortArray(16000) + source + ShortArray(16000)
        val model = Capture.recognizer(ctx)
        try {
            for (cloud in listOf(false, true)) {
                val frames = InputFrames(null)
                push(frames, input)
                texts.clear()
                Capture(ctx, events, cloudAsr = cloud).decodeFrames(model) { frames.next { true } }
                android.util.Log.i("TailTest", "alternate cloud=$cloud local=$texts")
                if (!cloud) assertTrue(uploads.isEmpty())
            }
            val buffer =
                ByteBuffer.wrap(uploads.single()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val raw = ShortArray(buffer.remaining()) { buffer.get() }
            val begin = raw.indexOfFirst { kotlin.math.abs(it.toInt()) > 100 }
            val stop = raw.indexOfLast { kotlin.math.abs(it.toInt()) > 100 }
            assertEquals("The first or last syllable was cut", last - first, stop - begin)
            assertArrayEquals(source.copyOfRange(first, last + 1), raw.copyOfRange(begin, stop + 1))
        } finally {
            model.release()
        }
    }

    @Test
    fun startupSilenceRecoversOnlyOnceAndRespectsMute() {
        for (muted in listOf(false, true)) {
            val detector = InputWatchdog()
            val zeros = ShortArray(640)
            val restarts =
                (1..1000).filter { detector.shouldRestart(zeros, 640, it * 40L) { muted } }
            assertEquals(if (muted) emptyList<Int>() else listOf(75), restarts)
        }
    }

    @Test
    fun noisyStartupThenDigitalSilenceIsNotHealthyInput() {
        val detector = InputWatchdog()
        val restarts =
            (1..1252).filter { n ->
                val data = ShortArray(640) { if (n <= 9) 12 else 0 }
                detector.shouldRestart(data, 640, n * 40L) { false }
            }
        assertEquals(listOf(84), restarts)
        assertEquals(50080L, detector.total / 16)
        assertEquals(49720L, detector.zeroSamples / 16)
    }

    @Test
    fun disputedAmountsCannotBecomeMeetingDecisions() {
        val clean = "预算只有一半了，你觉得应该保留什么功能？"
        val amount = "预算只有1万了，你觉得应该保留什么功能？"
        val local = "预算只有一一万个你觉得应该保留什么功"
        assertEquals(clean, BudgetCheck.checked(local, clean))
        assertTrue(BudgetCheck.checked(local, null).contains(BudgetCheck.unknown))
        assertEquals("预算只有【金额待核实】了，你觉得应该保留什么功能？", BudgetCheck.checked(local, amount))
        assertTrue(BudgetCheck.checked(clean, amount).contains(BudgetCheck.unknown))
        assertEquals(amount, BudgetCheck.checked("预算只有一万", amount))
        assertEquals("经费两万元", BudgetCheck.checked("经费2万", "经费两万元"))
        assertEquals("已有1万次点击", BudgetCheck.checked("点击量增加", "已有1万次点击"))
        assertEquals("预算只有一半了", BudgetCheck.checked("预算只有一半了", null))
    }

    @Test
    fun replayMustPreserveUncertainFacts() {
        val base = "请问应该预留"
        for (extra in listOf("一万", "三", "四天", "不", "两", "10", "-1", "万元")) {
            assertEquals(base, MandarinTail.extended(base, base + extra))
        }
        assertEquals(base, MandarinTail.extended(base, "你应该保留项目"))
        assertEquals("建议先保留什么功能", MandarinTail.extended("建议先保留什么功", "保留什么功能"))
    }

    @Test
    fun slowDecoderNeverStopsAudioOrShiftsNextUtterance() {
        val total = mutableListOf<Int>()
        val pcm = question()
        val input = ShortArray(32 * recordingRate) + pcm
        val frames = InputFrames({ _, n -> total.add(n) })
        push(frames, input)
        assertEquals(input.size, total.sum())
        val model = Capture.recognizer(ctx)
        try {
            Capture(ctx, events).decodeFrames(model) { frames.next { true } }
            assertEquals(((input.size + 639) / 640 - 750) * 640L, gaps.single())
            assertTrue(texts.toString(), texts.single().endsWith("功能"))
        } finally {
            model.release()
        }
    }

    @Test
    fun decodeTwoBoundariesAndFinalPartialFrame() {
        val source = question()
        val cropped = source.copyOf(source.indexOfLast { kotlin.math.abs(it.toInt()) > 100 } + 1)
        // Both 30 s cuts cross speech. The session ends on the very last voiced sample.
        val start = segmentSamples - 2 * recordingRate
        val input = ShortArray(start + segmentSamples + cropped.size)
        cropped.copyInto(input, start)
        cropped.copyInto(input, start + segmentSamples)
        val dir = java.io.File(ctx.cacheDir, UUID.randomUUID().toString())
        val parts = mutableListOf<AudioPart>()
        var saved = 0L
        val writer = RecordingWriter(dir, { parts.add(it) }, { _, samples -> saved = samples })
        try {
            try {
                for (pos in input.indices step 640) {
                    val block = input.copyOfRange(pos, minOf(pos + 640, input.size))
                    assertTrue(writer.offer(block, block.size))
                }
            } finally {
                writer.finish()
            }
            assertEquals(input.size.toLong(), saved)
            assertEquals(3, parts.size)
            val bytes = java.io.ByteArrayOutputStream()
            val reader = AudioContinuityTest()
            for (part in parts) reader.decodedVoicedMs(part.file, bytes)
            val pcm =
                ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            // AAC adds codec delay and padding. Decode exactly what is playable.
            val model = Capture.recognizer(ctx)
            try {
                Capture(ctx, events).process(model) { block ->
                    val n = minOf(block.size, pcm.remaining())
                    pcm.get(block, 0, n)
                    n
                }
            } finally {
                model.release()
            }
            android.util.Log.i("TailTest", "aac samples=$saved, decoded=$texts")
            assertEquals(texts.toString(), 2, texts.size)
            for (text in texts) assertTrue(text, "一半" in text && text.endsWith("功能"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun interruptedInputKeepsPartialAacAndGapAfterRestart() {
        val dbName = "test-${UUID.randomUUID()}.db"
        var db = Library(ctx, dbName)
        val id = db.start("", "zh")
        try {
            db.beginRecording(id)
            val writer =
                RecordingWriter(
                    db.audioDir(id),
                    { db.segment(id, it) },
                    { state, _ -> db.recordingStatus(id, state) },
                )
            val pcm = question()
            writer.offer(pcm, pcm.size)
            db.recordingGap(id, pcm.size.toLong(), InputRecovery.DEAD_OBJECT)
            writer.offer(pcm, pcm.size)
            writer.finish(true)
            db.finish(id)
            db.close()
            db = Library(ctx, dbName)
            val recording = db.readMeeting(id)!!.getJSONObject("recording")
            assertEquals("interrupted", recording.getString("status"))
            assertEquals(pcm.size * 2, recording.getInt("samples"))
            assertEquals(pcm.size, recording.getJSONArray("gaps").getJSONObject(0).getInt("sample"))
            db.deleteAudio(id)
            assertEquals(
                0,
                db.readMeeting(id)!!.getJSONObject("recording").getJSONArray("gaps").length(),
            )
        } finally {
            db.delete(id)
            db.close()
            ctx.deleteDatabase(dbName)
        }
    }
}
