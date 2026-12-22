package io.tingcue.lite

import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class AudioContinuityTest {
    internal fun decodedVoicedMs(file: File, pcm: java.io.ByteArrayOutputStream? = null): Int {
        val extractor = MediaExtractor()
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            extractor.setDataSource(file.path)
            extractor.selectTrack(0)
            codec.configure(extractor.getTrackFormat(0), null, null, 0)
            codec.start()
            var eos = false
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + 10000
            var voiced = 0
            while (true) {
                check(SystemClock.elapsedRealtime() < deadline)
                if (!eos) {
                    val i = codec.dequeueInputBuffer(10000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        eos = n < 0
                        codec.queueInputBuffer(
                            i,
                            0,
                            maxOf(n, 0),
                            maxOf(extractor.sampleTime, 0L),
                            if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                        )
                        if (!eos) extractor.advance()
                    }
                }
                val i = codec.dequeueOutputBuffer(info, 10000)
                if (i >= 0) {
                    val data =
                        codec.getOutputBuffer(i)!!.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    if (pcm != null) {
                        val bytes =
                            java.nio.ByteBuffer.allocate(data.remaining() * 2)
                                .order(ByteOrder.LITTLE_ENDIAN)
                        bytes.asShortBuffer().put(data.duplicate())
                        pcm.write(bytes.array())
                    }
                    if ((0 until data.remaining()).any { abs(data.get(it).toInt()) > 500 })
                        voiced += data.remaining()
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return voiced / 16
                }
            }
        } finally {
            codec.release()
            extractor.release()
        }
    }

    @Test
    fun watchdogOnlyRestartsAfterSustainedAbruptLoss() {
        val detector = InputWatchdog()
        var time = 0L
        fun send(peak: Int, frames: Int, muted: Boolean = false): Int {
            var restarts = 0
            val block = ShortArray(640) { peak.toShort() }
            repeat(frames) {
                time += 40
                if (detector.shouldRestart(block, block.size, time) { muted }) restarts++
            }
            return restarts
        }
        assertEquals(0, send(0, 70))
        assertEquals(640L * 70, detector.total)
        assertEquals(detector.total, detector.zeroSamples)
        send(2000, 1)
        assertEquals(0, send(0, 20))
        send(12, 1)
        assertEquals(0, send(0, 70))
        send(2000, 1)
        assertEquals(0, send(0, 70, true))
        send(2000, 1)
        assertEquals(1, send(0, 150))
        send(2000, 1)
        assertEquals(0, send(0, 60))
    }

    @Test fun repeatedQuestionReachesRecorderAndDecoder() = captureAndVerify {}

    internal fun captureAndVerify(onReady: () -> Unit) {
        val ins = InstrumentationRegistry.getInstrumentation()
        val hum = InstrumentationRegistry.getArguments().getString("hum") == "true"
        val loops = InstrumentationRegistry.getArguments().getString("continuity")?.toInt() ?: 0
        assumeTrue(loops > 0)
        val ctx = ins.targetContext
        val activity =
            ins.startActivitySync(
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val ready = File(ctx.cacheDir, "qa-mic-ready")
        val injected = File(ctx.cacheDir, "qa-injection-done")
        var injectedAt: Long? = null
        val archive = if (loops > 8) ContinuityArchive(ctx) else null
        val dir = archive?.directory ?: File(ctx.cacheDir, "qa-${UUID.randomUUID()}")
        val parts = mutableListOf<AudioPart>()
        val clipSamples = mutableListOf<Int>()
        val levels = mutableListOf<Int>()
        val spans = mutableListOf<org.json.JSONObject>()
        val recoveries = mutableListOf<org.json.JSONObject>()
        val started = SystemClock.elapsedRealtime()
        fun rms(block: ShortArray, n: Int): Int {
            var energy = 0L
            for (i in 0 until n) energy += block[i].toLong() * block[i]
            return kotlin.math.sqrt(energy.toDouble() / n).toInt()
        }
        var saved = 0L
        var state = ""
        val writer =
            RecordingWriter(
                dir,
                { part ->
                    archive?.segment(part)
                    parts.add(part)
                },
                { result, count ->
                    state = result
                    saved = count
                },
            )
        var samples = 0L
        var last = 0L
        val voiced = mutableListOf<Int>()
        val events =
            object : CaptureEvents {
                override fun ready() {
                    onReady()
                    ready.writeText("ready")
                }

                override fun onset() {}

                override fun inputReopened(
                    reason: InputRecovery,
                    samplesRead: Long,
                    silentSamples: Long,
                ) {
                    recoveries.add(
                        obj("reason" to reason.name, "at" to samplesRead, "zeros" to silentSamples)
                    )
                }

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    // During the next utterance, hold the decoder longer than the mic ring buffer.
                    if (clipSamples.isEmpty()) Thread.sleep(5000)
                    archive?.speech(range, pcm)
                    clipSamples.add(pcm.size / 2)
                    spans.add(
                        obj("sentFrom" to range.first / 16, "sentUntil" to (range.last + 1) / 16)
                    )
                }
            }
        lateinit var capture: Capture
        capture =
            Capture(
                ctx,
                events,
                retain = { block, n ->
                    check(writer.offer(block, n))
                    // A 390-peak sine is amplified to ~780 by the emulator.
                    // Keep the original no-hum check and independently match
                    // the full input and AAC envelopes against each clean question.
                    val level = rms(block, n)
                    levels.add(level)
                    val present =
                        if (hum) level > 900 else (0 until n).any { abs(block[it].toInt()) > 500 }
                    if (present) {
                        if (last == 0L || samples - last > 8000) voiced.add(0)
                        voiced[voiced.lastIndex] += n
                        last = samples + n
                    }
                    samples += n
                    if (
                        samples / (300L * recordingRate) != (samples - n) / (300L * recordingRate)
                    ) {
                        android.util.Log.i(
                            "CueContinuity",
                            "read=$samples elapsedMs=${SystemClock.elapsedRealtime() - started}",
                        )
                    }
                    // The guest capture clock can advance before the host finishes injection.
                    // Wait for the RPC acknowledgement and drain the last buffers.
                    if (samples >= loops * 5L * recordingRate) {
                        if (injectedAt == null && injected.isFile) injectedAt = samples
                        val done = injectedAt
                        if (
                            (done != null && samples - done >= recordingRate) ||
                                samples >= (loops * 5L + 28) * recordingRate
                        )
                            capture.stop()
                    }
                },
            )
        try {
            try {
                capture.run()
            } finally {
                writer.finish()
            }
            // One AAC part at a time. A single 30-minute PCM buffer and its copies
            // would exceed the heap on a small device. Preserve per-part frame counts
            // so the host can separate codec delay from missing microphone audio.
            val decodedSamples = mutableListOf<Int>()
            val output = mutableListOf<Int>()
            val block = ShortArray(640)
            var decodedMs = 0
            for (part in parts) {
                val decoded = java.io.ByteArrayOutputStream()
                decodedMs += decodedVoicedMs(part.file, decoded)
                val buffer =
                    java.nio.ByteBuffer.wrap(decoded.toByteArray())
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                decodedSamples.add(buffer.remaining())
                while (buffer.hasRemaining()) {
                    val n = minOf(buffer.remaining(), block.size)
                    buffer.get(block, 0, n)
                    output.add(rms(block, n))
                }
            }
            File(ctx.cacheDir, "qa-continuity.json")
                .writeText(
                    obj(
                            "read" to samples,
                            "saved" to saved,
                            "parts" to org.json.JSONArray(parts.map { it.count }),
                            "clips" to jsonList(spans),
                            "input" to org.json.JSONArray(levels),
                            "decoded" to org.json.JSONArray(output),
                            "decodedSamples" to org.json.JSONArray(decodedSamples),
                            "recoveries" to jsonList(recoveries),
                            "health" to capture.health.metrics(),
                            "quiet" to
                                jsonList(
                                    capture.health.bookmarks(saved).map {
                                        obj(
                                            "start" to it.sample,
                                            "end" to it.end,
                                            "zero" to it.zero,
                                        )
                                    }
                                ),
                        )
                        .toString()
                )
            val info =
                "decodedMs=$decodedMs, voicedMs=${voiced.map { it/16 }}, clipSamples=$clipSamples, saved=$saved, read=$samples, segments=${parts.map { it.count }}"
            android.util.Log.i("CueContinuity", info)
            assertNotNull("Host did not acknowledge the audio stream", injectedAt)
            assertEquals(info, "ready", state)
            assertEquals(info, samples, saved)
            archive?.verify(
                state,
                saved,
                parts,
                capture.health.bookmarks(saved),
                recoveries.map { it.getLong("at") - it.getLong("zeros") },
            )
            assertTrue(info, decodedMs >= loops * 3200)
            assertEquals(info, loops, voiced.size)
            assertTrue(info, voiced.all { it > 3200 * 16 })
            assertEquals(info, loops, clipSamples.count { it >= recordingRate * 3 })
        } finally {
            injected.delete()
            ready.delete()
            archive?.close()
            dir.deleteRecursively()
            ins.runOnMainSync { activity.finish() }
        }
    }
}
