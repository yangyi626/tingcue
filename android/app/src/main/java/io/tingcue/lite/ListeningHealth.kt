package io.tingcue.lite

/** One microphone writer, one decoder writer. No samples or utterances retained. */
internal class ListeningHealth {
    @Volatile private var lastFrameAt = 0L
    @Volatile private var zeroRun = 0L
    @Volatile private var longestZero = 0L
    @Volatile private var received = 0L
    @Volatile private var decoded = 0L
    @Volatile private var voiceEnd = -1L
    @Volatile private var speech = 0L

    fun read(total: Long, silent: Long, now: Long) {
        received = total
        zeroRun = silent
        if (silent > longestZero) longestZero = silent
        lastFrameAt = now
    }

    fun frame(end: Long, count: Int, voiced: Boolean) {
        if (voiced) {
            speech += count
            voiceEnd = end
        }
        decoded = end
    }

    fun state(now: Long): String =
        when {
            received == 0L -> "STARTING"
            now - lastFrameAt > 2500 -> "NO_FRAMES"
            zeroRun >= 3L * recordingRate -> "ZERO"
            received - decoded > 2L * recordingRate -> "BEHIND"
            voiceEnd >= 0 && decoded - voiceEnd < recordingRate -> "SPEECH"
            else -> "LISTENING"
        }

    fun metrics() =
        obj(
            "speechMs" to speech / 16,
            "lastSpeechMs" to voiceEnd.takeIf { it >= 0 }?.div(16),
            "decodedThroughMs" to decoded / 16,
            "longestZeroMs" to longestZero / 16,
        )
}
