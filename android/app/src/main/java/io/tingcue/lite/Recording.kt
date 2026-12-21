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
    private val quality: RecordingQuality? = null,
) {
    // One producer fills 30 s segments. Encoding/DB latency must never block a mic read.
    // Three waiting segments cap the backlog at 90 s (2.88 MB of mono PCM).
    private val queue = ArrayBlockingQueue<ShortArray>(3)
    private var current = ShortArray(segmentSamples)
    private var fill = 0
    @Volatile private var closing = false
    @Volatile private var failed = false

    // The producer only writes beyond the published prefix and never reuses a full buffer.
    private class Prefix(val start: Long, val data: ShortArray, val size: Int)

    @Volatile private var prefix: Prefix? = null
    private var offeredStart = 0L
    @Volatile private var beanIndex: BeanIndex? = null

    @Synchronized
    fun beginBeanArchive(): BeanIndex {
        check(!closing && !failed && offeredStart == 0L && fill == 0 && beanIndex == null)
        return BeanIndex(directory).also { beanIndex = it }
    }

    private val worker = thread(name = "TingCue-recording") { writeLoop() }

    @Synchronized
    fun offer(pcm: ShortArray, count: Int): Boolean {
        require(count in 0..pcm.size)
        if (closing || failed || beanIndex?.revoked == true) return false
        var pos = 0
        while (pos < count) {
            val n = minOf(count - pos, current.size - fill)
            pcm.copyInto(current, fill, pos, pos + n)
            pos += n
            fill += n
            if (fill == current.size) {
                if (!queue.offer(current)) {
                    failed = true
                    return false
                }
                offeredStart += segmentSamples
                current = ShortArray(segmentSamples)
                fill = 0
            } else if (fill / RecordingTail.step != (fill - n) / RecordingTail.step) {
                prefix = Prefix(offeredStart, current, fill)
            }
        }
        return true
    }

    // Called after capture has joined. Even a full final queue must drain before the tail.
    @Volatile private var inputInterrupted = false

    fun finish(interrupted: Boolean = false) {
        synchronized(this) {
            if (!closing) {
                inputInterrupted = interrupted
                closing = true
            }
        }
        // The session must not publish an archive while its last file is still open.
        // Restore interruption on the caller once the writer has delivered its status.
        var interruptedWhileDraining = false
        while (worker.isAlive) {
            try {
                worker.join()
            } catch (_: InterruptedException) {
                interruptedWhileDraining = true
            }
        }
        if (interruptedWhileDraining) Thread.currentThread().interrupt()
    }

    private fun writeLoop() {
        var published = 0L
        var saved = 0L
        val tail = RecordingTail(directory)
        // Library.segment is an idempotent local upsert keyed by (meeting, start).
        // Keep only file coordinates on a DB error. Continue encoding, but expose only
        // the contiguous indexed prefix. An interrupted session is rescanned on launch.
        val unindexed = ArrayDeque<AudioPart>()
        fun index() {
            while (unindexed.isNotEmpty()) {
                val part = unindexed.first()
                try {
                    seal(part)
                } catch (_: Exception) {
                    return
                }
                unindexed.removeFirst()
                saved += part.count
            }
        }
        fun preserve(segment: ShortArray, length: Int, complete: Boolean) {
            val index = beanIndex
            check(index?.revoked != true)
            val count = tail.preserve(published, segment, length, complete, sync = index != null)
            if (count > 0) index?.checkpoint(published + count)
        }
        fun commit(segment: ShortArray, length: Int) {
            preserve(segment, length, true)
            val part = publish(directory, published, segment, length, sync = beanIndex != null)
            beanIndex?.checkpoint(published + length)
            tail.sealed(published)
            published += length
            unindexed.addLast(part)
            index()
            quality?.add(segment, length)
            RecordingWaveform.save(part, segment)
        }
        try {
            check(directory.mkdirs() || directory.isDirectory)
            while (true) {
                val segment = queue.poll(80, TimeUnit.MILLISECONDS)
                if (segment != null) commit(segment, segment.size)
                else if ((closing || failed) && queue.isEmpty()) break
                else prefix?.let { if (it.start == published) preserve(it.data, it.size, false) }
            }
            if (fill > 0) commit(current, fill)
            index()
            if (unindexed.isNotEmpty() || beanIndex?.failed == true || beanIndex?.revoked == true)
                failed = true
        } catch (_: Exception) {
            failed = true
        } finally {
            queue.clear()
            status(if (failed || inputInterrupted || saved == 0L) "interrupted" else "ready", saved)
        }
    }

    companion object {
        fun publish(
            directory: File,
            start: Long,
            segment: ShortArray,
            length: Int,
            sync: Boolean = false,
        ): AudioPart {
            val file = File(directory, "$start-$length.m4a")
            val partial = File(directory, file.name + ".part")
            try {
                encode(partial, segment, length)
                if (sync) java.io.RandomAccessFile(partial, "rw").use { it.fd.sync() }
                check(!file.exists() && partial.renameTo(file))
                return AudioPart(file, start, length)
            } finally {
                partial.delete()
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
                    // Some AAC encoders discard a partial input frame and
                    // withhold two frames of real sound at EOS (128 ms at 16 kHz).
                    // Flush with complete codec frames, including the last partial.
                    // The database and capture clock still count only real samples.
                    val frame = 1024
                    val limit = ((length + frame - 1) / frame + 2) * frame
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
                                val n = minOf(frame, limit - pos, buf.remaining() / 2)
                                val real = (length - pos).coerceIn(0, n)
                                val pcm = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                                if (real > 0) pcm.put(data, pos, real)
                                repeat(n - real) { pcm.put(0.toShort()) }
                                eos = pos == limit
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
                                info.size > 0 &&
                                    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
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
}
