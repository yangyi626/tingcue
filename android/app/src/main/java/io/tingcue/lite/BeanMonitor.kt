// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import android.os.SystemClock
import kotlin.math.log10
import org.json.JSONArray

/** Volatile session statistics. Never retain addresses, codes or microphone samples. */
internal class BeanMonitor {
    private var mode = ""
    private var state = "idle"
    private var signal: Int? = null
    private var signalAt = 0L
    private var received = 0L
    private var lost = 0L
    private var retries = 0
    private var peak = 0
    private var result = ""
    private var capability = -1
    private val levels = ArrayDeque<Int>()

    @Synchronized
    fun begin(kind: String) {
        mode = kind
        state = "connecting"
        signal = null
        result = ""
        retries = 0
        received = 0
        lost = 0
        peak = 0
        capability = -1
        levels.clear()
    }

    @Synchronized
    fun clear() {
        begin("")
        state = "idle"
    }

    @Synchronized
    fun retry() {
        state = "reconnecting"
        retries++
        signal = null
        levels.clear()
    }

    @Synchronized
    fun frame(missing: Long, rssi: Int?, at: Long, source: Int) {
        state = "streaming"
        capability = source
        received++
        lost += missing
        signal = rssi
        signalAt = at
    }

    @Synchronized
    fun level(samples: ShortArray) {
        var sum = 0L
        for (sample in samples) sum += sample.toLong() * sample
        val db = 10 * log10(sum.coerceAtLeast(1).toDouble() / samples.size / 1073741824.0)
        val value = ((db + 72) * 100 / 72).toInt().coerceIn(0, 100)
        peak = maxOf(peak, value)
        if (levels.size >= 48) levels.removeFirst()
        levels.addLast(value)
    }

    @Synchronized
    fun finish(code: String = "") {
        result = code
        state = "idle"
    }

    @Synchronized
    fun snapshot(now: Long = SystemClock.elapsedRealtime()) =
        obj(
            "state" to state,
            "mode" to mode,
            "result" to result,
            "received" to received,
            "lost" to lost,
            "retries" to retries,
            "rssi" to signal?.takeIf { state == "idle" || now - signalAt in 0..6500L },
            "levels" to JSONArray(levels.toList()),
            "peak" to peak,
            "capability" to capability,
        )
}

/** Retry only a previously authenticated live session. Never cross a user stop. */
internal fun runBeanSession(
    monitor: BeanMonitor,
    reconnect: Boolean,
    stopped: () -> Boolean,
    gap: () -> Unit,
    now: () -> Long = SystemClock::elapsedRealtime,
    sleep: (Long) -> Unit = { Thread.sleep(it) },
    connect: (cancel: () -> Boolean, authenticated: () -> Unit) -> Unit,
) {
    val start = now()
    var deadline = Long.MAX_VALUE
    var attempts = 0
    var verified = false
    monitor.begin("capture")
    try {
        while (!stopped()) {
            val cancel = { stopped() || now() >= deadline }
            try {
                connect(cancel) {
                    if (deadline != Long.MAX_VALUE) gap()
                    deadline = Long.MAX_VALUE
                    verified = true
                }
                if (stopped() || deadline == Long.MAX_VALUE) return
                error("beanLost")
            } catch (e: IllegalStateException) {
                if (stopped() && e.message in listOf("beanLost", "beanScan")) return
                if (!verified || !reconnect || e.message !in listOf("beanLost", "beanScan")) throw e
                if (deadline == Long.MAX_VALUE)
                    deadline = minOf(now() + 15000, start + 8 * 3600000L)
                if (attempts >= 3 || now() >= deadline) error("beanLost")
                attempts++
                monitor.retry()
                val until = minOf(deadline, now() + 500L * attempts)
                while (!cancel() && now() < until) sleep(40)
                if (stopped()) return
                if (now() >= deadline) error("beanLost")
            }
        }
    } finally {
        // Stopping mid-retry still leaves a gap. Mark the saved tail as interrupted.
        if (deadline != Long.MAX_VALUE && stopped()) gap()
        monitor.finish()
    }
}

/** Six seconds of local level metering. No writer, recognition or network. */
internal fun checkBeanMic(
    context: Context,
    code: String,
    monitor: BeanMonitor,
    cancel: () -> Boolean,
): String {
    var count = 0
    var until = SystemClock.elapsedRealtime() + 18000L
    BeanInput(context) { cancel() || count >= 96000 || SystemClock.elapsedRealtime() >= until }
        .run(code, gap = {}, monitor = monitor) { data, at ->
            if (count == 0) until = minOf(until, at + 6000L)
            count += data.size
        }
    if (cancel()) return ""
    check(count > 0) { "beanLost" }
    val stats = monitor.snapshot()
    return when {
        stats.getLong("lost") > 0 || count < 94400 -> "beanMicGap"
        stats.getInt("peak") < 15 -> "beanMicQuiet"
        else -> "beanMicOk"
    }
}
