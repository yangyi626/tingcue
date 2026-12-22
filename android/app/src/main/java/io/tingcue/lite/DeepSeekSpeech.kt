package io.tingcue.lite

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// 24 kHz mono PCM16LE. Network reads can split a sample, even in the first packet.
internal fun pcmChunks(
    input: java.io.InputStream,
    copy: SessionVoice.Copy? = null,
    onFirstPacket: () -> Unit = {},
): Sequence<FloatArray> = readPcm(input, copy, -1L, onFirstPacket)

private fun readPcm(
    input: java.io.InputStream,
    copy: SessionVoice.Copy?,
    contentLength: Long,
    onFirstPacket: () -> Unit,
): Sequence<FloatArray> = sequence {
    val block = ByteArray(3840)
    var carry = 0
    var bytes = 0L
    var first = true
    while (true) {
        val count = input.read(block, carry, block.size - carry)
        if (count < 0) {
            if (contentLength >= 0 && bytes != contentLength) throw java.io.EOFException()
            check(carry == 0) { "voiceFailed" }
            copy?.end()
            break
        }
        bytes += count
        check(contentLength < 0 || bytes <= contentLength) { "voiceFailed" }
        copy?.append(block, carry, count)
        if (first && count > 0) {
            first = false
            onFirstPacket()
        }
        val total = carry + count
        if (total >= 2)
            yield(
                FloatArray(total / 2) { i ->
                    ((block[2 * i].toInt() and 255) or (block[2 * i + 1].toInt() shl 8)) / 32768f
                }
            )
        carry = total % 2
        if (carry == 1) block[0] = block[total - 1]
    }
}

internal class DeepSeekSpeech(
    private val attributes: AudioAttributes,
    private val stream: (String, Generation) -> okhttp3.Response,
) {
    constructor(attributes: AudioAttributes, agent: Agent) : this(attributes, agent::voice)

    private companion object {
        // A blocked network read cannot check the deadline on the playback thread.
        val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        // A busy builder must never queue an approved request behind an older track.
        val openings = ThreadPoolExecutor(0, 1, 20L, TimeUnit.SECONDS, SynchronousQueue())
    }

    // Two consecutive socket reads can outlive cancellation. Keep room for the
    // current cue, with one output owner and at most one pending (latest) cue.
    private val playback =
        ThreadPoolExecutor(3, 3, 20L, TimeUnit.SECONDS, ArrayBlockingQueue(1)).apply {
            allowCoreThreadTimeOut(true)
        }
    @Volatile private var generation = 0L
    @Volatile private var playing: AudioTrack? = null

    internal fun isPlaying() = playing != null

    private var remoteToken: Generation? = null
    private var observer: ScheduledFuture<*>? = null
    // One admission per turn, including after a replacement, stop or partial
    // output. Weak keys retain neither past turns nor the spoken text.
    private val admitted = java.util.WeakHashMap<TurnMetrics, Unit>()
    private var opening: CompletableFuture<AudioTrack?>? = null

    private fun discardOpening() {
        opening?.thenAccept { it?.release() }
        opening = null
    }

    private fun forgetOwner() {
        discardOpening()
        observer?.cancel(false)
        observer = null
        remoteToken = null
    }

    @Synchronized
    fun stop() {
        generation++
        playback.queue.clear()
        remoteToken?.cancel()
        forgetOwner()
        playing?.let {
            playing = null
            runCatching {
                it.pause()
                it.flush()
            }
        }
    }

    private fun openTrack(rate: Int): AudioTrack {
        val format =
            AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        val bytes =
            AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
            )
        check(bytes > 0) { "audioFailed" }
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bytes)
            .build()
    }

    // Construction alone writes no samples, takes no output ownership and never calls play().
    // If the speculative build fails, retain the ordinary on-demand path.
    private fun prepareTrack(rate: Int, request: Generation): CompletableFuture<AudioTrack?>? =
        try {
            CompletableFuture.supplyAsync(
                { if (request.cancelled) null else runCatching { openTrack(rate) }.getOrNull() },
                openings,
            )
        } catch (_: RejectedExecutionException) {
            null
        }

    @Synchronized
    fun speak(
        text: String,
        started: (CueOutput) -> Unit,
        onAudioReady: (Long, Long) -> Unit = { _, _ -> },
        metrics: TurnMetrics? = null,
        expiresAt: Long = Long.MAX_VALUE,
        prepared: PreparedVoice.Clip? = null,
        session: SessionVoice? = null,
        replyAudio: ReplyAudio? = null,
        pickup: ((Generation, Long) -> PreparedVoice.Clip?)? = null,
        authorized: () -> Boolean = { true },
        offer: PreparedVoice.Line? = prepared?.line,
        claimPlayback: () -> Boolean = { true },
        finished: (String?) -> Unit,
    ) {
        // A second delivery of this exact turn is not a new speaking opportunity.
        // A replay request on a later turn (or an explicit preview) still works.
        if (metrics != null && admitted.containsKey(metrics)) return
        // An obsolete dispatch has no right to interrupt the current output.
        if (!authorized()) return
        if (
            SystemClock.elapsedRealtime() >= expiresAt ||
                (offer != null && (!offer.validFor(metrics) || offer.answer != text)) ||
                (prepared != null && prepared.line !== offer)
        ) {
            finished("expired")
            return
        }
        if (metrics != null) admitted[metrics] = Unit
        stop()
        val token = generation
        fun active() = token == generation && authorized()
        val request = Generation()
        remoteToken = request
        val submitted = SystemClock.elapsedRealtime()
        // Called with the output lock. Revoke ownership before notifying the caller.
        // A cancelled read may return much later and must not finish the turn twice.
        fun expire() {
            if (remoteToken !== request) return
            val notify = active()
            stop()
            if (notify) finished("expired")
        }
        // Cancellation must reach a blocked read even before the first packet.
        observer =
            deadlines.scheduleWithFixedDelay(
                {
                    synchronized(this) {
                        if (
                            remoteToken === request &&
                                playing == null &&
                                (!active() ||
                                    offer?.withdrawn == true ||
                                    SystemClock.elapsedRealtime() >= expiresAt)
                        )
                            expire()
                    }
                },
                minOf(16L, (expiresAt - submitted).coerceAtLeast(0L)),
                16L,
                TimeUnit.MILLISECONDS,
            )
        playback.execute {
            var track: AudioTrack? = null
            var response: okhttp3.Response? = null
            var ready = prepared?.takeIf { it.line.answer == text }
            fun withdrawn() = offer?.withdrawn == true || ready?.line?.withdrawn == true
            fun checkPending() {
                if (withdrawn() || SystemClock.elapsedRealtime() >= expiresAt) request.cancel()
                check(!request.cancelled) { "expired" }
            }
            fun complete(error: String?, copy: SessionVoice.Copy? = null) {
                synchronized(this) {
                    if (!active() || remoteToken !== request) return
                    if (withdrawn()) return expire()
                    if (copy != null) session?.played(text, copy)
                    forgetOwner()
                    finished(error)
                }
            }
            try {
                if (!active()) return@execute
                checkPending()
                val rate = 24000
                val prior = if (ready == null) session?.find(text) else null
                val bundled = if (ready == null && prior == null) replyAudio?.audio(text) else null
                if (ready == null && prior == null && bundled == null)
                    ready =
                        pickup?.invoke(request, minOf(expiresAt, submitted + 100L))?.also {
                            if (
                                !it.line.validFor(metrics) ||
                                    it.line.answer != text ||
                                    (offer != null && it.line !== offer)
                            )
                                request.cancel()
                        }
                if (!active()) return@execute
                checkPending()
                val copy =
                    if (session != null && prior == null && ready == null && bundled == null)
                        SessionVoice.Copy()
                    else null
                val chunks =
                    if (ready != null) {
                        metrics?.mark(TurnStep.PREPARED_VOICE)
                        pcmChunks(checkNotNull(ready).bytes.inputStream()).iterator()
                    } else if (prior != null) {
                        metrics?.mark(TurnStep.SESSION_VOICE)
                        pcmChunks(prior.inputStream()).iterator()
                    } else if (bundled != null) {
                        metrics?.mark(TurnStep.BUNDLED_VOICE)
                        pcmChunks(bundled.inputStream()).iterator()
                    } else {
                        synchronized(this) {
                            if (!active()) return@execute
                            checkPending()
                            opening = prepareTrack(rate, request)
                            metrics?.request(TurnStage.TTS, request.timing)
                        }
                        response = stream(text, request)
                        val body = checkNotNull(response.body)
                        readPcm(body.byteStream(), copy, body.contentLength()) {
                                metrics?.mark(TurnStep.FIRST_PACKET)
                            }
                            .iterator()
                    }
                var initial: FloatArray
                var onset: Int
                do {
                    if (!active()) return@execute
                    checkPending()
                    check(chunks.hasNext()) { "voiceFailed" }
                    initial = chunks.next()
                    onset = initial.indexOfFirst { kotlin.math.abs(it) > 0.001f }
                } while (onset < 0)
                val pending =
                    synchronized(this) {
                        if (!active()) return@execute
                        checkPending()
                        onAudioReady(submitted, SystemClock.elapsedRealtime())
                        checkPending()
                        opening.also { opening = null }
                    }
                val skip = (onset - rate / 40).coerceAtLeast(0)
                val sink = pending?.get() ?: openTrack(rate)
                track = sink
                var frames = 0
                var announced = false
                // A network read can block just after the first write. Check the
                // non-silent frame independently until it plays or the cue expires.
                // Called under the same lock as stop, replacement and release.
                fun observe() {
                    if (request.cancelled || playing !== sink) return
                    val expired = !announced && SystemClock.elapsedRealtime() >= expiresAt
                    if (!active() || withdrawn() || expired) {
                        if (expired) metrics?.mark(TurnStep.START_EXPIRED)
                        expire()
                    } else if (!announced && sink.playbackHeadPosition > onset - skip) {
                        // Continue checking revocation while the next read is blocked.
                        announced = true
                        val route = runCatching { sink.routedDevice?.type }.getOrNull()
                        started(
                            when (route) {
                                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                                AudioDeviceInfo.TYPE_BLE_HEADSET,
                                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                                AudioDeviceInfo.TYPE_HEARING_AID -> CueOutput.BLUETOOTH
                                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CueOutput.SPEAKER
                                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                                AudioDeviceInfo.TYPE_WIRED_HEADSET -> CueOutput.WIRED
                                AudioDeviceInfo.TYPE_USB_DEVICE,
                                AudioDeviceInfo.TYPE_USB_HEADSET -> CueOutput.USB
                                null -> CueOutput.UNKNOWN
                                else -> CueOutput.OTHER
                            }
                        )
                    }
                }
                fun checkPlayback() {
                    synchronized(this) {
                        observe()
                        check(!request.cancelled) { "expired" }
                    }
                }
                synchronized(this) {
                    if (!active()) return@execute
                    checkPending()
                    // Shared by fresh, prepared and pending renders. Polling active() must
                    // never consume this single-use permission.
                    check(claimPlayback() && active()) { "expired" }
                    // Prime only with the PCM already in hand. Keep Android's normal start
                    // threshold. A short write is resumed at its exact sample offset below.
                    frames =
                        sink.write(
                            initial,
                            skip,
                            initial.size - skip,
                            AudioTrack.WRITE_NON_BLOCKING,
                        )
                    check(frames >= 0) { "audioFailed" }
                    if (frames > 0) metrics?.mark(TurnStep.FIRST_WRITE)
                    if (!active()) return@execute
                    checkPending()
                    observer?.cancel(false)
                    playing = sink
                    sink.play()
                    observer =
                        deadlines.scheduleWithFixedDelay(
                            { synchronized(this) { observe() } },
                            8,
                            8,
                            TimeUnit.MILLISECONDS,
                        )
                }
                var samples = initial
                var offset = skip + frames
                while (true) {
                    if (!active()) return@execute
                    checkPlayback()
                    var progress = SystemClock.elapsedRealtime()
                    while (offset < samples.size && active()) {
                        val n =
                            synchronized(this) {
                                checkPlayback()
                                sink.write(
                                    samples,
                                    offset,
                                    minOf(rate / 50, samples.size - offset),
                                    AudioTrack.WRITE_NON_BLOCKING,
                                )
                            }
                        check(n >= 0) { "audioFailed" }
                        if (n == 0) {
                            check(SystemClock.elapsedRealtime() - progress < 2000) { "audioFailed" }
                            Thread.sleep(5)
                        } else {
                            if (frames == 0) metrics?.mark(TurnStep.FIRST_WRITE)
                            frames += n
                            offset += n
                            progress = SystemClock.elapsedRealtime()
                        }
                    }
                    if (!active()) return@execute
                    checkPlayback()
                    val more = chunks.hasNext()
                    checkPlayback()
                    if (!more) break
                    samples = chunks.next()
                    offset = 0
                }
                if (!active()) return@execute
                check(frames > 0) { "voiceFailed" }
                val deadline =
                    SystemClock.elapsedRealtime() +
                        2500 +
                        (frames - sink.playbackHeadPosition).coerceAtLeast(0) * 1000L / rate
                while (sink.playbackHeadPosition < frames && active()) {
                    checkPlayback()
                    check(SystemClock.elapsedRealtime() < deadline) { "audioFailed" }
                    Thread.sleep(8)
                }
                if (active()) {
                    checkPlayback()
                    check(announced) { "audioFailed" }
                    complete(null, copy)
                }
            } catch (e: Exception) {
                if (active()) {
                    if (request.cancelled) {
                        complete("expired")
                        return@execute
                    }
                    val device =
                        e.message != "noKey" &&
                            (e.message == "audioFailed" ||
                                (e is IllegalStateException && e.message != "voiceFailed") ||
                                e is IllegalArgumentException)
                    val stage = if (device) TurnStage.PLAYBACK else TurnStage.TTS
                    metrics?.failed(stage, e)
                    complete(
                        when (failureReason(stage, e)) {
                            "DEVICE" -> "audioFailed"
                            "AUTH" -> if (e.message == "noKey") "noKey" else "keyDenied"
                            "BALANCE" -> "balance"
                            "RATE_LIMIT" -> "busy"
                            "NETWORK",
                            "TIMEOUT" -> "voiceNetwork"
                            else -> "voiceFailed"
                        }
                    )
                }
            } finally {
                synchronized(this) {
                    if (remoteToken === request) forgetOwner()
                    if (playing === track) playing = null
                }
                track?.let {
                    runCatching {
                        it.pause()
                        it.flush()
                    }
                    it.release()
                }
                response?.close()
            }
        }
    }
}
