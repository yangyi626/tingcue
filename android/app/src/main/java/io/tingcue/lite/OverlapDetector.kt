// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.res.AssetManager
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.exp

/** Acoustic evidence only. Speaker slots are local to each window, never identities. */
internal data class OverlapEvidence(
    val sharePermille: Int,
    val longestFrames: Int,
    val workMs: Long,
) {
    val detected
        get() = sharePermille >= 150 && longestFrames >= 14

    // Strong overlap can preserve a correct answer while corrupting a name or time.
    val sessionOnly
        get() = detected && sharePermille >= 500
}

private object OverlapRuntime {
    @Volatile private var loaded: Boolean? = null

    @Synchronized
    fun ready(assets: AssetManager): Boolean {
        loaded?.let {
            return it
        }
        return runCatching {
                System.loadLibrary("tingcue_overlap")
                assets.open("overlap/segment.onnx").use { loadModel(it.readBytes()) }
            }
            .getOrDefault(false)
            .also { loaded = it }
    }

    private external fun loadModel(bytes: ByteArray): Boolean

    external fun predict(wave: FloatArray): FloatArray?
}

internal class OverlapDetector(private val assets: AssetManager) {
    fun warm() {
        OverlapRuntime.ready(assets)
    }

    fun inspect(pcm: ByteArray): OverlapEvidence? {
        val count = pcm.size / 2
        if (pcm.size % 2 != 0 || count !in 16000..(22 * 16000)) return null
        val start = SystemClock.elapsedRealtime()
        if (!OverlapRuntime.ready(assets)) return null
        val raw = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        // The encoder was trained on 10 s windows. Cover long turns without
        // stitching local speaker IDs or missing an overlap at a window edge.
        val width = minOf(count, 160000)
        val step = width - 16000
        var offset = 0
        var strongest: OverlapEvidence? = null
        while (true) {
            val wave = FloatArray(width) { raw.get(offset + it) / 32768f }
            val score = summarize(FloatBuffer.wrap(OverlapRuntime.predict(wave) ?: return null))
            if (
                strongest == null || score.detected || score.sharePermille > strongest.sharePermille
            )
                strongest = score
            if (score.detected || offset + width == count) break
            offset = minOf(offset + step, count - width)
        }
        return strongest?.copy(workMs = SystemClock.elapsedRealtime() - start)
    }

    companion object {
        fun summarize(logProb: FloatBuffer): OverlapEvidence {
            val frames = logProb.remaining() / 7
            require(frames > 0 && logProb.remaining() == frames * 7)
            var hits = 0
            var run = 0
            var longest = 0
            repeat(frames) {
                // Powerset classes: silence, three individual speakers, three speaker pairs.
                logProb.position(logProb.position() + 4)
                var both = 0.0
                repeat(3) { both += exp(logProb.get().toDouble()) }
                require(both.isFinite() && both in 0.0..1.001)
                if (both >= 0.75) {
                    hits++
                    run++
                    longest = maxOf(longest, run)
                } else run = 0
            }
            return OverlapEvidence((1000 * hits + frames / 2) / frames, longest, 0)
        }
    }
}
