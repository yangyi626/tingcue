package io.tingcue.lite

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class Frame(val data: ShortArray, val size: Int, val at: Long, val offset: Long)

/** Queue operations only under the lock. No I/O or ASR is done with the lock held. */
internal class InputFrames(
    private val retain: ((ShortArray, Int) -> Unit)?,
    capacity: Int = 750,
    private val maxFrames: Int = backlogLimit(),
) {
    // Preallocate 30 s of references, not audio. If decoding stops making progress,
    // cap RAM and drain the entire accepted prefix with an explicit failure. Never
    // wait on the mic thread or spool unretained audio to disk.
    private companion object {
        fun backlogLimit(): Int {
            // A 192 MiB heap can hold even 30 minutes of raw input plus the stop
            // snapshot. Allow 128 bytes per frame for references and object headers.
            val budget = Runtime.getRuntime().maxMemory() / 3 / (640 * 2 + 128)
            return minOf(31 * 60 * 25L, budget).toInt()
        }
    }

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

/** Interruption requests a stop. It must not detach the mic from its writer or bypass VAD EOF. */
internal class CaptureReader(private val task: FutureTask<*>, private val stop: () -> Unit) {
    private var interrupted = false

    private fun interrupt() {
        if (!interrupted) stop()
        interrupted = true
    }

    fun next(frames: InputFrames): Frame? {
        while (true) {
            if (Thread.interrupted()) interrupt()
            try {
                return frames.next { task.isDone }
            } catch (_: InterruptedException) {
                interrupt()
            }
        }
    }

    fun join() {
        try {
            while (true) {
                try {
                    task.get()
                    break
                } catch (_: InterruptedException) {
                    interrupt()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        if (interrupted) throw InterruptedException()
    }
}
