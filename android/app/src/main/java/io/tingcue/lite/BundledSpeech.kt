package io.tingcue.lite

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.Future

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
                                if (english) "$dir/vits-ljs.int8.onnx"
                                else "$dir/model.mobile.onnx",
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

internal val clauseBoundary = Regex("""(?<=[，；。！？!?;])|(?<=,)\s+""")

// Only separate a complete action from a long Mandarin object. Never split a
// name/number by a character limit or insert canned speech to fill a delay.
private val longAction =
    Regex(
        """^(?:先|优先|暂时|尽快|立即|需要|应该|必须)(?:保留|暂停|调整|解决|确认|推进|安排|核实|明确|完成|修复|取消|检查|启动|采用|讨论|评估|选择|处理|验证|恢复|减少|增加|推迟|确定|支持)(?=[\p{IsHan}]{6})"""
    )

internal fun openingClause(text: String): String? {
    longAction.find(text)?.let {
        return it.value
    }
    val boundary = clauseBoundary.find(text) ?: return null
    return text.substring(0, boundary.range.first).takeIf { it.isNotBlank() }
}

internal data class Synthesized(val wave: GeneratedAudio, val readyAt: Long)

internal class PreparedSpeech(
    val text: String,
    val lang: String,
    val submittedAt: Long,
    val audio: Future<Synthesized>,
)

/** Keep inference serialized, but synthesize the next clause while AudioTrack plays. */
internal class BundledSpeech(
    private val context: Context,
    private val attributes: AudioAttributes,
) {
    private val synthesis = Executors.newSingleThreadExecutor()
    private val playback = Executors.newSingleThreadExecutor()
    private var engine: OfflineTts? = null
    @Volatile private var generation = 0L
    private var playing: AudioTrack? = null
    private var queued = emptyList<PreparedSpeech>()

    private var loadedLang = ""

    private fun model(lang: String): OfflineTts {
        if (lang != loadedLang) {
            engine?.release()
            engine = null
            loadedLang = lang
        }
        return engine ?: openSpeech(context, lang).also { engine = it }
    }

    fun warm(lang: String) =
        synthesis.execute {
            // Initialize native inference buffers off the capture thread without playing audio.
            runCatching { model(lang).generate(if (lang == "zh") "好" else "Hi", 0, 1.0f) }
        }

    @Synchronized
    fun stop() {
        generation++
        queued.forEach { it.audio.cancel(false) }
        queued = emptyList()
        playing?.let {
            runCatching {
                it.pause()
                it.flush()
            }
        }
    }

    fun release() {
        stop()
        synthesis.execute {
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

    fun prepare(text: String, lang: String): PreparedSpeech {
        val submittedAt = SystemClock.elapsedRealtime()
        val audio =
            synthesis.submit<Synthesized> {
                val spoken = if (lang == "zh") text.trimEnd('，', '；').ifBlank { text } else text
                val wave = model(lang).generate(spoken, 0, if (lang == "zh") 1.12f else 1.0f)
                Synthesized(wave, SystemClock.elapsedRealtime())
            }
        return PreparedSpeech(text, lang, submittedAt, audio)
    }

    @Synchronized
    fun speak(
        text: String,
        lang: String,
        started: (CueOutput) -> Unit,
        prepared: PreparedSpeech? = null,
        onAudioReady: (Long, Long) -> Unit = { _, _ -> },
        finished: (String?) -> Unit,
    ) {
        stop()
        val token = generation
        val opening = openingClause(text)
        val clauses =
            if (opening == null) listOf(text)
            else
                listOf(opening) +
                    text.drop(opening.length).split(clauseBoundary).filter { it.isNotBlank() }
        val first = prepared?.takeIf { it.lang == lang && it.text == clauses.firstOrNull() }
        if (first == null) prepared?.audio?.cancel(false)
        val parts =
            clauses.mapIndexed { index, clause ->
                if (index == 0 && first != null) first else prepare(clause, lang)
            }
        queued = parts
        playback.execute {
            var track: AudioTrack? = null
            try {
                if (token != generation) return@execute
                val initial = parts.first().audio.get()
                if (token != generation) return@execute
                val onset = initial.wave.samples.indexOfFirst { kotlin.math.abs(it) > 0.001f }
                check(onset >= 0) { "voiceFailed" }
                onAudioReady(parts.first().submittedAt, initial.readyAt)
                val rate = initial.wave.sampleRate
                val skip = (onset - rate / 40).coerceAtLeast(0)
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
                    if (!announced && sink.playbackHeadPosition > onset - skip) {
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
                for ((index, part) in parts.withIndex()) {
                    if (token != generation) return@execute
                    checkPlayback()
                    val samples =
                        if (index == 0) initial.wave.samples else part.audio.get().wave.samples
                    // Leave a short lead-in before the first audible sample, including soft onsets.
                    var offset = if (index == 0) skip else 0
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
                parts.forEach { it.audio.cancel(false) }
                synchronized(this) {
                    if (queued === parts) queued = emptyList()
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
