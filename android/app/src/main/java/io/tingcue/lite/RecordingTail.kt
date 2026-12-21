// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * Only used for retained recordings, in the same private folder as the final AAC file. The encoder
 * thread appends complete half-seconds and checkpoints the exact last samples before starting the
 * AAC encoder. No file access on the mic thread.
 */
internal class RecordingTail(private val directory: File) {
    private var start = -1L
    private var written = 0
    private val buffer = ByteBuffer.allocate(recordSize)

    fun preserve(
        offset: Long,
        samples: ShortArray,
        count: Int,
        complete: Boolean = false,
        sync: Boolean = false,
    ): Int {
        if (offset != start) {
            start = offset
            written = 0
        }
        if (written >= count || (!complete && written + step > count)) return 0
        // Best effort. Never turn a checkpoint failure into a failed AAC recording.
        return runCatching {
                if (directory.usableSpace < 4L * 1024 * 1024) return 0
                RandomAccessFile(file(directory, offset), "rw").use { out ->
                    out.seek((written / step).toLong() * recordSize)
                    while (written < count) {
                        val n = minOf(step, count - written)
                        if (n < step) {
                            if (!complete) break
                            // Last two bytes are free even when only one sample is missing.
                            buffer.array().fill(0)
                            buffer.putShort(step * 2 - 2, n.toShort())
                        }
                        buffer.asShortBuffer().put(samples, written, n)
                        val tag = if (n == step) 0 else partialTag
                        buffer.putInt(step * 2, checksum(buffer) xor tag)
                        out.write(buffer.array())
                        written += n
                    }
                    if (sync) out.fd.sync()
                    written
                }
            }
            .getOrDefault(0)
    }

    fun sealed(offset: Long) {
        file(directory, offset).delete()
    }

    companion object {
        const val step = recordingRate / 2
        private const val recordSize = step * 2 + 4
        // Keep existing full records byte-compatible. Older readers stop at this record
        // instead of treating its unused space and length as real audio.
        private const val partialTag = 0x54435031 // TCP1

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
                    val n =
                        when (checksum(data) xor data.getInt(step * 2)) {
                            0 -> step
                            partialTag -> {
                                if (input.filePointer != input.length()) break
                                data.getShort(step * 2 - 2).toInt().takeIf { it in 1 until step }
                                    ?: break
                            }
                            else -> break
                        }
                    data.asShortBuffer().get(samples, count, n)
                    count += n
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
