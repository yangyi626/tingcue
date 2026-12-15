// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.res.AssetManager
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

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
        received += pcm.size / 2
        if (voiced) lastVoice = received
        val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val block = FloatArray(input.remaining()) { input.get() / 32768f }
        collect(checkNotNull(model).run(block, recordingRate).samples)
    }

    // Keep the last 400 ms of voiced input and any following quiet words
    // intact. This covers the model's incomplete hop and lookahead too.
    // The boundary follows VAD, even with a nonzero ambient tail. A resumed
    // word moves it again. Never append model padding to the ASR request.
    private fun mix(raw: ByteArray): ByteArray? {
        if (received * 2 != raw.size || received - written !in 0..511) return null
        val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var end = lastVoice
        while (end > 0 && pcm[end - 1].toInt() == 0) end--
        val stop = end - 400 * 16
        var first = 0
        while (first < stop && pcm[first].toInt() == 0) first++
        if (first >= stop) return null
        val out = raw.copyOf()
        val result = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in first until stop) {
            val original = pcm[i].toInt()
            // Smooth the transition instead of switching mid-cycle.
            val wet = 0.45f * minOf(1f, (stop - i) / (20f * 16))
            val value = original * (1f - wet) + enhanced[i].coerceIn(-1f, 1f) * 32768f * wet
            result.put(i, value.roundToInt().coerceIn(-32768, 32767).toShort())
        }
        return out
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
