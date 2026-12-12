package io.tingcue.lite

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val recordingRate = 16000
internal const val segmentSamples = 30 * recordingRate

internal data class AudioPart(val file: File, val start: Long, val count: Int)

internal class RecordingWriter(
    private val directory: File,
    private val seal: (AudioPart) -> Unit,
    private val status: (String, Long) -> Unit,
) {
    private val queue = ArrayBlockingQueue<ShortArray>(100)
    @Volatile private var closing = false
    @Volatile private var failed = false
    private val worker = thread(name = "TingCue-recording") { writeLoop() }

    fun offer(pcm: ShortArray, count: Int) {
        if (!closing && !failed && !queue.offer(pcm.copyOf(count))) failed = true
    }

    fun finish() {
        closing = true
        worker.join()
    }

    private fun writeLoop() {
        var saved = 0L
        var fill = 0
        val segment = ShortArray(segmentSamples)
        fun commit() {
            if (fill == 0) return
            val file = File(directory, "$saved-$fill.m4a")
            val partial = File(directory, file.name + ".part")
            try {
                encode(partial, segment, fill)
                check(partial.renameTo(file))
                seal(AudioPart(file, saved, fill))
            } finally {
                partial.delete()
            }
            saved += fill
            fill = 0
        }
        try {
            check(directory.mkdirs() || directory.isDirectory)
            while (true) {
                val block = queue.poll(80, TimeUnit.MILLISECONDS)
                if (block == null) {
                    if ((closing || failed) && queue.isEmpty()) break
                    continue
                }
                var pos = 0
                while (pos < block.size) {
                    val n = minOf(block.size - pos, segment.size - fill)
                    block.copyInto(segment, fill, pos, pos + n)
                    pos += n
                    fill += n
                    if (fill == segment.size) commit()
                }
            }
            commit()
        } catch (_: Exception) {
            failed = true
        } finally {
            queue.clear()
            status(if (failed) "interrupted" else "ready", saved)
        }
    }

    private fun encode(file: File, data: ShortArray, length: Int) {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            val format =
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, recordingRate, 1)
            format.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
            )
            format.setInteger(MediaFormat.KEY_BIT_RATE, 32000)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val mux = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val info = MediaCodec.BufferInfo()
                var pos = 0
                var eos = false
                var track = -1
                var lastProgress = SystemClock.elapsedRealtime()
                while (true) {
                    if (!eos) {
                        val index = codec.dequeueInputBuffer(5000)
                        if (index >= 0) {
                            val buf = requireNotNull(codec.getInputBuffer(index))
                            buf.clear()
                            val n = minOf(1024, length - pos, buf.remaining() / 2)
                            buf.order(ByteOrder.nativeOrder()).asShortBuffer().put(data, pos, n)
                            eos = pos == length
                            codec.queueInputBuffer(
                                index,
                                0,
                                n * 2,
                                pos * 1000000L / recordingRate,
                                if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                            )
                            pos += n
                            lastProgress = SystemClock.elapsedRealtime()
                        }
                    }
                    val index = codec.dequeueOutputBuffer(info, if (eos) 10000 else 0)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = mux.addTrack(codec.outputFormat)
                        mux.start()
                    } else if (index >= 0) {
                        if (
                            info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        )
                            mux.writeSampleData(
                                track,
                                requireNotNull(codec.getOutputBuffer(index)),
                                info,
                            )
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                    check(SystemClock.elapsedRealtime() - lastProgress < 5000)
                }
                mux.stop()
            } finally {
                mux.release()
            }
        } finally {
            codec.release()
        }
    }
}
