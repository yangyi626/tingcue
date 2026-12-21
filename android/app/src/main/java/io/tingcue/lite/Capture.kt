package io.tingcue.lite

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread
import kotlin.math.sqrt

interface CaptureEvents {
    fun checkpoint(total: Long) {}

    fun inputSummary(total: Long, zeroSamples: Long) {}

    fun inputReopened(reason: InputRecovery, samplesRead: Long, silentSamples: Long = 0) {}

    fun signalAfterReopen(sample: Long, waitMs: Long) {}

    fun decoderGap(start: Long, count: Long) {}

    fun ready()

    fun onset()

    fun sustainedSpeech() {}

    fun fragment(end: Long, pcm: ByteArray, range: LongRange) = final(end, true, pcm, range)

    fun final(end: Long, continued: Boolean, pcm: ByteArray, range: LongRange)
}

private const val inputFloor = 16

/** Decoder-local. A single onset, pre-roll and VAD hangover must not cancel a cue. */
internal class SpeechRun {
    private var spoken = 0
    private var gap = 0
    private var reported = false

    fun frame(samples: Int, voiced: Boolean, rms: Double): Boolean {
        if (reported) return false
        if (!voiced || rms * 32768 <= inputFloor) {
            gap += samples
            if (gap >= recordingRate / 5) spoken = 0
            return false
        }
        gap = 0
        spoken += samples
        reported = spoken >= 800 * 16
        return reported
    }
}

/**
 * Some HALs return digital zeros from startup or after abrupt signal loss. A quiet room, gradual
 * fade, mic privacy switch or ordinary brief pause must not loop.
 */
internal class InputWatchdog(var clock: StartupClock? = null) {
    private val interruptions = DigitalBreaks()

    // Normal room sound must stop within 400 ms. A converter floor
    // that never exceeded 16 PCM units gets a slightly wider window.
    // Neither a quiet room nor starting in digital silence is sufficient.
    private var faintSamples = 0
    private var roomSamples = 0
    private var minRoomPeak = Int.MAX_VALUE
    private var maxRoomPeak = 0
    private var startupCandidate = true

    private fun observeStartup(frame: ShortArray, count: Int, peak: Int) {
        if (!startupCandidate) return
        val window = if (roomSamples == 0 && peak <= inputFloor) 640L else 400L
        if (total > window * 16 || zeroSamples > 640 || peak > 1024) {
            startupCandidate = false
            return
        }
        if (zeroSamples > 0 && (peak > inputFloor || roomSamples > 0)) {
            startupCandidate = false
            return
        }
        if (peak <= inputFloor && roomSamples == 0) {
            var pos = false
            var neg = false
            for (i in 0 until count) {
                if (frame[i] >= 3) pos = true
                if (frame[i] <= -3) neg = true
            }
            if (pos && neg) faintSamples += count
            return
        }
        minRoomPeak = minOf(minRoomPeak, peak)
        maxRoomPeak = maxOf(maxRoomPeak, peak)
        var positive = false
        var negative = false
        for (i in 0 until count) {
            if (frame[i] > inputFloor) positive = true
            if (frame[i] < -inputFloor) negative = true
        }
        if (!positive || !negative || minRoomPeak * 2 < maxRoomPeak) startupCandidate = false
        roomSamples += count
    }

    var total = 0L
        private set

    // Wall-clock jumps and empty reads never advance the usage checkpoint.
    fun checkpointDue(count: Int): Boolean =
        total == count.toLong() ||
            total / (recordingRate / 2) != (total - count) / (recordingRate / 2)

    var zeroSamples = 0L
        private set

    private var startupChecked = false
    private var startupSignalNeeded = 0
    private var startupRetry = false
    private var probeAfterOpen: Long? = null
    private var probeUntil = Long.MAX_VALUE
    private var strong = false
    var silentSamples = 0L
        private set

    private var checkedRun = false
    private var retryAt = 0L
    private var afterPlayback = 0L
    private var checkPermissionAt = 0L
    var nearSilent = false
        private set

    var overloaded = false
        private set

    fun shouldRestart(
        frame: ShortArray,
        count: Int,
        now: Long,
        playing: Boolean = false,
        buffered: () -> Boolean = { false },
        muted: () -> Boolean,
    ): Boolean {
        interruptions.read(frame, count)
        var peak = 0
        var energy = 0L
        var crossings = 0
        for (i in 0 until count) {
            val sample = frame[i].toInt()
            peak = maxOf(peak, kotlin.math.abs(sample))
            energy += sample.toLong() * sample
            if (i > 0 && (sample xor frame[i - 1].toInt()) < 0) crossings++
        }
        // Some virtual inputs resume with near-full-scale, rapidly alternating
        // samples. A loud corrupt stream is not proof of a successful recovery.
        // Never change, discard or restart on this heuristic.
        overloaded = count >= 320 && energy >= 24000L * 24000 * count && crossings * 4 >= count
        // Diagnostic only. Quiet real speech still takes the unmodified audio path.
        nearSilent = peak <= inputFloor
        total += count
        clock?.observe(total, nearSilent)
        if (peak == 0) zeroSamples += count
        if (playing) afterPlayback = now + 1000L
        if (now > probeUntil) probeAfterOpen = null
        if (peak != 0) {
            if (startupSignalNeeded > 0 && !nearSilent && !overloaded && now >= afterPlayback) {
                startupSignalNeeded = (startupSignalNeeded - count).coerceAtLeast(0)
            }
            observeStartup(frame, count, peak)
            if (probeAfterOpen?.let { total - zeroSamples - it >= recordingRate } == true)
                probeAfterOpen = null
            strong = peak >= 512
            silentSamples = 0
            checkPermissionAt = 0L
            checkedRun = false
            return false
        }
        silentSamples += count
        // Some drivers deliver a few noisy frames before getting stuck. Compare
        // the uninterrupted zero run and nonzero duration, not just the first frame.
        val briefDrop =
            startupCandidate &&
                (roomSamples >= 120 * 16 || (roomSamples == 0 && faintSamples >= 120 * 16)) &&
                // A gated quiet lead-in can stay at zero past 1.3 s. Give the
                // converter floor an extra 240 ms to avoid cutting an intact
                // first question. Keep the room-signal recovery deadline.
                silentSamples >= (if (roomSamples == 0) 1440L else 1200L) * 16 &&
                now >= afterPlayback
        val startupStall =
            !startupChecked &&
                total - zeroSamples < recordingRate &&
                (briefDrop || silentSamples >= 3L * recordingRate)
        // A recorder reopened at startup or after an abrupt mid-session loss
        // can return a brief burst followed by another flatline. Require a NEW
        // zero run, never loop on continuous silence. A second of input disarms it.
        val burst = probeAfterOpen?.let { total - zeroSamples - it }
        val secondStall = burst != null && burst > 0 && silentSamples >= 3L * recordingRate
        if (burst != null && !secondStall) return false
        // A noise gate can cut a healthy final syllable straight to exact zero.
        // After a second of signal, allow ordinary pauses between speakers.
        // Keep fast recovery for a driver that only emitted a startup burst.
        val established = total - zeroSamples >= recordingRate
        val lossThreshold = if (established) 6L else 2L
        // Two hard gaps followed by a third sustained loss are different
        // from a single gated pause. Keep permission and retry limits below.
        val brokenStream = interruptions.flatline && silentSamples >= 600L * 16
        val abruptLoss = brokenStream || (strong && silentSamples >= lossThreshold * recordingRate)
        // A driver may fade to low levels before flatlining. A prolonged
        // exact-zero run gets at most one check, even across recorder reopen.
        val fadedLoss = established && silentSamples >= 8L * recordingRate
        if (checkedRun || (!startupStall && !secondStall && !abruptLoss && !fadedLoss)) return false
        // Some devices gate microphone frames during media output. Keep
        // reading, then allow the audio driver to settle before reopening it.
        // A stuck output must not suppress recovery from real signal loss.
        if (now < afterPlayback && silentSamples < 12L * recordingRate) return false
        // A startup restart can deliver more than a second of audio, then
        // break up and go flat again. The brief-burst probe has disarmed by
        // then. Do not strand this second outage behind the 30 s cooldown.
        // Require an independent hard interruption, keep the normal loss
        // threshold, and share the single extra attempt with the burst probe.
        val startupRelapse =
            now < retryAt &&
                startupRetry &&
                startupSignalNeeded == 0 &&
                interruptions.interruptedTail &&
                abruptLoss &&
                now >= afterPlayback
        if ((!secondStall && !startupRelapse && now < retryAt) || now < checkPermissionAt)
            return false
        if (
            try {
                muted()
            } catch (_: RuntimeException) {
                true
            }
        ) {
            // Do not consume the recovery attempt while Android is silencing us.
            // Query at most once per second if this same zero run persists.
            checkPermissionAt = now + 1000
            return false
        }
        clock?.check(total)
        // Closing a recorder discards unread frames. Process its queue first,
        // including any speech onset. A queued onset resets the zero run.
        if (buffered()) return false
        checkedRun = true
        val first = !startupChecked
        startupChecked = true
        strong = false
        probeAfterOpen = null
        startupRetry = first && !established
        startupSignalNeeded = if (startupRetry) recordingRate else 0
        if (startupRetry) probeAfterOpen = total - zeroSamples
        else if (
            !secondStall &&
                !startupRelapse &&
                established &&
                abruptLoss &&
                silentSamples >= 6L * recordingRate
        ) {
            // A failed first reopen must not strand a live meeting behind the
            // 30 s cooldown. Only a short burst followed immediately by 3 s of
            // zeros qualifies. Keep the cooldown for normal pauses and late noise.
            probeAfterOpen = total - zeroSamples
            probeUntil = now + 6000L
        }
        retryAt = now + 30000
        return true
    }
}

// Absolute end of the nonzero signal, before trimming or ASR padding. Only
// consider short turns that contain an uninterrupted digital pause.
internal fun shortTailEdge(start: Long, pcm: ByteArray): Long? {
    if (start < 0 || pcm.size % 2 != 0 || pcm.size !in 321 * 32..4000 * 32) return null
    var end = pcm.size
    while (end > 0 && pcm[end - 1].toInt() == 0 && pcm[end - 2].toInt() == 0) end -= 2
    if (end == 0 || pcm.size - end < 320 * 32) return null
    return start + end / 2
}

// Inspect original mono 16 kHz S16LE, never ASR padding. A hard cut during
// a strong syllable can leave a grammatical-looking but incomplete question.
internal fun abruptAudioTail(pcm: ByteArray): Boolean {
    val ms = recordingRate / 1000
    val count = pcm.size / 2
    if (count < 700 * ms || pcm.size % 2 != 0) return false
    val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    var end = count
    while (end > 0 && samples[end - 1].toInt() == 0) end--
    // Digital silence already started before the 400 ms endpoint window.
    if (count - end < 440 * ms || end < 240 * ms) return false
    fun power(start: Int, length: Int): Long {
        var sum = 0L
        for (i in start until start + length) {
            val v = samples[i].toLong()
            sum += v * v
        }
        return sum / length
    }
    // Require strong energy up to the edge, without a natural decay.
    val edge = power(end - 5 * ms, 5 * ms)
    val before = power(end - 25 * ms, 20 * ms)
    if (edge < 700L * 700 || before < 700L * 700 || edge * 16 < before) return false
    // Require a non-silent ambient floor in the pre-roll. Devices that
    // normally gate pauses to zero should not lose every whole question.
    return (0..3).all { power(it * 40 * ms, 40 * ms) in 30L * 30..1200L * 1200 }
}

// A successful open is not evidence that usable levels returned. Only notify
// once per reopen and never retain samples or infer that anybody spoke.
internal class ReopenSignal(private val confirmed: (Long, Long) -> Unit) {
    private var reopenedAt: Long? = null
    private var run = 0

    fun opened(at: Long) {
        reopenedAt = at
        run = 0
    }

    fun read(total: Long, count: Int, faint: Boolean, at: Long) {
        val start = reopenedAt ?: return
        run = if (faint) 0 else run + count
        if (run >= 120 * 16) {
            reopenedAt = null
            confirmed(total, (at - start).coerceAtLeast(0L))
        }
    }
}

class Capture(
    private val context: Context,
    private val events: CaptureEvents,
    private val retain: ((ShortArray, Int) -> Unit)? = null,
) {
    internal val health = ListeningHealth()
    internal var cleaner: SpeechCleaner? = null
    internal var earlyTranscript: EarlyTranscript? = null
        set(value) {
            field = value
            health.transcript = value?.load
        }

    internal var isPlaying: () -> Boolean = { false }
    @Volatile private var stopped = false
    @Volatile private var mic: AudioRecord? = null

    fun stop() {
        if (stopped) return
        stopped = true
        // Let the final nonblocking snapshot reach the writer. A stuck driver
        // still needs a bounded escape. Never stop a later recorder instance.
        val active = mic ?: return
        android.os
            .Handler(android.os.Looper.getMainLooper())
            .postDelayed({ if (mic === active) runCatching { active.stop() } }, 160)
    }

    @SuppressLint("MissingPermission")
    private fun openMic(): AudioRecord {
        val size =
            AudioRecord.getMinBufferSize(
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        check(size > 0) { "micDenied" }
        val recorder =
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(size * 3, MicPump.bufferSamples * 2),
            )
        mic = recorder
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "micDenied" }
        if (!stopped) {
            recorder.startRecording()
            check(stopped || recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "micDenied"
            }
        }
        return recorder
    }

    private fun closeMic() {
        val r = mic
        mic = null
        runCatching { r?.stop() }
        r?.release()
    }

    fun run(recordOnly: Boolean = false, bean: Boolean = false, repair: Boolean = false) =
        runInput(recordOnly, bean, repair, null)

    // Integration only. The caller owns this recording's writer and a single-use consent.
    // Public run() cannot opt a live meeting into repair.
    internal fun runRetainedBean(recordOnly: Boolean, consent: Boolean, index: BeanIndex) {
        check(consent && retain != null && !index.revoked) { "beanMode" }
        runInput(recordOnly, true, true, index)
    }

    private fun runInput(recordOnly: Boolean, bean: Boolean, repair: Boolean, index: BeanIndex?) {
        check(!repair || (bean && retain != null && (recordOnly || index != null))) { "beanMode" }
        // Keep reading and archiving while the decoder flushes a turn or loads its VAD.
        // Stamp at capture time so decoder backlog is included in reported latency.
        val frames = if (recordOnly) null else InputFrames(if (repair) null else retain)
        val watchdog = InputWatchdog()
        val signal = ReopenSignal(events::signalAfterReopen)
        val reader = FutureTask {
            try {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                } catch (_: SecurityException) {
                    // Compatibility containers may disallow changing the thread priority.
                }
                if (bean) {
                    val app = context.applicationContext as TingCue
                    val code = app.beanKey.read()
                    health.opened(SystemClock.elapsedRealtime())
                    val gap = {
                        events.checkpoint(watchdog.total)
                        frames?.cut()
                        events.inputReopened(InputRecovery.NO_FRAMES, watchdog.total)
                    }
                    val consume: (ShortArray, Long) -> Unit = { data, at ->
                        val n = data.size
                        // Use the same level statistics without any local recorder recovery.
                        watchdog.shouldRestart(data, n, at) { true }
                        health.read(
                            watchdog.total,
                            watchdog.silentSamples,
                            at,
                            watchdog.nearSilent,
                            watchdog.overloaded,
                        )
                        if (watchdog.total == n.toLong() && !stopped) events.ready()
                        if (watchdog.checkpointDue(n)) events.checkpoint(watchdog.total)
                        if (frames == null) {
                            checkNotNull(retain)(data, n)
                            health.frame(watchdog.total, n, false)
                        } else frames.push(data, n, at)
                    }
                    val reconnect = app.settings.getBoolean("beanReconnect", true)
                    check(!repair || reconnect) { "beanMode" }
                    val archive =
                        when {
                            !repair -> null
                            frames == null -> BeanRepair(app.beanMonitor, gap, index, write = consume)
                            else -> {
                                val live =
                                    BeanLive(
                                        frames::cut,
                                        { stopped || index?.revoked == true },
                                        consume,
                                    )
                                // Only live originals enter InputFrames. The archive has its own
                                // clock, gaps and retention callback, including after local stop.
                                BeanRepair(app.beanMonitor, {}, index, live) { pcm, _ ->
                                    checkNotNull(retain)(pcm, pcm.size)
                                }
                            }
                        }
                    try {
                        runBeanSession(
                            app.beanMonitor,
                            reconnect,
                            { stopped || archive?.revoked == true },
                            if (archive == null) gap else ({}),
                        ) { cancel, verified ->
                            BeanInput(context, cancel)
                                .run(
                                    code,
                                    gap = gap,
                                    monitor = app.beanMonitor,
                                    authenticated = verified,
                                    repair = archive,
                                    emit = consume,
                                )
                        }
                    } finally {
                        try {
                            archive?.finish()
                        } finally {
                            if (archive != null) app.beanMonitor.finish()
                        }
                    }
                    return@FutureTask
                }
                val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                var r = openMic()
                health.opened(SystemClock.elapsedRealtime())
                val clock = StartupClock.from(r)
                watchdog.clock = clock
                health.clock = clock.evidence
                fun restricted() =
                    manager.isMicrophoneMute ||
                        (Build.VERSION.SDK_INT >= 29 &&
                            r.activeRecordingConfiguration?.isClientSilenced == true)
                val inspect = {
                    when {
                        manager.isMicrophoneMute -> InputPolicy.MUTED
                        Build.VERSION.SDK_INT < 29 -> InputPolicy.UNKNOWN
                        else ->
                            when (r.activeRecordingConfiguration?.isClientSilenced) {
                                true -> InputPolicy.SILENCED
                                false -> InputPolicy.ACTIVE
                                null -> InputPolicy.NO_CONFIG
                            }
                    }
                }
                if (stopped) return@FutureTask
                val input = QueuedInput { data, offset ->
                    r.read(data, offset, data.size - offset, AudioRecord.READ_NON_BLOCKING)
                }
                MicPump(stagedSamples = input::stagedSamples)
                    .run(
                        stopped = { stopped },
                        read = input::read,
                        restricted = ::restricted,
                        emit = { data, n, at ->
                            val restart =
                                watchdog.shouldRestart(
                                    data,
                                    n,
                                    at,
                                    isPlaying(),
                                    buffered = {
                                        if (stopped) true
                                        else
                                            input.checkQueue(
                                                watchdog.total - watchdog.silentSamples,
                                                health::buffered,
                                            )
                                    },
                                ) {
                                    restricted() ||
                                        (Build.VERSION.SDK_INT >= 29 &&
                                            r.activeRecordingConfiguration == null)
                                }
                            signal.read(
                                watchdog.total,
                                n,
                                watchdog.nearSilent || watchdog.overloaded,
                                at,
                            )
                            health.read(
                                watchdog.total,
                                watchdog.silentSamples,
                                at,
                                watchdog.nearSilent,
                                watchdog.overloaded,
                                inspect,
                            )
                            // STATE_RECORDING can precede usable reads. Post readiness before
                            // publishing the first real block so even its onset is in order.
                            if (watchdog.total == n.toLong() && !stopped) events.ready()
                            if (watchdog.checkpointDue(n)) events.checkpoint(watchdog.total)
                            if (frames == null) {
                                checkNotNull(retain)(data, n)
                                health.frame(watchdog.total, n, false)
                            } else frames.push(data, n, at)
                            restart
                        },
                        cut = {
                            frames?.cut()
                            Unit
                        },
                        reopen = { reason ->
                            events.checkpoint(watchdog.total)
                            clock.stop()
                            closeMic()
                            if (!stopped) {
                                r = openMic()
                                health.reopened()
                                signal.opened(SystemClock.elapsedRealtime())
                                events.inputReopened(
                                    reason,
                                    watchdog.total,
                                    if (reason == InputRecovery.DIGITAL_SILENCE)
                                        watchdog.silentSamples
                                    else 0L,
                                )
                            }
                        },
                    )
            } finally {
                closeMic()
                events.inputSummary(watchdog.total, watchdog.zeroSamples)
            }
        }
        if (stopped) return
        val drain = CaptureReader(reader, ::stop)
        // In local mode the writer is the sole consumer. Never initialize VAD or ASR.
        if (frames == null) {
            thread(name = "TingCue-local-mic") { reader.run() }
            drain.join()
            return
        }
        val stopObserving = earlyTranscript?.load?.route?.observe(context)
        try {
            thread(name = "TingCue-mic") { reader.run() }
            try {
                decodeFrames { drain.next(frames) }
            } finally {
                stop()
                drain.join()
            }
        } finally {
            stopObserving?.invoke()
        }
    }

    internal fun process(read: (ShortArray) -> Int) {
        val block = ShortArray(640)
        var offset = 0L
        decodeFrames {
            val count = read(block)
            if (count == 0) null
            else Frame(block, count, SystemClock.elapsedRealtime(), offset).also { offset += count }
        }
    }

    internal fun decodeFrames(next: () -> Frame?) {
        val vad =
            Vad(
                context.assets,
                VadModelConfig(
                    sileroVadModelConfig =
                        SileroVadModelConfig(
                            model = "vad/silero_vad.onnx",
                            threshold = 0.42f,
                            minSpeechDuration = 0.064f,
                            minSilenceDuration = 0.064f,
                            maxSpeechDuration = 24f,
                        )
                ),
            )
        val background = SteadyBackground()
        val audio = ByteArrayOutputStream()
        val rawPreroll = ArrayDeque<ByteArray>()
        var inSegment = false
        // VAD sees gain-boosted samples. Converter noise can trigger it while
        // the entire original stream is still effectively silent. Hold the
        // candidate locally until raw input rises above the startup floor.
        // Do not trim the onset, the recording, or any later quiet words.
        var signalSeen = false
        var announced = false
        var speechRun = SpeechRun()
        var samplesRead = 0L
        var startSample = 0L
        var voicedEnd = 0L
        var age = 0
        var zeroTail = 0
        var silence = 0
        fun finish(continued: Boolean, clipped: Boolean = false) {
            if (!inSegment) return
            inSegment = false
            if (!announced) {
                health.ignoredFaintTurn()
                audio.reset()
                return
            }
            earlyTranscript?.load?.awaitCapacity()
            // VAD can miss a very soft ending. Never shorten its replay/evidence range
            // past a nonzero sample that was sent for recognition.
            val trim = if (continued) 0 else (silence - 3200).coerceIn(0, zeroTail)
            val span = startSample until (samplesRead - trim)
            if (clipped) events.fragment(voicedEnd, audio.toByteArray(), span)
            else events.final(voicedEnd, continued, audio.toByteArray(), span)
            audio.reset()
        }
        try {
            var envelope = 0.004
            while (true) {
                val frame = next() ?: break
                if (frame.size == 0 || frame.offset != samplesRead) {
                    finish(true, clipped = true)
                    if (frame.offset != samplesRead)
                        events.decoderGap(samplesRead, frame.offset - samplesRead)
                    rawPreroll.clear()
                    signalSeen = false
                    background.reset()
                    vad.reset()
                    samplesRead = frame.offset
                    envelope = 0.004
                    if (frame.size == 0) continue
                }
                val block = frame.data
                val count = frame.size
                val samples = FloatArray(count) { block[it] / 32768f }
                val rms = sqrt(samples.sumOf { (it * it).toDouble() } / count)
                // Boost quiet speech before feature extraction. Fast attack prevents sustained
                // clipping.
                envelope = maxOf(rms, envelope * 0.96)
                val gain = (0.07 / envelope.coerceAtLeast(0.00001)).coerceIn(1.0, 24.0).toFloat()
                for (i in samples.indices) samples[i] = (samples[i] * gain).coerceIn(-1f, 1f)
                vad.acceptWaveform(samples)
                while (!vad.empty()) vad.pop()
                val loud = vad.isSpeechDetected()
                // Look ahead one real frame before declaring a forced continuation.
                // At exactly 20 s, stop, a partial read or a latched silent VAD belongs
                // to the current turn. A voiced next frame starts the new turn in full.
                if (
                    inSegment &&
                        age >= 20 * recordingRate &&
                        loud &&
                        count == 640 &&
                        (rms * 32768 > inputFloor || (rms > 0 && age >= 20 * recordingRate + 6400))
                )
                    finish(true)
                samplesRead += count
                if (!signalSeen)
                    signalSeen =
                        (0 until count).any { block[it].toInt() !in -inputFloor..inputFloor }
                health.frame(samplesRead, count, loud && signalSeen)
                val steady = background.frame(block, count, inSegment, loud, rms)
                // Keep unamplified audio for integrity checks, the speaker and the archive.
                val raw = ByteArray(count * 2)
                ByteBuffer.wrap(raw)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                    .put(block, 0, count)
                if (!inSegment) {
                    if (!loud) {
                        rawPreroll.addLast(raw)
                        if (rawPreroll.size > 8) rawPreroll.removeFirst()
                        continue
                    }
                    startSample = samplesRead - count - rawPreroll.sumOf { it.size / 2 }
                    inSegment = true
                    age = 0
                    zeroTail = 0
                    silence = 0
                    announced = false
                    speechRun = SpeechRun()
                    cleaner?.begin()
                    while (rawPreroll.isNotEmpty()) {
                        val frameBytes = rawPreroll.removeFirst()
                        audio.write(frameBytes)
                        cleaner?.feed(frameBytes, false)
                    }
                }
                audio.write(raw)
                cleaner?.feed(raw, loud)
                if (signalSeen && !announced) {
                    events.onset()
                    announced = true
                }
                if (announced && speechRun.frame(count, loud && !background.cleanTone, rms))
                    events.sustainedSpeech()
                if (loud) {
                    silence = 0
                    voicedEnd = frame.at
                } else silence += count
                age += count
                // Never shorten the 400 ms speech boundary. A resumed word, even a
                // quiet one below the VAD threshold, invalidates the tentative upload.
                val previousZeros = zeroTail
                zeroTail = if (rms == 0.0) zeroTail + count else 0
                if (announced)
                    earlyTranscript?.frame(
                        silence,
                        age,
                        rms == 0.0 || steady,
                        settled = background.cleanTone || zeroTail >= 1920,
                        zeroTail = zeroTail,
                        previousZeros = previousZeros,
                        raw = if (count == 640) block else null,
                    ) {
                        val original = audio.toByteArray()
                        cleaner?.snapshot(original) ?: original
                    }
                // A false VAD onset at the converter floor can remain latched
                // across a full pause. Do not carry that discarded input into
                // the first real question. Never reset on an audible segment.
                if (!announced && zeroTail >= 6400) {
                    finish(false)
                    vad.reset()
                    background.reset()
                    envelope = 0.004
                } else if (silence >= 6400) finish(false)
            }
            finish(false)
        } finally {
            cleaner?.close()
            earlyTranscript?.take(true)
            vad.release()
        }
    }
}
