// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * Only used for retained recordings, in the same private folder as the final AAC file. The encoder
 * thread appends complete half-seconds. No file access on the mic thread.
 */
internal class RecordingTail(private val directory: File) {
    private var start = -1L
    private var written = 0
    private val buffer = ByteBuffer.allocate(recordSize)

    fun preserve(offset: Long, samples: ShortArray, count: Int) {
        if (offset != start) {
            start = offset
            written = 0
        }
        if (written + step > count) return
        // Best effort. Never turn a checkpoint failure into a failed AAC recording.
        runCatching {
            if (directory.usableSpace < 4L * 1024 * 1024) return
            RandomAccessFile(file(directory, offset), "rw").use { out ->
                out.seek((written / step).toLong() * recordSize)
                while (written + step <= count) {
                    buffer.asShortBuffer().put(samples, written, step)
                    buffer.putInt(step * 2, checksum(buffer))
                    out.write(buffer.array())
                    written += step
                }
            }
        }
    }

    fun sealed(offset: Long) {
        file(directory, offset).delete()
    }

    companion object {
        const val step = recordingRate / 2
        private const val recordSize = step * 2 + 4

        private fun file(dir: File, offset: Long) = File(dir, "$offset.tail")

        private fun checksum(data: ByteBuffer) =
            CRC32().apply { update(data.array(), 0, step * 2) }.value.toInt()

        /** Never skip a corrupt block, join across gaps or replace a published segment. */
        fun restore(directory: File, offset: Long): AudioPart? {
            val tail = file(directory, offset)
            if (!tail.isFile) return null
            val samples = ShortArray(segmentSamples)
            val data = ByteBuffer.allocate(recordSize)
            var count = 0
            RandomAccessFile(tail, "r").use { input ->
                while (
                    count + step <= samples.size && input.length() - input.filePointer >= recordSize
                ) {
                    input.readFully(data.array())
                    if (checksum(data) != data.getInt(step * 2)) break
                    data.asShortBuffer().get(samples, count, step)
                    count += step
                }
            }
            val part =
                if (count > 0) {
                    RecordingWriter.publish(directory, offset, samples, count).also {
                        RecordingWaveform.save(it, samples)
                    }
                } else null
            tail.delete()
            return part
        }
    }
}
