// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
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

    val route = TranscriptRoute(now)
    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private var bytes = 0L

    // Identity matters: several turns may be admitted in the same millisecond.
    private class Pending(val at: Long)

    private val pending = linkedSetOf<Pending>()

    @Volatile
    var peak = 0
        private set

    @Volatile
    var longestMs = 0L
        private set

    fun behind(at: Long) =
        lock.withLock {
            pending.size >= 6 || pending.firstOrNull()?.let { at - it.at >= 6000L } == true
        }

    fun admitted(size: Int): () -> Unit {
        val turn = Pending(now())
        lock.withLock {
            pending.add(turn)
            peak = maxOf(peak, pending.size)
            bytes += size
        }
        return {
            lock.withLock {
                if (pending.remove(turn)) {
                    longestMs = maxOf(longestMs, now() - turn.at)
                    bytes -= size
                    available.signalAll()
                }
            }
        }
    }

    // Apply backpressure to VAD only at exceptional sustained overload. Leave new PCM in
    // InputFrames, where it needs one copy, no network closures and no on-disk cache.
    // The reader and RecordingWriter never acquire this lock.
    fun awaitCapacity() =
        lock.withLock {
            while (pending.size >= 64 || bytes >= 8 * 1024 * 1024) available.awaitUninterruptibly()
        }
}

/**
 * A route change can be shorter than one request timeout. Hold only work that has not been
 * submitted to the network pool yet. Do not treat missing or stale OS callbacks as authority to
 * suppress transcription indefinitely.
 */
internal class TranscriptRoute(private val now: () -> Long = SystemClock::elapsedRealtime) {
    @Volatile private var lostAt: Long? = null

    fun lost() {
        if (lostAt == null) lostAt = now()
    }

    fun available() {
        lostAt = null
    }

    fun holding() = lostAt?.let { now() - it in 0L until 6000L } == true

    // Installed only on the live capture thread. Keep no network identifier in session
    // metrics, and never query Android connectivity on the mic, decoder or UI thread.
    fun observe(context: Context): () -> Unit {
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                private var active: Network? = null

                override fun onAvailable(network: Network) {
                    active = network
                    available()
                }

                override fun onLost(network: Network) {
                    // Android can report an old route's loss after the new route arrived.
                    if (active != network) return
                    active = null
                    lost()
                }
            }
        val manager =
            try {
                context.getSystemService(ConnectivityManager::class.java).also {
                    if (it.activeNetwork == null) lost()
                    it.registerDefaultNetworkCallback(callback)
                }
            } catch (_: RuntimeException) {
                // Some compatibility layers do not expose default-network callbacks.
                available()
                return {}
            }
        return { runCatching { manager.unregisterNetworkCallback(callback) } }
    }
}
