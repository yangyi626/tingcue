// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.SharedPreferences
import kotlin.math.log10
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/** PCM before AAC. Fixed memory, 20 ms windows, independent of input chunk boundaries. */
internal class RecordingQuality {
    private val histogram = LongArray(97)
    private var energy = 0L
    private var count = 0L
    private var clipped = 0L
    private var quiet = 0L
    private var window = 0
    private var power = 0L

    fun add(pcm: ShortArray, length: Int = pcm.size) {
        require(length in 0..pcm.size)
        for (i in 0 until length) {
            val s = pcm[i].toInt()
            if (s >= 32760 || s <= -32760) clipped++
            power += s * s
            if (++window == 320) {
                val level = db(power, window.toLong())
                histogram[level + 96]++
                if (level <= -55) quiet += window
                energy += power
                power = 0
                window = 0
            }
        }
        count += length
    }

    private fun db(sum: Long, samples: Long): Int =
        if (sum == 0L) -96
        else (10 * log10(sum.toDouble() / samples / 1073741824.0)).roundToInt().coerceIn(-96, 0)

    fun report(): JSONObject {
        val windows = count / 320
        val floor =
            if (windows < 50) null
            else {
                var left = (windows + 9) / 10
                histogram.indexOfFirst {
                    left -= it
                    left <= 0
                } - 96
            }
        val tail = if (window > 0 && db(power, window.toLong()) <= -55) window else 0
        return obj(
            "samples" to count,
            "rms" to if (count == 0L) null else db(energy + power, count),
            "floor" to floor,
            "quiet" to quiet + tail,
            "clipped" to clipped,
        )
    }
}

/**
 * Private, bounded diagnostics. Never persist PCM, waveforms, device identifiers or exception text.
 */
internal class BeanHistory(private val prefs: SharedPreferences) {
    private val key = "beanChecksV1"

    fun read(): JSONArray =
        runCatching { JSONArray(prefs.getString(key, "[]")) }.getOrElse { JSONArray() }

    fun clear() = prefs.edit().remove(key).apply()

    fun save(monitor: BeanMonitor, result: String) {
        val mode = monitor.snapshot().getString("mode")
        if (mode !in setOf("mic", "tone") || result.isBlank()) return
        val previous = read()
        val item =
            obj(
                "time" to System.currentTimeMillis(),
                "mode" to mode,
                "result" to
                    when (result) {
                        "beanOk",
                        "beanMicOk" -> "ok"
                        "beanWeak",
                        "beanMicGap" -> "gap"
                        "beanMicQuiet" -> "quiet"
                        else -> "failed"
                    },
                "link" to monitor.report(),
                "audio" to if (mode == "mic") monitor.micReport() else null,
            )
        val list = JSONArray().put(item)
        for (i in 0 until minOf(9, previous.length())) previous.optJSONObject(i)?.let {
            list.put(it)
        }
        prefs.edit().putString(key, list.toString()).apply()
    }
}
