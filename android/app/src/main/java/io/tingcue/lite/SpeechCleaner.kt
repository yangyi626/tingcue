// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.res.AssetManager
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The decoder alone owns the native state. No audio crosses a turn boundary. */
internal class SpeechCleaner(private val assets: AssetManager) : AutoCloseable {
    data class Result(
        val audio: ByteArray?,
        val earlyUsed: Boolean,
        val workMs: Long,
        val finishMs: Long,
    )

    private var model: OnlineSpeechDenoiser? = null
    private var unavailable = false
    private val enhanced = FloatArray(22 * recordingRate)
    private val blend = SpeechBlend(enhanced)
    private var firstVoice = -1
    private var written = 0
    private var received = 0
    private var lastVoice = 0
    private var workNs = 0L
    private var earlyUsed = false

    private fun guarded(action: () -> Unit) {
        if (unavailable) return
        val start = SystemClock.elapsedRealtimeNanos()
        try {
            action()
        } catch (_: Exception) {
            close()
        } catch (_: LinkageError) {
            close()
        } finally {
            workNs += SystemClock.elapsedRealtimeNanos() - start
        }
    }

    fun begin() {
        firstVoice = -1
        written = 0
        received = 0
        lastVoice = 0
        workNs = 0L
        earlyUsed = false
        guarded {
            val existing = model
            if (existing != null) existing.reset()
            else {
                val cfg = OnlineSpeechDenoiserConfig()
                cfg.model.gtcrn.model = "denoise/gtcrn_simple.onnx"
                cfg.model.numThreads = 1
                val net = OnlineSpeechDenoiser(assets, cfg)
                model = net
                check(net.sampleRate == recordingRate && net.frameShiftInSamples == 256)
            }
        }
    }

    private fun collect(samples: FloatArray) {
        check(samples.size <= enhanced.size - written && samples.all { it.isFinite() })
        samples.copyInto(enhanced, written)
        written += samples.size
    }

    fun feed(pcm: ByteArray, voiced: Boolean = true) = guarded {
        check(pcm.size % 2 == 0)
        if (voiced && firstVoice < 0) firstVoice = received
        received += pcm.size / 2
        if (voiced) lastVoice = received
        val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val block = FloatArray(input.remaining()) { input.get() / 32768f }
        collect(checkNotNull(model).run(block, recordingRate).samples)
    }

    private fun mix(raw: ByteArray): ByteArray? {
        if (received * 2 != raw.size || received - written !in 0..511) return null
        return blend.mix(raw, firstVoice, lastVoice)
    }

    fun snapshot(raw: ByteArray): ByteArray {
        var audio: ByteArray? = null
        guarded { audio = mix(raw) }
        earlyUsed = audio != null
        return audio ?: raw
    }

    fun finish(raw: ByteArray): Result {
        val before = workNs
        var audio: ByteArray? = null
        guarded { audio = mix(raw) }
        return Result(audio, earlyUsed, workNs / 1000000, (workNs - before) / 1000000)
    }

    override fun close() {
        unavailable = true
        enhanced.fill(0f)
        val old = model
        model = null
        runCatching { old?.release() }
    }
}

/** Only the recognizer receives the blend. Sample indices refer to the original capture. */
internal class SpeechBlend(private val enhanced: FloatArray) {
    private val frame = recordingRate / 50 // 20 ms
    private val weakPower = frame * 128.0 * 128.0 // approximately -48 dBFS RMS

    // In a quiet room the model can change a consonant more than the estimated
    // noise. Limit that change using the fifth percentile of frame power. A large
    // residual (including intermittent noise) keeps the original 45% blend.
    private fun levels(pcm: ShortBuffer, stop: Int): FloatArray? {
        val frames = stop / frame
        if (frames == 0) return null
        val power = DoubleArray(frames)
        val residual = FloatArray(frames)
        var weak = false
        var total = 0.0
        var change = 0.0
        for (f in 0 until frames) {
            var input = 0.0
            var difference = 0.0
            for (i in f * frame until (f + 1) * frame) {
                val raw = pcm[i].toDouble()
                val delta = enhanced[i] * 32768.0 - raw
                input += raw * raw
                difference += delta * delta
            }
            if (input < weakPower) weak = true
            power[f] = input
            residual[f] = difference.toFloat()
            total += input
            change += difference
        }
        if (total == 0.0) return null
        val quiet = frames >= 20 && change < 0.09 * 0.09 * total
        if (!quiet && !weak) return null
        val floor = if (quiet) power.sortedArray()[frames / 20] else 0.0
        // Fade out the limiter for a residual between 6% and 9% of input RMS.
        val release = if (quiet) ((sqrt(change / total) - 0.06) / 0.03).coerceIn(0.0, 1.0) else 1.0
        for (f in residual.indices) {
            val limit = sqrt(floor / maxOf(1f, residual[f])).coerceIn(0.1, 1.0)
            // Intermittent noise can disable the global limiter for an entire
            // turn. Limit model changes locally on low-energy words as well.
            val local =
                if (power[f] < weakPower) 0.2 * sqrt(power[f] / maxOf(1f, residual[f])) else 1.0
            residual[f] = minOf(local, limit + release * (1.0 - limit)).toFloat()
        }
        return residual
    }

    // Keep the last 400 ms of voiced input and any following quiet words
    // intact. This covers the model's incomplete hop and lookahead too.
    // The boundary follows VAD, even with a nonzero ambient tail. A resumed
    // word moves it again. Never append model padding to the ASR request.
    fun mix(raw: ByteArray, firstVoice: Int, lastVoice: Int): ByteArray? {
        val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var end = lastVoice
        while (end > 0 && pcm[end - 1].toInt() == 0) end--
        val stop = end - 400 * 16
        var first = 0
        while (first < stop && pcm[first].toInt() == 0) first++
        // VAD can latch late. Keep the end of pre-roll and the first 100 ms
        // of voiced audio raw, even if the model suppresses a quiet onset.
        val onsetStart = maxOf(0, firstVoice - 120 * 16)
        val onsetEnd = firstVoice + 100 * 16
        if (first >= stop || firstVoice < 0 || (first >= onsetStart && stop <= onsetEnd))
            return null
        val out = raw.copyOf()
        val result = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val gains = levels(pcm, stop)
        var i = first
        while (i < stop) {
            val original = pcm[i].toInt()
            // Preserve digital gaps exactly. Isolated zero crossings are normal speech.
            if (original == 0) {
                var next = i + 1
                while (next < stop && pcm[next].toInt() == 0) next++
                if (next - i >= recordingRate / 1000) {
                    i = next
                    continue
                }
            }
            // Interpolate from frame centre to centre, then fade into the raw tail.
            val distance = maxOf(onsetStart - i, i - onsetEnd, 0)
            val fade = minOf(frame, distance, stop - i)
            var wet = 0.45f * fade / frame
            if (gains != null) {
                val position = maxOf(0, i - frame / 2)
                val left = minOf(position / frame, gains.lastIndex)
                val right = minOf(left + 1, gains.lastIndex)
                wet *= gains[left] + (gains[right] - gains[left]) * (position % frame) / frame
            }
            val value = original * (1f - wet) + enhanced[i].coerceIn(-1f, 1f) * 32768f * wet
            result.put(i, value.roundToInt().coerceIn(-32768, 32767).toShort())
            i++
        }
        return out
    }
}
