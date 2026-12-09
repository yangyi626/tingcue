package io.tingcue.lite

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.*
import java.util.ArrayDeque
import kotlin.math.sqrt

interface CaptureEvents {
    fun ready()

    fun onset()

    fun partial(text: String)

    fun candidate(text: String)

    fun resume()

    fun final(text: String, end: Long, continued: Boolean)
}

class Capture(private val context: Context, private val events: CaptureEvents) {
    @Volatile private var stopped = false
    @Volatile private var mic: AudioRecord? = null

    fun stop() {
        stopped = true
        try {
            mic?.stop()
        } catch (_: IllegalStateException) {}
    }

    companion object {
        fun recognizer(context: Context): OnlineRecognizer {
            val suffix = "-epoch-99-avg-1.int8.onnx"
            val trans =
                OnlineTransducerModelConfig(
                    encoder = "asr/encoder$suffix",
                    decoder = "asr/decoder$suffix",
                    joiner = "asr/joiner$suffix",
                )
            return OnlineRecognizer(
                context.assets,
                OnlineRecognizerConfig(
                    modelConfig =
                        OnlineModelConfig(
                            transducer = trans,
                            tokens = "asr/tokens.txt",
                            numThreads = 2,
                            modelType = "zipformer",
                        ),
                    enableEndpoint = false,
                ),
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun run() {
        val model = recognizer(context)
        var stream: OnlineStream? = null
        fun decode(samples: FloatArray): String {
            val s = stream ?: return ""
            s.acceptWaveform(samples, 16000)
            while (model.isReady(s)) model.decode(s)
            return model.getResult(s).text.trim()
        }
        val preroll = ArrayDeque<FloatArray>()
        var voicedEnd = 0L
        var age = 0
        var silence = 0
        var tentative = false
        var attempts = 0
        var last = ""
        fun finish(continued: Boolean) {
            if (stream == null) return
            val text = decode(FloatArray(6400)).ifBlank { last }
            stream?.release()
            stream = null
            events.final(text, voicedEnd, continued)
            last = ""
            preroll.clear()
        }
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
                    maxOf(size * 3, 16384),
                )
            mic = r
            check(r.state == AudioRecord.STATE_INITIALIZED) { "micDenied" }
            if (stopped) return
            r.startRecording()
            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "micDenied" }
            events.ready()
            val block = ShortArray(640) // 40 ms per read; recognition keeps its own decoder state.
            while (!stopped) {
                val count = r.read(block, 0, block.size, AudioRecord.READ_BLOCKING)
                if (stopped) break
                check(count > 0) { "micDenied" }
                val samples = FloatArray(count) { block[it] / 32768f }
                val loud = sqrt(samples.sumOf { (it * it).toDouble() } / count) > 0.011
                if (stream == null) {
                    if (!loud) {
                        preroll.addLast(samples)
                        if (preroll.size > 4) preroll.removeFirst()
                        continue
                    }
                    stream = model.createStream()
                    age = 0
                    silence = 0
                    attempts = 0
                    tentative = false
                    events.onset()
                    while (preroll.isNotEmpty()) decode(preroll.removeFirst())
                }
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
            val r = mic
            mic = null
            runCatching { r?.stop() }
            r?.release()
            stream?.release()
            model.release()
        }
    }
}
