package io.tingcue.lite

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.Executors

// 24 kHz mono PCM16LE. Network reads can split a sample, even in the first packet.
internal fun pcmChunks(input: java.io.InputStream): Sequence<FloatArray> = sequence {
    val block = ByteArray(3840)
    var carry = 0
    while (true) {
        val count = input.read(block, carry, block.size - carry)
        if (count < 0) {
            check(carry == 0) { "voiceFailed" }
            break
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

internal class DeepSeekSpeech(private val attributes: AudioAttributes, private val agent: Agent) {
    private val playback = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0L
    private var playing: AudioTrack? = null
    private var remoteToken: Generation? = null

    @Synchronized
    fun stop() {
        generation++
        remoteToken?.cancel()
        remoteToken = null
        playing?.let {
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

    @Synchronized
    fun speak(
        text: String,
        started: (CueOutput) -> Unit,
        onAudioReady: (Long, Long) -> Unit = { _, _ -> },
        finished: (String?) -> Unit,
    ) {
        stop()
        val token = generation
        val request = Generation()
        remoteToken = request
        val submitted = SystemClock.elapsedRealtime()
        playback.execute {
            var track: AudioTrack? = null
            var response: okhttp3.Response? = null
            try {
                if (token != generation) return@execute
                val rate = 24000
                response = agent.voice(text, request)
                val chunks = pcmChunks(checkNotNull(response.body).byteStream()).iterator()
                var initial: FloatArray
                var onset: Int
                do {
                    if (token != generation) return@execute
                    check(chunks.hasNext()) { "voiceFailed" }
                    initial = chunks.next()
                    onset = initial.indexOfFirst { kotlin.math.abs(it) > 0.001f }
                } while (onset < 0)
                if (token != generation) return@execute
                onAudioReady(submitted, SystemClock.elapsedRealtime())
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
                var samples = initial
                var offset = skip
                while (true) {
                    if (token != generation) return@execute
                    checkPlayback()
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
                    if (token != generation) return@execute
                    checkPlayback()
                    if (!chunks.hasNext()) break
                    samples = chunks.next()
                    offset = 0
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
                response?.close()
                synchronized(this) {
                    if (remoteToken === request) remoteToken = null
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
