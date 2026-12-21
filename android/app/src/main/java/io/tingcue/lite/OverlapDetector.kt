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
    // Sequential speakers can produce a readable transcript but a mixed embedding.
    // This stricter check is for identity only, never a veto on a question.
    val canIdentify: Boolean = false,
) {
    // Roughly half a second of continuous, high-confidence double talk can obscure
    // a short question even when the rest of a ten-second window is clean.
    val detected
        get() = (sharePermille >= 150 && longestFrames >= 14) || longestFrames >= 30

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
        val strongest =
            scan(count) { offset, width ->
                val wave = FloatArray(width) { raw.get(offset + it) / 32768f }
                try {
                    OverlapRuntime.predict(wave)?.let { summarize(FloatBuffer.wrap(it)) }
                } catch (_: IllegalArgumentException) {
                    null
                } finally {
                    wave.fill(0f)
                }
            }
        return strongest?.copy(workMs = SystemClock.elapsedRealtime() - start)
    }

    companion object {
        // Speaker numbers and runs are local to a window. Do not sum shared frames.
        // A moderate first hit still needs the tail checked before granting archive rights.
        internal fun scan(count: Int, window: (Int, Int) -> OverlapEvidence?): OverlapEvidence? {
            require(count in 16000..(22 * 16000))
            val width = minOf(count, 160000)
            // Inspect the final request first. At most three windows, with at least
            // one second in common even at the longest capture boundary.
            val last = count - width
            val offsets =
                when {
                    last == 0 -> intArrayOf(0)
                    last <= width - 16000 -> intArrayOf(last, 0)
                    else -> intArrayOf(last, 0, last / 2)
                }
            var best: OverlapEvidence? = null
            var canIdentify = true
            for (offset in offsets) {
                val score = window(offset, width) ?: return best?.takeIf { it.detected }
                if (score.sessionOnly) return score
                canIdentify = canIdentify && score.canIdentify
                if (
                    best == null ||
                        (score.detected && !best.detected) ||
                        (score.detected == best.detected &&
                            score.sharePermille > best.sharePermille)
                )
                    best = score
            }
            // A losing window can still veto identity. Never compare slot IDs across windows.
            return best?.copy(canIdentify = canIdentify)
        }

        fun summarize(logProb: FloatBuffer): OverlapEvidence {
            val frames = logProb.remaining() / 7
            require(frames > 0 && logProb.remaining() == frames * 7)
            var hits = 0
            var run = 0
            var longest = 0
            var lastSlot = 0
            var singleRun = 0
            var speakers = 0
            repeat(frames) {
                // Powerset classes: silence, three individual speakers, three speaker pairs.
                // A corrupt single-speaker or silence channel must not authorize an
                // embedding just because all three pair probabilities are small.
                var total = 0.0
                var both = 0.0
                var slot = 0
                repeat(7) { index ->
                    val score = logProb.get()
                    require(score.isFinite() && score <= 0f)
                    val probability = exp(score.toDouble())
                    total += probability
                    if (index in 1..3 && probability >= 0.75) slot = index
                    if (index >= 4) both += probability
                }
                require(total in 0.999..1.001)
                singleRun = if (slot == lastSlot) singleRun + 1 else 1
                lastSlot = slot
                if (slot != 0 && singleRun >= 14) speakers = speakers or (1 shl slot)
                if (both >= 0.75) {
                    hits++
                    run++
                    longest = maxOf(longest, run)
                } else run = 0
            }
            val share = (1000 * hits + frames / 2) / frames
            val single = speakers.countOneBits() == 1 && share < 150 && longest < 14
            return OverlapEvidence(share, longest, 0, canIdentify = single)
        }
    }
}
