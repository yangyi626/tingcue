// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import android.os.SystemClock
import kotlin.math.log10
import kotlin.math.roundToInt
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
    private var meter = RecordingQuality()
    private var signalSum = 0L
    private var signalCount = 0
    private var weakest: Int? = null
    private var outages = 0
    private var lastAudioAt = -1L
    private var offline = false
    private var longest = 0L
    private var gaps = JSONArray()
    private var gapCount = 0
    private var repair = false
    private var repairs = JSONArray()
    private var restored = 0
    private var restoredSamples = 0
    private var repairCount = 0
    private var remaining = 0
    private var unknownTail = false

    @Synchronized
    fun repairFrame(missing: Int, replay: Boolean, rssi: Int?, signalAt: Long, at: Long) {
        repair = true
        frame(0, rssi, signalAt, 1, at)
        if (replay) received--
        lost += missing
    }

    @Synchronized
    fun repaired(sample: Long, frame: Int, valid: Int = 320) {
        restoredSamples += valid
        restored++
        val last = repairs.optJSONObject(repairs.length() - 1)
        if (last != null && last.getLong("end") == sample && last.getInt("next") == frame) {
            last.put("end", sample + valid).put("next", frame + 1)
        } else {
            repairCount++
            if (repairs.length() >= 128) return
            repairs.put(
                obj(
                    "sample" to sample,
                    "end" to sample + valid,
                    "first" to frame,
                    "next" to frame + 1,
                )
            )
        }
    }

    @Synchronized
    fun unrecovered(sample: Long, count: Int?) {
        if (count == null) unknownTail = true else remaining += count
        gapCount++
        if (gaps.length() < 128)
            gaps.put(
                obj(
                    "sample" to sample,
                    "kind" to if (count == null) "outage" else "loss",
                    "ms" to count?.times(20),
                )
            )
    }

    @Synchronized
    fun disconnected() {
        if (!offline && received > 0) {
            offline = true
            outages++
        }
    }

    // Positions are on the saved (gapless) PCM timeline, not wall time.
    private fun mark(kind: String, ms: Long?) {
        gapCount++
        if (gaps.length() < 128)
            gaps.put(obj("sample" to received * 320, "kind" to kind, "ms" to ms))
    }

    @Synchronized
    fun report() =
        obj(
            "received" to received,
            "lost" to lost,
            "retries" to retries,
            "outages" to outages,
            "longestMs" to longest,
            "gapCount" to gapCount,
            "repair" to repair,
            "restored" to restored,
            "restoredSamples" to restoredSamples,
            "repairCount" to repairCount,
            "pending" to (lost - restored - remaining).coerceAtLeast(0),
            "spans" to JSONArray(repairs.toString()),
            "remaining" to remaining,
            "unknownTail" to unknownTail,
            "gaps" to JSONArray(gaps.toString()),
            "rssi" to
                if (signalCount > 0) (signalSum.toDouble() / signalCount).roundToInt() else null,
            "weakest" to weakest,
        )

    @Synchronized fun micReport() = meter.report()

    @Synchronized
    fun begin(kind: String) {
        meter = RecordingQuality()
        signalSum = 0L
        signalCount = 0
        signalAt = -1L
        weakest = null
        outages = 0
        lastAudioAt = -1L
        offline = false
        longest = 0L
        gapCount = 0
        repair = false
        restored = 0
        restoredSamples = 0
        repairCount = 0
        repairs = JSONArray()
        remaining = 0
        unknownTail = false
        gaps = JSONArray()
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
    fun frame(missing: Long, rssi: Int?, at: Long, source: Int, audioAt: Long = at) {
        if (offline) {
            val elapsed = (audioAt - lastAudioAt).coerceAtLeast(0L)
            if (!repair) mark("outage", elapsed)
            longest = maxOf(longest, elapsed)
            offline = false
        }
        if (missing > 0) mark("loss", missing * 20L)
        if (rssi != null && at != signalAt && audioAt - at in 0L..6500L) {
            signalSum += rssi
            signalCount++
            weakest = minOf(weakest ?: rssi, rssi)
        }
        lastAudioAt = audioAt
        state = "streaming"
        capability = source
        received++
        lost += missing
        signal = rssi
        if (rssi != null && audioAt - at in 0L..6500L) signalAt = at
    }

    @Synchronized
    fun level(samples: ShortArray) {
        if (mode == "mic") meter.add(samples)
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
        if (offline) {
            if (!repair) mark("outage", null)
            offline = false
        }
        result = code
        state = "idle"
    }

    @Synchronized
    fun snapshot(now: Long = SystemClock.elapsedRealtime()) =
        obj(
            "state" to state,
            "repair" to repair,
            "restored" to restored,
            "restoredSamples" to restoredSamples,
            "repairCount" to repairCount,
            "pending" to (lost - restored - remaining).coerceAtLeast(0),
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
                if (verified && !stopped()) monitor.disconnected()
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
