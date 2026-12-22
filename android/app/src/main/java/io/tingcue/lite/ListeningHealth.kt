package io.tingcue.lite

internal enum class InputPolicy {
    MUTED,
    SILENCED,
    ACTIVE,
    NO_CONFIG,
    UNKNOWN,
}

internal data class QuietSpan(val sample: Long, val end: Long, val zero: Boolean)

/** One microphone writer, one decoder writer. No samples or utterances retained. */
internal class ListeningHealth {
    @Volatile var clock: StartupClock.Evidence? = null
    @Volatile var transcript: TranscriptLoad? = null
    @Volatile private var maxDecoderLag = 0L
    @Volatile private var bufferedSamples = 0L

    fun buffered(count: Int) {
        bufferedSamples += count
    }

    private var policy: InputPolicy? = null
    @Volatile private var longestPolicy: InputPolicy? = null

    // Keep each sustained digital flatline, including shorter ones during the restart
    // cooldown. One interval per >=3 s, never PCM. Faint room noise is diagnostic only.
    private val zeros = mutableListOf<QuietSpan>()

    // After joining the reader, intersect with the prefix actually saved by the writer.
    fun bookmarks(saved: Long): List<QuietSpan> {
        val spans = mutableListOf<QuietSpan>()
        fun add(start: Long, end: Long, zero: Boolean) {
            val stop = minOf(saved, end)
            if (stop - start >= 3L * recordingRate) spans.add(QuietSpan(start, stop, zero))
        }
        for (span in zeros) add(span.sample, span.end, true)
        if (zeroRun > 0) add(received - zeroRun, received, true)
        val faintEnd = minOf(saved, faintStart + longestFaint)
        if (spans.none { it.sample < faintEnd && faintStart < it.end })
            add(faintStart, faintEnd, false)
        return spans.sortedBy { it.sample }
    }

    @Volatile private var openedAt = -1L
    @Volatile private var firstFrameMs = -1L
    @Volatile private var firstSignalMs = -1L
    @Volatile private var firstLevelMs = -1L
    @Volatile private var awaitingInput = true

    fun reopened() {
        awaitingInput = true
        // A new recorder may be subject to a different Android input policy.
        policy = null
    }

    fun opened(now: Long) {
        openedAt = now
    }

    @Volatile private var lastFrameAt = -1L
    @Volatile private var zeroRuns = 0
    @Volatile private var readStalls = 0
    @Volatile private var overloadedSamples = 0L
    @Volatile private var firstOverload = -1L
    @Volatile private var zeroRun = 0L
    @Volatile private var longestZero = 0L
    @Volatile private var longestStart = 0L
    @Volatile private var longestReadWait = 0L
    @Volatile private var longestReadAt = 0L
    @Volatile private var faintRun = 0L
    @Volatile private var longestFaint = 0L
    @Volatile private var faintStart = 0L
    @Volatile private var received = 0L
    @Volatile private var decoded = 0L
    @Volatile private var voiceEnd = -1L
    @Volatile private var speech = 0L
    @Volatile private var ignoredFaint = 0

    fun ignoredFaintTurn() {
        ignoredFaint++
    }

    fun read(
        total: Long,
        silent: Long,
        now: Long,
        nearSilent: Boolean = false,
        overloaded: Boolean = false,
        inspect: (() -> InputPolicy)? = null,
    ) {
        if (overloaded) {
            if (firstOverload < 0) firstOverload = received
            overloadedSamples += total - received
        }
        faintRun = if (nearSilent || silent > 0L) faintRun + total - received else 0L
        if (faintRun == 0L) policy = null
        if (faintRun >= 3L * recordingRate && policy == null && inspect != null) {
            // Once per run, even if the compatibility layer denies this call.
            policy =
                try {
                    inspect()
                } catch (_: RuntimeException) {
                    InputPolicy.UNKNOWN
                }
        }
        if (faintRun > longestFaint) {
            longestPolicy = policy
            longestFaint = faintRun
            faintStart = total - faintRun
        }
        if (openedAt >= 0L) {
            if (silent == 0L && !nearSilent && !overloaded) {
                if (firstLevelMs < 0L) firstLevelMs = now - openedAt
                awaitingInput = false
            }
            if (firstFrameMs < 0L) firstFrameMs = now - openedAt
            if (firstSignalMs < 0L && silent == 0L) firstSignalMs = now - openedAt
        }
        if (lastFrameAt >= 0L) {
            val wait = now - lastFrameAt
            if (wait > MicPump.stallMs) readStalls++
            if (wait > longestReadWait) {
                longestReadWait = wait
                longestReadAt = received
            }
        }
        if (zeroRun >= 3L * recordingRate && silent == 0L)
            zeros.add(QuietSpan(received - zeroRun, received, true))
        received = total
        maxDecoderLag = maxOf(maxDecoderLag, total - decoded)
        if (zeroRun < 3L * recordingRate && silent >= 3L * recordingRate) zeroRuns++
        zeroRun = silent
        if (silent > longestZero) {
            longestZero = silent
            longestStart = (total - silent).coerceAtLeast(0L)
        }
        lastFrameAt = now
    }

    fun frame(end: Long, count: Int, voiced: Boolean) {
        if (voiced) {
            speech += count
            voiceEnd = end
        }
        decoded = end
    }

    // A non-zero frame can be only converter noise. Do not classify
    // partially observed sessions or a quiet ending as a faint session.
    fun faintOnly(total: Long?) = received > 0L && received == total && faintRun == received

    fun state(now: Long): String =
        when {
            received == 0L && openedAt >= 0L && now - openedAt > MicPump.stallMs -> "NO_FRAMES"
            received == 0L -> "STARTING"
            now - lastFrameAt > MicPump.stallMs -> "NO_FRAMES"
            zeroRun >= 3L * recordingRate -> "ZERO"
            openedAt >= 0 && awaitingInput ->
                if (faintRun < 3L * recordingRate) "STARTING" else "FAINT"
            received - decoded > 2L * recordingRate || transcript?.behind(now) == true -> "BEHIND"
            voiceEnd >= 0 && decoded - voiceEnd < recordingRate -> "SPEECH"
            faintRun >= 3L * recordingRate -> "FAINT"
            else -> "LISTENING"
        }

    fun metrics() =
        obj(
            "startupClock" to clock?.status,
            "beforeRestartSamples" to bufferedSamples.takeIf { it > 0 },
            "firstFrameMs" to firstFrameMs.takeIf { it >= 0 },
            "firstSignalMs" to firstSignalMs.takeIf { it >= 0 },
            "firstLevelMs" to firstLevelMs.takeIf { it >= 0 },
            "speechMs" to speech / 16,
            "ignoredFaintTurns" to ignoredFaint,
            "lastSpeechMs" to voiceEnd.takeIf { it >= 0 }?.div(16),
            "decodedThroughMs" to decoded / 16,
            "maxDecoderLagMs" to maxDecoderLag / 16,
            "maxPendingTurns" to transcript?.peak,
            "longestTranscriptWaitMs" to transcript?.longestMs,
            "zeroRunsAtLeast3s" to zeroRuns,
            "readStalls" to readStalls,
            "overloadedMs" to overloadedSamples / 16,
            "firstOverloadMs" to firstOverload.takeIf { it >= 0L }?.div(16),
            "longestZeroMs" to longestZero / 16,
            "longestZeroStartMs" to longestStart / 16,
            "faintPolicy" to longestPolicy?.name,
            "longestFaintMs" to longestFaint / 16,
            "longestFaintStartMs" to faintStart / 16,
            "endingZeroMs" to zeroRun / 16,
            "longestReadWaitMs" to longestReadWait,
            "readWaitOffsetMs" to longestReadAt / 16,
        )
}
