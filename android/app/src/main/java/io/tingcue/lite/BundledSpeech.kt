package io.tingcue.lite

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.util.concurrent.Executors

internal fun openSpeech(context: Context, lang: String): OfflineTts {
    val english = lang == "en"
    val dir = if (english) "tts-en" else "tts"
    return OfflineTts(
        context.assets,
        OfflineTtsConfig(
            model =
                OfflineTtsModelConfig(
                    vits =
                        OfflineTtsVitsModelConfig(
                            model =
                                if (english) "$dir/vits-ljs.int8.onnx" else "$dir/model.int8.onnx",
                            lexicon = "$dir/lexicon.txt",
                            tokens = "$dir/tokens.txt",
                        ),
                    numThreads = 2,
                ),
            ruleFsts =
                if (english) ""
                else
                    listOf("phone", "date", "number", "new_heteronym").joinToString(",") {
                        "$dir/$it.fst"
                    },
        ),
    )
}

/** Synthesis and playback run on one worker. Android routes the media track. */
internal class BundledSpeech(
    private val context: Context,
    private val attributes: AudioAttributes,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private var engine: OfflineTts? = null
    @Volatile private var generation = 0L
    private var playing: AudioTrack? = null

    private var loadedLang = ""

    private fun model(lang: String): OfflineTts {
        if (lang != loadedLang) {
            engine?.release()
            engine = null
            loadedLang = lang
        }
        return engine ?: openSpeech(context, lang).also { engine = it }
    }

    fun warm(lang: String) = worker.execute { runCatching { model(lang) } }

    @Synchronized
    fun stop() {
        generation++
        playing?.let {
            runCatching {
                it.pause()
                it.flush()
            }
        }
    }

    fun release() {
        stop()
        worker.execute {
            engine?.release()
            engine = null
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

    fun speak(text: String, lang: String, started: () -> Unit, finished: (String?) -> Unit) {
        stop()
        val token = generation
        worker.execute {
            if (token != generation) return@execute
            var track: AudioTrack? = null
            try {
                val voice = model(lang)
                val rate = voice.sampleRate()
                val sink = openTrack(rate)
                track = sink
                var frames = 0
                synchronized(this) {
                    if (token != generation) return@execute
                    playing = sink
                    sink.play()
                }
                var announced = false
                fun checkPlayback() {
                    if (!announced && sink.playbackHeadPosition > 0) {
                        announced = true
                        started()
                    }
                }
                // Synthesize short clauses so playback can begin before the entire cue is ready.
                for (clause in
                    text.split(Regex("(?<=[，、；。！？!?;])|(?<=,)\\s+")).filter { it.isNotBlank() }) {
                    if (token != generation) return@execute
                    checkPlayback()
                    val samples = voice.generate(clause, 0, 1.0f).samples
                    var offset = 0
                    var progress = SystemClock.elapsedRealtime()
                    while (offset < samples.size && token == generation) {
                        checkPlayback()
                        val n =
                            sink.write(
                                samples,
                                offset,
                                minOf(rate / 50, samples.size - offset),
                                AudioTrack.WRITE_NON_BLOCKING,
                            )
                        check(n >= 0) { "audioFailed" }
                        if (n == 0) {
                            check(SystemClock.elapsedRealtime() - progress < 2000) { "audioFailed" }
                            Thread.sleep(5)
                        } else {
                            frames += n
                            offset += n
                            progress = SystemClock.elapsedRealtime()
                        }
                    }
                }
                if (token != generation) return@execute
                check(frames > 0) { "voiceFailed" }
                val deadline =
                    SystemClock.elapsedRealtime() +
                        2500 +
                        (frames - sink.playbackHeadPosition).coerceAtLeast(0) * 1000L / rate
                while (sink.playbackHeadPosition < frames && token == generation) {
                    checkPlayback()
                    check(SystemClock.elapsedRealtime() < deadline) { "audioFailed" }
                    Thread.sleep(8)
                }
                if (token == generation) {
                    checkPlayback()
                    finished(null)
                }
            } catch (e: Exception) {
                if (token == generation)
                    finished(if (e.message == "audioFailed") "audioFailed" else "voiceFailed")
            } finally {
                synchronized(this) {
                    if (playing === track) playing = null
                    track?.let {
                        runCatching {
                            it.pause()
                            it.flush()
                        }
                        it.release()
                    }
                }
            }
        }
    }
}
