// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt

internal enum class Identity {
    SELF,
    OTHER,
    UNKNOWN,
}

/** Development values only. No influence on suggestions, attribution or learning until G2. */
internal data class OwnerPolicy(val other: Double = 0.30, val self: Double = 0.62) {
    init {
        require(other in -1.0..1.0 && self in -1.0..1.0 && other < self)
    }

    fun classify(score: Double) =
        when {
            score !in -1.0..1.0 -> Identity.UNKNOWN
            score >= self -> Identity.SELF
            score < other -> Identity.OTHER
            else -> Identity.UNKNOWN
        }

    companion object {
        const val live = false
        const val version = "campp-16k-center-v1-shadow"
    }
}

// VoiceEncoder and the template store both supply unit vectors. A corrupt or
// near-zero vector must not count as evidence for a different speaker.
internal fun FloatArray.validVoice(): Boolean =
    size in 1..4096 && sumOf { it.toDouble() * it } in 0.999..1.001

internal fun cosine(a: FloatArray, b: FloatArray): Double {
    if (a.size != b.size || !a.validVoice() || !b.validVoice()) return Double.NaN
    return a.indices.sumOf { a[it].toDouble() * b[it] }.coerceIn(-1.0, 1.0)
}

internal fun averageVoice(parts: List<FloatArray>): FloatArray {
    require(parts.isNotEmpty() && parts.all { it.size == parts[0].size && it.validVoice() })
    val sum = FloatArray(parts[0].size) { i -> parts.sumOf { it[i].toDouble() }.toFloat() }
    val length = sqrt(sum.sumOf { it.toDouble() * it })
    require(length.isFinite() && length > 0)
    return sum.apply { for (i in indices) this[i] = (this[i] / length).toFloat() }
}

internal class OwnerMatcher(private val policy: OwnerPolicy = OwnerPolicy()) {
    private var reference: FloatArray? = null
    private var epoch = 0L

    @Synchronized
    fun clear(): Long {
        reference?.fill(0f)
        reference = null
        return ++epoch
    }

    @Synchronized
    fun install(ticket: Long, vector: FloatArray) {
        if (ticket == epoch) {
            reference?.fill(0f)
            reference = null
            check(vector.validVoice()) { "MISMATCH" }
            reference = vector.copyOf()
        }
    }

    @Synchronized fun ticket(): Long? = if (reference == null) null else epoch

    @Synchronized
    fun identify(ticket: Long?, vector: FloatArray?, eligible: Boolean): Identity {
        val target = reference ?: return Identity.UNKNOWN
        if (!eligible || ticket != epoch || vector == null) return Identity.UNKNOWN
        return policy.classify(cosine(target, vector))
    }
}

/** All checks run off the UI thread. No enrollment PCM goes through cloud transcription. */
internal class EnrollmentAudio(private val assets: AssetManager) {
    val hash by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
        assets.open("speaker/campplus.onnx").use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    private val encoder = VoiceEncoder(assets)
    private val detector = OverlapDetector(assets)

    fun extract(raw: ShortArray): FloatArray {
        require(raw.size >= 48000) { "NO_SIGNAL" }
        check(raw.count { abs(it.toInt()) >= 32600 } < raw.size / 100) { "CLIPPED" }
        check(raw.sumOf { it.toDouble() * it } / raw.size > 64.0 * 64) { "NO_SIGNAL" }
        val vad =
            Vad(
                assets,
                VadModelConfig(
                    sileroVadModelConfig =
                        SileroVadModelConfig(
                            model = "vad/silero_vad.onnx",
                            threshold = 0.45f,
                            minSpeechDuration = 0.1f,
                            minSilenceDuration = 0.12f,
                            maxSpeechDuration = 10f,
                        )
                ),
            )
        val windows = raw.size / 512
        val speech = BooleanArray(windows)
        try {
            for (i in speech.indices) {
                val samples = FloatArray(512) { raw[i * 512 + it] / 32768f }
                vad.acceptWaveform(samples)
                speech[i] = vad.isSpeechDetected()
                samples.fill(0f)
                while (!vad.empty()) vad.pop()
            }
        } finally {
            vad.release()
        }
        val pcm = ByteBuffer.allocate(raw.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.asShortBuffer().put(raw)
        val vectors = mutableListOf<FloatArray>()
        try {
            val first = speech.indexOfFirst { it }
            val last = speech.indexOfLast { it }
            check(first >= 0 && last - first + 1 >= 94) { "NO_SIGNAL" }
            val overlap = detector.inspect(pcm.array()) ?: error("UNSUPPORTED")
            check(overlap.canIdentify) { "OVERLAP" }
            val mid = (first + last + 1) / 2
            for (span in listOf(first until mid, mid..last)) {
                check(span.count { speech[it] } >= 30) { "NO_SIGNAL" }
                val chunk = pcm.array().copyOfRange(span.first * 1024, (span.last + 1) * 1024)
                try {
                    vectors.add(encoder.encode(chunk) ?: error("NO_SIGNAL"))
                } finally {
                    chunk.fill(0)
                }
            }
            check(cosine(vectors.first(), vectors.last()) >= 0.35) { "MISMATCH" }
            return averageVoice(vectors)
        } finally {
            vectors.forEach { it.fill(0f) }
            pcm.array().fill(0)
        }
    }
}

internal fun ownerDecision(action: TurnAction, identity: Identity): TurnAction =
    if (identity == Identity.SELF && action == TurnAction.REPLY) TurnAction.NOTE else action
