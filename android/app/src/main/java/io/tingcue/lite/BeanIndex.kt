// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.zip.CRC32

/** Half-open PCM coordinates. A null live offset never contributes to a transcript. */
internal data class BeanSpan(
    val source: Int,
    val file: Int,
    val live: Int?,
    val count: Int,
    val repaired: Boolean,
) {
    fun forTranscript(sample: Int): Int? =
        live?.let { if (sample - it in 0 until count) file + sample - it else null }

    fun forSource(sample: Int): Int? =
        if (sample - source in 0 until count) file + sample - source else null

    fun joins(next: BeanSpan) =
        source + count == next.source &&
            file + count == next.file &&
            live?.plus(count) == next.live &&
            repaired == next.repaired
}

/**
 * Metadata only. One file per retained recording, one local stream UUID (never a radio token).
 * Producer queues before publishing the corresponding PCM prefix. Only the recording worker touches
 * disk. An ACK cannot cross a source hole, even when subsequent audio is durable.
 */
internal class BeanIndex(private val directory: File) {
    private val pending = ArrayBlockingQueue<BeanSpan>(9000)
    private val stream = UUID.randomUUID()
    private var bound = false
    private var bytes = 0L
    private var indexed = 0
    private var sourceEnd = 0
    private var liveEnd = 0
    @Volatile private var confirmed = 0
    @Volatile
    var failed = false
        private set

    @Volatile
    var revoked = false
        private set

    val durable: Int
        get() = if (revoked || failed) 0 else confirmed

    @Synchronized
    fun bind() {
        check(!bound && !revoked && !failed) { "beanMode" }
        bound = true
    }

    fun revoke() {
        revoked = true
        pending.clear()
    }

    fun offer(span: BeanSpan) {
        if (!revoked && !failed && !pending.offer(span)) failed = true
    }

    // Call only after syncing the corresponding tail or the replacement AAC.
    fun checkpoint(samples: Long) {
        if (revoked || failed || samples <= indexed) return
        try {
            val file = File(directory, name)
            if (bytes == 0L) check(file.createNewFile())
            RandomAccessFile(file, "rw").use { out ->
                check(out.length() == bytes)
                out.seek(bytes)
                var prefix = confirmed
                while (indexed < samples && !revoked) {
                    var span = checkNotNull(pending.poll())
                    while (true) {
                        val next = pending.peek() ?: break
                        if (next.file + next.count > samples || !span.joins(next)) break
                        pending.remove()
                        span = span.copy(count = span.count + next.count)
                    }
                    check(
                        span.valid(indexed, sourceEnd, liveEnd) && indexed + span.count <= samples
                    )
                    val data =
                        ByteBuffer.allocate(row)
                            .putLong(stream.mostSignificantBits)
                            .putLong(stream.leastSignificantBits)
                            .putInt(span.source)
                            .putInt(span.file)
                            .putInt(span.live ?: -1)
                            .putInt(if (span.repaired) -span.count else span.count)
                    data.putInt(checksum(directory, data.array()))
                    out.write(data.array())
                    indexed += span.count
                    sourceEnd = span.source + span.count
                    if (sourceEnd == indexed) prefix = indexed / 320
                    if (span.live != null) liveEnd += span.count
                }
                out.fd.sync()
                bytes = out.length()
                if (!revoked) confirmed = prefix
            }
        } catch (_: Exception) {
            failed = true
            pending.clear()
        }
    }

    companion object {
        private const val name = "bean-v1.idx"
        private const val row = 36

        // Only a verified prefix can describe a gap. A corrupt suffix is never extrapolated.
        fun recoverGaps(directory: File, saved: Long): List<Long> {
            if (saved <= 0 || !File(directory, name).isFile) return emptyList()
            val gaps = mutableListOf<Long>()
            val covered = recover(
                directory, saved, { false },
                missing = { offset, _, _ -> gaps.add(offset.toLong()) },
                visit = {},
            )
            if (covered < saved) gaps.add(covered)
            return gaps
        }

        private fun checksum(directory: File, data: ByteArray) =
            CRC32()
                .apply {
                    update(directory.name.toByteArray())
                    update(data, 0, row - 4)
                }
                .value
                .toInt()

        private fun BeanSpan.valid(offset: Int, previous: Int, transcript: Int) =
            file == offset &&
                file % 320 == 0 &&
                source >= previous &&
                source % 320 == 0 &&
                count in 1..segmentSamples &&
                source <= 460800000 - count &&
                (live == null || (!repaired && live == transcript))

        // Off the capture thread. Caller supplies the verified, readable audio length and
        // deletion state. Never resume collection, infer a missing tail or mutate published AAC.
        fun recover(
            directory: File,
            saved: Long,
            deleted: () -> Boolean,
            missing: (file: Int, firstSource: Int, count: Int) -> Unit = { _, _, _ -> },
            visit: (BeanSpan) -> Unit,
        ): Long {
            if (deleted() || saved <= 0) return 0
            val file = File(directory, name)
            if (!file.isFile) return 0
            var indexed = 0
            var source = 0
            var live = 0
            var stream: UUID? = null
            RandomAccessFile(file, "r").use { input ->
                val data = ByteBuffer.allocate(row)
                while (!deleted() && input.length() - input.filePointer >= row) {
                    input.readFully(data.array())
                    data.rewind()
                    val id = UUID(data.long, data.long)
                    if (stream != null && stream != id) break
                    stream = id
                    val start = data.int
                    val offset = data.int
                    val transcript = data.int.takeUnless { it == -1 }
                    val length = data.int
                    val span =
                        BeanSpan(start, offset, transcript, kotlin.math.abs(length), length < 0)
                    if (
                        checksum(directory, data.array()) != data.int ||
                            !span.valid(indexed, source, live) ||
                            indexed >= saved ||
                            deleted()
                    )
                        break
                    if (source < start) missing(indexed, source, start - source)
                    if (indexed + span.count > saved) {
                        visit(span.copy(count = (saved - indexed).toInt()))
                        return saved
                    }
                    visit(span)
                    indexed += span.count
                    source = span.source + span.count
                    if (span.live != null) live += span.count
                }
            }
            return indexed.toLong()
        }
    }
}
