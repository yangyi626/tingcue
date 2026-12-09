package io.tingcue.lite

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.util.concurrent.Executors

internal fun earbud(device: AudioDeviceInfo): Boolean =
    device.type in
        setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )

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

/** The model lives on one worker. Only silence is sent until Android confirms the output route. */
internal class BundledSpeech(
    private val context: Context,
    private val attributes: AudioAttributes,
    private val permitted: (AudioDeviceInfo) -> Boolean = ::earbud,
) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val worker = Executors.newSingleThreadExecutor()
    private var engine: OfflineTts? = null
    @Volatile private var generation = 0L
    private var playing: AudioTrack? = null

    fun output(): AudioDeviceInfo? {
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(permitted)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val routed =
                runCatching { manager.getAudioDevicesForAttributes(attributes) }.getOrNull()
            devices
                .firstOrNull { device -> routed?.any { it.type == device.type } == true }
                ?.let {
                    return it
                }
        }
        return devices.firstOrNull()
    }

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
                val device = output() ?: error("headphones")
                val voice = model(lang)
                val rate = voice.sampleRate()
                val sink = openTrack(rate)
                track = sink
                var frames: Int
                synchronized(this) {
                    if (token != generation) return@execute
                    playing = sink
                    check(sink.setPreferredDevice(device)) { "headphones" }
                    val pad = FloatArray(sink.bufferSizeInFrames)
                    frames = sink.write(pad, 0, pad.size, AudioTrack.WRITE_NON_BLOCKING)
                    check(frames > 0) { "audioFailed" }
                    sink.play()
                }
                val routeDeadline = SystemClock.elapsedRealtime() + 550
                while (
                    token == generation &&
                        sink.routedDevice?.let(permitted) != true &&
                        SystemClock.elapsedRealtime() < routeDeadline
                ) Thread.sleep(5)
                val first = frames
                var announced = false
                fun checkPlayback() {
                    check(sink.routedDevice?.let(permitted) == true) { "headphones" }
                    if (!announced && sink.playbackHeadPosition > first) {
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
                check(frames > first) { "voiceFailed" }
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
                    finished(
                        e.message?.takeIf { it in setOf("headphones", "audioFailed") }
                            ?: "voiceFailed"
                    )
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
