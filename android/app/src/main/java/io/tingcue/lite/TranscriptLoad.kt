// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.util.WeakHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Counts only, no task, meeting ID, text or audio. Shared by the two users of the live ASR pool.
 */
internal class TranscriptLoad(private val now: () -> Long = SystemClock::elapsedRealtime) {
    companion object {
        // CloudTranscript is constructed before the decoder. Each session gets fresh counters,
        // even when the Meeting controller reuses its executor. Never retain a pool via its value.
        private val sessions = WeakHashMap<ThreadPoolExecutor, TranscriptLoad>()

        @Synchronized
        fun open(network: Executor): TranscriptLoad? =
            (network as? ThreadPoolExecutor)?.let {
                TranscriptLoad().also { load -> sessions[it] = load }
            }

        @Synchronized
        fun current(network: Executor): TranscriptLoad? =
            (network as? ThreadPoolExecutor)?.let { sessions[it] }
    }

    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private var bytes = 0L
    private var pending = 0
    private var lastProgress = 0L

    @Volatile
    var peak = 0
        private set

    @Volatile
    var longestMs = 0L
        private set

    fun behind(at: Long) =
        lock.withLock { pending >= 6 || (pending > 0 && at - lastProgress >= 6000L) }

    fun admitted(size: Int) =
        lock.withLock {
            if (pending++ == 0) lastProgress = now()
            peak = maxOf(peak, pending)
            bytes += size
        }

    fun resolved(size: Int) =
        lock.withLock {
            val at = now()
            longestMs = maxOf(longestMs, at - lastProgress)
            lastProgress = at
            pending--
            bytes -= size
            available.signalAll()
        }

    // Apply backpressure to VAD only at exceptional sustained overload. Leave new PCM in
    // InputFrames, where it needs one copy, no network closures and no on-disk cache.
    // The reader and RecordingWriter never acquire this lock.
    fun awaitCapacity() =
        lock.withLock { while (pending >= 64 || bytes >= 8 * 1024 * 1024) available.await() }
}
