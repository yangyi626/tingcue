package io.tingcue.lite

import android.media.AudioAttributes
import android.media.MediaPlayer

/** Owned by the activity. All controls and MediaPlayer callbacks run on the main thread. */
internal class RecordingPlayback(private val error: () -> Unit) {
    private var player: MediaPlayer? = null
    private var segments = emptyList<AudioPart>()
    private var index = 0
    private var ready = false
    private var seek = 0L
    var id: String? = null
        private set

    fun state() =
        obj(
            "id" to id,
            "position" to
                if (ready) {
                    // Codec delay and the final flush may extend playback past
                    // a segment's source length. Do not jump backwards at a cut.
                    val part = segments[index]
                    (part.start / 16 + (player?.currentPosition ?: 0)).coerceIn(
                        part.start / 16,
                        (part.start + part.count) / 16,
                    )
                } else seek,
        )

    fun stop() {
        player?.release()
        valid = { true }
        player = null
        ready = false
        id = null
        seek = 0
        segments = emptyList()
    }

    private var until = Long.MAX_VALUE
    private var valid: () -> Boolean = { true }

    fun play(
        meeting: String,
        parts: List<AudioPart>,
        ms: Long,
        endMs: Long = Long.MAX_VALUE,
        authorized: () -> Boolean = { true },
    ) {
        stop()
        val i = parts.indexOfFirst { ms * 16 < it.start + it.count }
        require(ms >= 0 && i >= 0) { "recordingFailed" }
        if (ms >= endMs || !authorized()) return
        until = endMs
        valid = authorized
        id = meeting
        segments = parts
        open(i, ms)
    }

    private fun begin(p: MediaPlayer) {
        val offset = segments[index].start / 16
        if (!valid() || offset + p.currentPosition >= until) return stop()
        ready = true
        p.start()
        if (until == Long.MAX_VALUE) return
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        fun checkRange() {
            if (player !== p) return
            val left = until - offset - p.currentPosition
            if (left <= 0 || !valid()) stop()
            else main.postDelayed({ checkRange() }, minOf(20L, left))
        }
        checkRange()
    }

    private fun open(i: Int, time: Long) {
        if (time >= until || !valid()) return stop()
        player?.release()
        ready = false
        index = i
        seek = time
        val p = MediaPlayer()
        player = p
        try {
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            p.setDataSource(segments[i].file.path)
            p.setOnErrorListener { _, _, _ ->
                if (player === p) {
                    stop()
                    error()
                }
                true
            }
            p.setOnCompletionListener {
                if (player === p) {
                    if (i + 1 < segments.size) open(i + 1, segments[i + 1].start / 16) else stop()
                }
            }
            p.setOnPreparedListener {
                if (player === p) {
                    val offset = time - segments[i].start / 16
                    if (offset > 0) {
                        p.setOnSeekCompleteListener {
                            if (player === p) {
                                begin(p)
                            }
                        }
                        p.seekTo(offset, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        begin(p)
                    }
                }
            }
            p.prepareAsync()
        } catch (_: Exception) {
            stop()
            error()
        }
    }
}
