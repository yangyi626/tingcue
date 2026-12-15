// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.ByteArrayOutputStream

/**
 * One meeting and one voice. Only the playback worker can publish a completed stream. Text is an
 * exact lookup key after approval, never a prompt candidate.
 */
internal class SessionVoice {
    private val clips = LinkedHashMap<String, ByteArray>(4, 0.75f, true)
    private var closed = false

    @Synchronized fun find(approved: String): ByteArray? = clips[approved]

    @Synchronized
    fun close() {
        closed = true
        clips.clear()
    }

    @Synchronized
    fun played(approved: String, copy: Copy) {
        if (closed) return
        val bytes = copy.audio() ?: return
        clips[approved] = bytes
        if (clips.size > 3) clips.remove(clips.keys.first())
    }

    /** Copies PCM while the ordinary player consumes the stream. No extra read or network call. */
    class Copy {
        private var data: ByteArrayOutputStream? = ByteArrayOutputStream()
        private var complete = false

        fun append(block: ByteArray, offset: Int, count: Int) {
            val current = data ?: return
            if (complete || count > PreparedVoice.maxBytes - current.size()) data = null
            else current.write(block, offset, count)
        }

        fun end() {
            complete = true
        }

        fun audio() =
            data?.takeIf { complete && it.size() >= 4800 && it.size() % 2 == 0 }?.toByteArray()
    }
}
