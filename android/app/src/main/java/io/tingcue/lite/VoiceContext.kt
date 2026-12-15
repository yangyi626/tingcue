package io.tingcue.lite

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Only the model is shared across sessions. Inference runs on the screening worker. */
internal class VoiceEncoder(private val assets: AssetManager) {
    private val extractor by lazy {
        SpeakerEmbeddingExtractor(
            assets,
            SpeakerEmbeddingExtractorConfig(model = "speaker/campplus.onnx", numThreads = 2),
        )
    }

    fun warm() {
        extractor
    }

    @Synchronized
    fun encode(pcm: ByteArray): FloatArray? {
        // Very short responses contain little speaker evidence. Keep using their words.
        val count = minOf(pcm.size / 2, 64000)
        if (count < 24000) return null
        val offset = ((pcm.size / 2 - count) / 2) * 2
        val samples =
            ByteBuffer.wrap(pcm, offset, count * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(FloatArray(count) { samples.get() / 32768f }, 16000)
            stream.inputFinished()
            if (!extractor.isReady(stream)) return null
            val raw = extractor.compute(stream)
            val norm = sqrt(raw.sumOf { it.toDouble() * it }).toFloat()
            return if (norm.isFinite() && norm > 0) FloatArray(raw.size) { raw[it] / norm }
            else null
        } finally {
            stream.release()
        }
    }
}

internal enum class TurnAction {
    REPLY,
    NOTE,
    BACKGROUND,
    DROP,
    PARTIAL;

    fun afterInputGap(crosses: Boolean): TurnAction =
        if (crosses && (this == REPLY || this == NOTE)) PARTIAL else this
}

/** Ephemeral similarity hints, never names or a hard speaker blocklist. */
internal class VoiceContext {
    private val meeting = ArrayDeque<FloatArray>()
    private val background = ArrayDeque<FloatArray>()

    @Synchronized fun hasReference() = meeting.isNotEmpty() || background.isNotEmpty()

    @Synchronized
    fun hint(v: FloatArray?): String {
        if (v == null) return "unknown"
        fun best(bank: ArrayDeque<FloatArray>) =
            bank.maxOfOrNull { sample -> v.indices.sumOf { v[it].toDouble() * sample[it] } } ?: 0.0
        val m = best(meeting)
        val b = best(background)
        return when {
            m >= 0.60 && m - b >= 0.12 -> "similar_to_recent_meeting_voice"
            b >= 0.60 && b - m >= 0.12 -> "similar_to_recent_background_voice"
            else -> "unknown"
        }
    }

    @Synchronized
    fun observe(v: FloatArray?, action: TurnAction) {
        if (v == null || action == TurnAction.DROP || action == TurnAction.PARTIAL) return
        val bank = if (action == TurnAction.BACKGROUND) background else meeting
        if (bank.size == 12) bank.removeFirst()
        bank.addLast(v)
    }
}
