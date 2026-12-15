package io.tingcue.lite

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.json.JSONArray

/** Local 100 ms RMS envelope. Cache belongs to the audio directory, never the meeting note. */
internal object RecordingWaveform {
    private const val step = recordingRate / 10

    private fun cache(part: AudioPart) = File(part.file.parentFile, part.file.name + ".rms")

    private fun levels(data: ShortArray, size: Int): ByteArray {
        return ByteArray((size + step - 1) / step) { i ->
            val start = i * step
            val end = minOf(size, start + step)
            var energy = 0L
            for (j in start until end) energy += data[j].toLong() * data[j]
            // Compress speech dynamics without normalizing silent passages into noise.
            val rms = sqrt(energy.toDouble() / (end - start))
            (sqrt(rms / 12000.0) * 255).toInt().coerceIn(0, 255).toByte()
        }
    }

    fun save(part: AudioPart, pcm: ShortArray): ByteArray {
        val data = levels(pcm, part.count)
        val target = cache(part)
        // A full disk or concurrent deletion should never interrupt the recording.
        runCatching {
            val tmp = File.createTempFile("rms", ".part", target.parentFile)
            try {
                tmp.writeBytes(data)
                tmp.renameTo(target)
            } finally {
                tmp.delete()
            }
        }
        return data
    }

    fun load(
        parts: List<AudioPart>,
        preview: Boolean,
        cancelled: () -> Boolean = { false },
    ): JSONArray? {
        val total = parts.maxOfOrNull { it.start + it.count } ?: return null
        if (total <= 0) return null
        val bars = IntArray(minOf(if (preview) 96L else 2048L, (total + step - 1) / step).toInt())
        for (part in parts) {
            if (cancelled() || !part.file.isFile) return null
            val cached = cache(part)
            val data =
                if (cached.length() == ((part.count + step - 1) / step).toLong()) cached.readBytes()
                else if (preview) return null else save(part, decode(part, cancelled))
            data.forEachIndexed { i, v ->
                val start = part.start + i * step
                val end = minOf(start + step, part.start + part.count)
                val first = (start * bars.size / total).toInt()
                val last = ((end - 1) * bars.size / total).toInt()
                for (j in first..last) bars[j] = maxOf(bars[j], v.toInt() and 255)
            }
        }
        return JSONArray().apply { bars.forEach { put(it) } }
    }

    // Older builds stored AAC only. Decode one bounded segment at a time off the UI thread.
    private fun decode(part: AudioPart, cancelled: () -> Boolean): ShortArray {
        require(part.count in 1..segmentSamples)
        val pcm = ShortArray(part.count)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(part.file.path)
            extractor.selectTrack(0)
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                decoder.configure(extractor.getTrackFormat(0), null, null, 0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                val until = SystemClock.elapsedRealtime() + 15000
                var sentEnd = false
                var pos = 0
                while (pos < pcm.size) {
                    check(!cancelled() && SystemClock.elapsedRealtime() < until)
                    if (!sentEnd) {
                        val index = decoder.dequeueInputBuffer(5000)
                        if (index >= 0) {
                            val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                            sentEnd = size < 0
                            decoder.queueInputBuffer(
                                index,
                                0,
                                maxOf(0, size),
                                maxOf(0L, extractor.sampleTime),
                                if (sentEnd) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                            )
                            if (!sentEnd) extractor.advance()
                        }
                    }
                    val index = decoder.dequeueOutputBuffer(info, 5000)
                    if (index >= 0) {
                        if (info.size > 0) {
                            val samples =
                                decoder
                                    .getOutputBuffer(index)!!
                                    .order(ByteOrder.nativeOrder())
                                    .asShortBuffer()
                            val size = minOf(samples.remaining(), pcm.size - pos)
                            samples.get(pcm, pos, size)
                            pos += size
                        }
                        decoder.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
                check(pos > 0)
                return pcm
            } finally {
                decoder.release()
            }
        } finally {
            extractor.release()
        }
    }
}
