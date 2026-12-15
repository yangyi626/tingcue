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
        player = null
        ready = false
        id = null
        seek = 0
        segments = emptyList()
    }

    fun play(meeting: String, parts: List<AudioPart>, ms: Long) {
        stop()
        val i = parts.indexOfFirst { ms * 16 < it.start + it.count }
        require(ms >= 0 && i >= 0) { "recordingFailed" }
        id = meeting
        segments = parts
        open(i, ms)
    }

    private fun open(i: Int, time: Long) {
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
                                ready = true
                                p.start()
                            }
                        }
                        p.seekTo(offset, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        ready = true
                        p.start()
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
