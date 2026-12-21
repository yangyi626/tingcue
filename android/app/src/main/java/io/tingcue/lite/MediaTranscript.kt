// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Only the selected audio track is decoded. No frame extraction or media cache. */
internal object MediaTranscript {
    private const val maxSeconds = 1800
    private const val seconds = 20

    fun read(
        fd: FileDescriptor,
        start: Long,
        length: Long,
        progress: FileImport,
        transcribe: (ByteArray, Generation) -> String,
    ): String {
        val output = StringBuilder()
        decode(fd, start, length, progress::checkActive) { input ->
            segments(input.getLong(MediaFormat.KEY_DURATION), progress, output, transcribe)
        }
        require(output.isNotBlank()) { "noSpeech" }
        return output.toString().trim()
    }

    internal fun audioTrack(count: Int, mime: (Int) -> String?): Int =
        (0 until count).firstOrNull { mime(it)?.startsWith("audio/") == true } ?: error("noAudio")

    internal fun segments(
        duration: Long,
        progress: FileImport,
        output: StringBuilder,
        transcribe: (ByteArray, Generation) -> String,
    ): SpeechChunks {
        require(duration in 1..maxSeconds * 1000000L) { "mediaDuration" }
        val secs = ((duration + 999999) / 1000000).toInt()
        val parts = (secs + seconds - 1) / seconds
        progress.authorizeMedia(secs, parts)
        var part = 0
        return SpeechChunks(seconds, parts) { pcm ->
            val time = part * seconds
            val text =
                try {
                    progress.segment(++part) { token -> transcribe(pcm, token).trim() }
                } finally {
                    pcm.fill(0)
                }
            require('\u0000' !in text && text.length <= 25000) { "mediaFailed" }
            if (text.isNotBlank()) {
                output
                    .append(String.format(Locale.ROOT, "[%02d:%02d] ", time / 60, time % 60))
                    .appendLine(text.replace(Regex("""[\r\n]+"""), " "))
            }
        }
    }

    // A saved segment is already bounded by the local recorder. Never read a caller-supplied path.
    fun decodeRecording(part: AudioPart, active: () -> Unit): ByteArray {
        require(part.count in 1..segmentSamples) { "recordingFailed" }
        var result: ByteArray? = null
        java.io.FileInputStream(part.file).use { stream ->
            decode(stream.fd, 0, part.file.length(), active) {
                SpeechChunks(31, 1) { bytes ->
                    check(
                        result == null && bytes.size >= (part.count - 2048).coerceAtLeast(1) * 2
                    ) {
                        "recordingFailed"
                    }
                    result = bytes
                }
            }
        }
        return result ?: error("recordingFailed")
    }

    private fun decode(
        fd: FileDescriptor,
        start: Long,
        length: Long,
        active: () -> Unit,
        prepare: (MediaFormat) -> SpeechChunks,
    ) {
        val extractor = MediaExtractor()
        try {
            if (length < 0) extractor.setDataSource(fd)
            else extractor.setDataSource(fd, start, length)
            val index =
                audioTrack(extractor.trackCount) {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                }
            extractor.selectTrack(index)
            val input = extractor.getTrackFormat(index)
            val audio = prepare(input)
            val codec = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(input, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var eof = false
                var stalled = 0
                while (true) {
                    active()
                    check(++stalled < 500) { "mediaFailed" }
                    if (!eof) {
                        val slot = codec.dequeueInputBuffer(10000)
                        if (slot >= 0) {
                            val n = extractor.readSampleData(codec.getInputBuffer(slot)!!, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(
                                    slot,
                                    0,
                                    0,
                                    0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                eof = true
                            } else {
                                codec.queueInputBuffer(slot, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val slot = codec.dequeueOutputBuffer(info, 10000)
                    if (slot < 0) continue
                    stalled = 0
                    if (info.size > 0) {
                        val format = codec.getOutputFormat(slot)
                        require(
                            !format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                                format.getInteger(MediaFormat.KEY_PCM_ENCODING) ==
                                    AudioFormat.ENCODING_PCM_16BIT
                        ) {
                            "mediaFailed"
                        }
                        val buffer = codec.getOutputBuffer(slot)!!
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        audio.push(
                            buffer,
                            format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        )
                    }
                    codec.releaseOutputBuffer(slot, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                audio.finish()
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }
}

/** Downmix PCM16 and integrate fractional frames into consecutive 16 kHz samples. */
internal class SpeechChunks(
    seconds: Int,
    private val parts: Int = Int.MAX_VALUE,
    private val emit: (ByteArray) -> Unit,
) {
    private var sent = 0
    private val size = seconds * 32000
    // AAC may include a short padded tail. Keep it in the last authorized request.
    private val bytes = ByteBuffer.allocate(size + 32000).order(ByteOrder.LITTLE_ENDIAN)
    private var sampleRate = 0
    private var weight = 0
    private var sum = 0L

    fun push(input: ByteBuffer, rate: Int, channels: Int) {
        require(
            rate in 8000..192000 && channels in 1..8 && input.remaining() % (2 * channels) == 0
        ) {
            "mediaFailed"
        }
        // A fractional sample cannot be carried over to a different time base.
        require(sampleRate == 0 || rate == sampleRate) { "mediaFailed" }
        sampleRate = rate
        input.order(ByteOrder.LITTLE_ENDIAN)
        while (input.hasRemaining()) {
            var value = 0
            repeat(channels) { value += input.short.toInt() }
            value /= channels
            var left = 16000
            while (left > 0) {
                val n = minOf(rate - weight, left)
                sum += value.toLong() * n
                weight += n
                left -= n
                if (weight == rate) flushSample()
            }
        }
    }

    private fun flushSample() {
        bytes.putShort((sum / weight).toShort())
        sum = 0
        weight = 0
        if (bytes.position() == size && sent + 1 < parts) {
            drain()
            sent++
        }
        require(bytes.hasRemaining()) { "mediaDuration" }
    }

    private fun drain() {
        if (bytes.position() > 0) emit(bytes.array().copyOf(bytes.position()))
        bytes.clear()
    }

    fun finish() {
        if (weight > 0) flushSample()
        drain()
    }
}
