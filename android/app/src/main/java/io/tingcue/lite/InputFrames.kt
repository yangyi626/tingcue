package io.tingcue.lite

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class Frame(val data: ShortArray, val size: Int, val at: Long, val offset: Long)

/** Queue operations only under the lock. No I/O or ASR is done with the lock held. */
internal class InputFrames(
    private val retain: ((ShortArray, Int) -> Unit)?,
    capacity: Int = 750,
    private val maxFrames: Int = 3 * 60 * 25,
) {
    // Preallocate 30 s of references, not audio. A delayed decoder may catch up without
    // losing speech or a reopen boundary. At three minutes (~5.8 MB PCM) the decoder
    // has effectively failed. Surface the overload and let it drain the entire prefix.
    // Never wait on the mic thread or spool unretained audio to disk.
    private val frames = ArrayDeque<Frame>(capacity)
    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private var nextOffset = 0L

    // Zero-size control frames only reset the decoder. No synthetic samples enter the recording.
    fun cut() = enqueue(ShortArray(0), 0, 0L)

    fun push(data: ShortArray, size: Int, at: Long) {
        require(size in 1..data.size)
        retain?.invoke(data, size)
        enqueue(data, size, at)
    }

    private fun enqueue(data: ShortArray, size: Int, at: Long) {
        val frame = Frame(data, size, at, nextOffset)
        nextOffset += size
        lock.withLock {
            frames.addLast(frame)
            available.signal()
            check(frames.size <= maxFrames) { "recordingFailed" }
        }
    }

    fun next(done: () -> Boolean): Frame? =
        lock.withLock {
            while (frames.isEmpty() && !done()) available.await(40, TimeUnit.MILLISECONDS)
            frames.removeFirstOrNull()
        }
}
