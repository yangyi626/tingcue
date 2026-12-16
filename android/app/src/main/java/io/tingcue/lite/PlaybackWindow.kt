// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Main-thread only. Match actual playout rather than all past suggestions. */
internal class PlaybackWindow {
    private var phrase = ""
    private var start = 0L
    private var stop = 0L

    fun started(text: String, at: Long) {
        phrase = text
        start = at
        stop = Long.MAX_VALUE
    }

    fun finished(at: Long) {
        if (stop == Long.MAX_VALUE) stop = at + 450
    }

    fun overlapping(begin: Long, end: Long): String =
        if (end >= start && begin <= stop) phrase else ""

    companion object {
        fun isEcho(candidate: String, playback: String): Boolean {
            if (playback.isEmpty()) return false
            // Retain decimal points, negatives, units, names and word boundaries.
            fun key(s: String) =
                s.lowercase()
                    .trim()
                    .trimEnd('?', '!', '.', '。', '！', '？')
                    .replace("，", "")
                    .replace(Regex(",\\s+"), " ")
            val words = key(candidate)
            return words.length >= 6 && words == key(playback)
        }
    }
}
