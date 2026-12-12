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
    fun inputSummary(total: Long, zeroSamples: Long) {}

    fun inputRecovered(reason: InputRecovery, samplesRead: Long) {}

    fun decoderGap(start: Long, count: Long) {}

    fun ready()

    fun onset()

    fun partial(text: String)

    fun candidate(text: String)

    fun resume()

    fun final(text: String, end: Long, continued: Boolean, pcm: ByteArray?, range: LongRange)
}

/**
 * Some HALs return digital zeros from startup or after abrupt signal loss. A quiet room, gradual
 * fade, mic privacy switch or ordinary brief pause must not loop.
 */
internal class InputWatchdog {
    var total = 0L
        private set

    var zeroSamples = 0L
        private set

    private var startupChecked = false
    private var strong = false
    var silentSamples = 0L
        private set

    private var checkedRun = false
    private var retryAt = 0L

    fun shouldRestart(frame: ShortArray, count: Int, now: Long, muted: () -> Boolean): Boolean {
        var peak = 0
        for (i in 0 until count) peak = maxOf(peak, kotlin.math.abs(frame[i].toInt()))
        total += count
        if (peak == 0) zeroSamples += count
        if (peak != 0) {
            strong = peak >= 512
            silentSamples = 0
            checkedRun = false
            return false
        }
        silentSamples += count
        // Some drivers deliver a few noisy frames before getting stuck. Compare
        // the uninterrupted zero run and nonzero duration, not just the first frame.
        val startupStall =
            !startupChecked &&
                total - zeroSamples < recordingRate &&
                silentSamples >= 3L * recordingRate
        val abruptLoss = strong && silentSamples >= 2L * recordingRate
        // A driver may fade to low levels before flatlining. A prolonged
        // exact-zero run gets at most one check, even across recorder reopen.
        val fadedLoss = total - zeroSamples >= recordingRate && silentSamples >= 8L * recordingRate
        if (checkedRun || (!startupStall && !abruptLoss && !fadedLoss)) return false
        checkedRun = true
        startupChecked = true
        strong = false
        if (now < retryAt || muted()) return false
        retryAt = now + 30000
        return true
    }
}

class Capture(
    private val context: Context,
    private val events: CaptureEvents,
    private val speechLang: String = "zh",
    private val cloudAsr: Boolean = false,
    private val useVoiceContext: Boolean = false,
    private val retain: ((ShortArray, Int) -> Unit)? = null,
) {
    internal val health = ListeningHealth()
    @Volatile private var stopped = false
    @Volatile private var mic: AudioRecord? = null

    fun stop() {
        if (stopped) return
        stopped = true
        // Let the single in-flight 40 ms read reach the writer. A stuck driver
        // still needs a bounded escape. Never stop a later recorder instance.
        val active = mic ?: return
        android.os
            .Handler(android.os.Looper.getMainLooper())
            .postDelayed({ if (mic === active) runCatching { active.stop() } }, 160)
    }

    companion object {
        fun recognizer(context: Context, speechLang: String = "zh"): OnlineRecognizer {
            val english = speechLang == "en"
            val config =
                if (english) {
                    val suffix = "-epoch-99-avg-1.int8.onnx"
                    OnlineModelConfig(
                        transducer =
                            OnlineTransducerModelConfig(
                                encoder = "asr-en/encoder$suffix",
                                decoder = "asr-en/decoder$suffix",
                                joiner = "asr-en/joiner$suffix",
                            ),
                        tokens = "asr-en/tokens.txt",
                        modelType = "zipformer",
                        numThreads = 2,
                    )
                } else {
                    OnlineModelConfig(
                        paraformer =
                            OnlineParaformerModelConfig(
                                encoder = "asr/encoder.int8.onnx",
                                decoder = "asr/decoder.int8.onnx",
                            ),
                        tokens = "asr/tokens.txt",
                        modelType = "paraformer",
                        numThreads = 2,
                    )
                }
            return OnlineRecognizer(
                context.assets,
                OnlineRecognizerConfig(
                    modelConfig = config,
                    decodingMethod = if (english) "modified_beam_search" else "greedy_search",
                    enableEndpoint = false,
                ),
            )
        }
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
                maxOf(size * 3, 16000 * 2 * 4),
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

    fun run() {
        val model = recognizer(context, speechLang)
        // Keep reading and archiving while the decoder flushes a turn or loads its VAD.
        // Stamp at capture time so decoder backlog is included in reported latency.
        val frames = InputFrames(retain)
        val watchdog = InputWatchdog()
        val reader = FutureTask {
            try {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                } catch (_: SecurityException) {
                    // Compatibility containers may disallow changing the thread priority.
                }
                val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                var r = openMic()
                if (!stopped) events.ready()
                var reopened = false
                while (!stopped) {
                    val data = ShortArray(640)
                    val n = r.read(data, 0, data.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0 && stopped) break
                    if (
                        (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR) && !reopened
                    ) {
                        closeMic()
                        reopened = true
                        if (!stopped) {
                            r = openMic()
                            events.inputRecovered(
                                if (n == AudioRecord.ERROR_DEAD_OBJECT) InputRecovery.DEAD_OBJECT
                                else InputRecovery.READ_ERROR,
                                watchdog.total,
                            )
                        }
                        continue
                    }
                    check(n > 0) { "micDenied" }
                    reopened = false
                    val at = SystemClock.elapsedRealtime()
                    frames.push(data, n, at)
                    val restart =
                        watchdog.shouldRestart(data, n, at) {
                            manager.isMicrophoneMute ||
                                (Build.VERSION.SDK_INT >= 29 &&
                                    r.activeRecordingConfiguration?.isClientSilenced != false)
                        }
                    health.read(watchdog.total, watchdog.silentSamples, at)
                    if (restart && !stopped) {
                        closeMic()
                        if (!stopped) {
                            r = openMic()
                            events.inputRecovered(InputRecovery.DIGITAL_SILENCE, watchdog.total)
                        }
                    }
                }
            } finally {
                closeMic()
                events.inputSummary(watchdog.total, watchdog.zeroSamples)
            }
        }
        try {
            if (stopped) return
            thread(name = "TingCue-mic") { reader.run() }
            try {
                decodeFrames(model) { frames.next { reader.isDone } }
            } finally {
                stop()
                try {
                    reader.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            model.release()
        }
    }

    internal fun process(model: OnlineRecognizer, read: (ShortArray) -> Int) {
        val block = ShortArray(640)
        var offset = 0L
        decodeFrames(model) {
            val count = read(block)
            if (count == 0) null
            else Frame(block, count, SystemClock.elapsedRealtime(), offset).also { offset += count }
        }
    }

    internal fun decodeFrames(model: OnlineRecognizer, next: () -> Frame?) {
        // Steady noise can exceed a level gate indefinitely. Local recognition
        // needs the same speech endpoints, even when no audio leaves the device.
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
        val audio = if (cloudAsr || useVoiceContext) ByteArrayOutputStream() else null
        val rawPreroll = ArrayDeque<ByteArray>()
        var stream: OnlineStream? = null
        fun decode(samples: FloatArray): String {
            val s = stream ?: return ""
            s.acceptWaveform(samples, 16000)
            while (model.isReady(s)) model.decode(s)
            return model.getResult(s).text.trim()
        }
        val leftContext = FloatArray(1600)
        val tail = FloatArray(12800)
        val review = if (speechLang != "en" && !cloudAsr) MandarinTail() else null
        val preroll = ArrayDeque<FloatArray>()
        var samplesRead = 0L
        var startSample = 0L
        var voicedEnd = 0L
        var age = 0
        var silence = 0
        var tentative = false
        var tentativeText = ""
        var previewText = ""
        var attempts = 0
        var last = ""
        fun finish(continued: Boolean) {
            val s = stream ?: return
            s.acceptWaveform(tail, 16000)
            if (speechLang != "en") s.setOption("is_final", "1")
            s.inputFinished()
            while (model.isReady(s)) model.decode(s)
            val first = model.getResult(s).text.trim().ifBlank { last }
            s.release()
            stream = null
            val text =
                when {
                    continued || review == null -> first
                    tentative && first == tentativeText && previewText != first -> previewText
                    else -> review.verify(model, first, silence)
                }
            review?.reset()
            events.final(
                text,
                voicedEnd,
                continued,
                audio?.toByteArray(),
                startSample until (samplesRead - (silence - 3200).coerceAtLeast(0)),
            )
            audio?.reset()
            last = ""
            preroll.clear()
        }
        try {
            var envelope = 0.004
            while (true) {
                val frame = next() ?: break
                if (frame.offset != samplesRead) {
                    finish(true)
                    events.decoderGap(samplesRead, frame.offset - samplesRead)
                    preroll.clear()
                    rawPreroll.clear()
                    vad.reset()
                    samplesRead = frame.offset
                    envelope = 0.004
                }
                val block = frame.data
                val count = frame.size
                samplesRead += count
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
                health.frame(samplesRead, count, loud)
                val raw =
                    if (audio != null)
                        ByteArray(count * 2).also {
                            ByteBuffer.wrap(it)
                                .order(ByteOrder.LITTLE_ENDIAN)
                                .asShortBuffer()
                                .put(block, 0, count)
                        }
                    else null
                if (stream == null) {
                    if (!loud) {
                        if (raw != null) {
                            rawPreroll.addLast(raw)
                            if (rawPreroll.size > 8) rawPreroll.removeFirst()
                        }
                        preroll.addLast(samples)
                        if (preroll.size > 8) preroll.removeFirst()
                        continue
                    }
                    startSample = samplesRead - count - preroll.sumOf { it.size }
                    stream = model.createStream()
                    age = 0
                    silence = 0
                    attempts = 0
                    tentative = false
                    events.onset()
                    if (speechLang != "en") decode(leftContext)
                    while (rawPreroll.isNotEmpty()) audio?.write(rawPreroll.removeFirst())
                    while (preroll.isNotEmpty()) decode(preroll.removeFirst())
                }
                if (raw != null) audio?.write(raw)
                if (loud) {
                    if (tentative) {
                        tentative = false
                        events.resume()
                    }
                    silence = 0
                    voicedEnd = frame.at
                } else silence += count
                age += count
                review?.add(samples)
                val text = decode(samples)
                if (text.isNotBlank() && text != last) {
                    last = text
                    events.partial(text)
                }
                if (
                    !tentative &&
                        attempts < 2 &&
                        age >= 12000 &&
                        silence >= 2560 &&
                        last.isNotBlank()
                ) {
                    tentative = true
                    tentativeText = last
                    attempts++
                    previewText = review?.preview(model, last, silence) ?: last
                    events.candidate(previewText)
                }
                // Refine the speculative request if the decoder catches up during the pause.
                if (tentative && last != tentativeText && last.isNotBlank() && attempts < 2) {
                    attempts++
                    tentativeText = last
                    previewText = review?.preview(model, last, silence) ?: last
                    events.candidate(previewText)
                }
                // Prefer a real endpoint at the 20s limit. If a pause is already in
                // progress, give it the remaining endpoint window before forcing a cut.
                if (silence >= 6400) finish(false)
                else if (age >= 320000 && silence == 0) finish(true)
            }
            finish(false)
        } finally {
            stream?.release()
            vad.release()
        }
    }
}
