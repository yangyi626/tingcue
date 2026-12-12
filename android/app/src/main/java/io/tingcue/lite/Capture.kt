package io.tingcue.lite

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import kotlin.math.sqrt

interface CaptureEvents {
    fun ready()

    fun onset()

    fun partial(text: String)

    fun candidate(text: String)

    fun resume()

    fun final(text: String, end: Long, continued: Boolean, pcm: ByteArray?, range: LongRange)
}

class Capture(
    private val context: Context,
    private val events: CaptureEvents,
    private val speechLang: String = "zh",
    private val cloudAsr: Boolean = false,
    private val useVoiceContext: Boolean = false,
    private val retain: ((ShortArray, Int) -> Unit)? = null,
) {
    @Volatile private var stopped = false
    @Volatile private var mic: AudioRecord? = null

    fun stop() {
        stopped = true
        try {
            mic?.stop()
        } catch (_: IllegalStateException) {}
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
    fun run() {
        val model = recognizer(context, speechLang)
        try {
            if (stopped) return
            val size =
                AudioRecord.getMinBufferSize(
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            check(size > 0) { "micDenied" }
            val r =
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    // Leave room for model startup and decoder spikes. Reads still consume 40 ms.
                    maxOf(size * 3, 16000 * 2 * 4),
                )
            mic = r
            check(r.state == AudioRecord.STATE_INITIALIZED) { "micDenied" }
            if (stopped) return
            r.startRecording()
            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "micDenied" }
            events.ready()
            process(model) { block ->
                val n = r.read(block, 0, block.size, AudioRecord.READ_BLOCKING)
                if (stopped) 0 else n.also { check(it > 0) { "micDenied" } }
            }
        } finally {
            val r = mic
            mic = null
            runCatching { r?.stop() }
            r?.release()
            model.release()
        }
    }

    internal fun process(model: OnlineRecognizer, read: (ShortArray) -> Int) {
        val vad =
            if (cloudAsr)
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
            else null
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
        val preroll = ArrayDeque<FloatArray>()
        var samplesRead = 0L
        var startSample = 0L
        var voicedEnd = 0L
        var age = 0
        var silence = 0
        var tentative = false
        var attempts = 0
        var last = ""
        fun finish(continued: Boolean) {
            val s = stream ?: return
            s.acceptWaveform(tail, 16000)
            if (speechLang != "en") s.setOption("is_final", "1")
            s.inputFinished()
            while (model.isReady(s)) model.decode(s)
            val text = model.getResult(s).text.trim().ifBlank { last }
            s.release()
            stream = null
            events.final(
                text,
                voicedEnd,
                continued,
                audio?.toByteArray(),
                startSample until (samplesRead - silence),
            )
            audio?.reset()
            last = ""
            preroll.clear()
        }
        try {
            var noiseFloor = 0.0006
            var envelope = 0.004
            val block = ShortArray(640) // 40 ms per read; recognition keeps its own decoder state.
            while (!stopped) {
                val count = read(block)
                if (stopped || count == 0) break
                check(count > 0) { "micDenied" }
                retain?.invoke(block, count)
                samplesRead += count
                val samples = FloatArray(count) { block[it] / 32768f }
                val rms = sqrt(samples.sumOf { (it * it).toDouble() } / count)
                val threshold = (noiseFloor * if (stream == null) 3 else 2).coerceIn(0.0007, 0.014)
                val aboveThreshold = rms > threshold
                if (!aboveThreshold) noiseFloor = 0.96 * noiseFloor + 0.04 * rms
                // Boost quiet speech before feature extraction. Fast attack prevents sustained
                // clipping.
                envelope = maxOf(rms, envelope * 0.96)
                val gain = (0.07 / envelope.coerceAtLeast(0.00001)).coerceIn(1.0, 24.0).toFloat()
                for (i in samples.indices) samples[i] = (samples[i] * gain).coerceIn(-1f, 1f)
                val loud =
                    if (vad == null) aboveThreshold
                    else {
                        vad.acceptWaveform(samples)
                        while (!vad.empty()) vad.pop()
                        vad.isSpeechDetected()
                    }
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
                    voicedEnd = SystemClock.elapsedRealtime()
                } else silence += count
                age += count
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
                    attempts++
                    events.candidate(last)
                }
                if (silence >= 6400 || age >= 320000) finish(age >= 320000)
            }
            finish(false)
        } finally {
            stream?.release()
            vad?.release()
        }
    }
}
