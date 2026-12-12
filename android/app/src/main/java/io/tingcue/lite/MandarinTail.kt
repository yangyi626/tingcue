package io.tingcue.lite

import com.k2fsa.sherpa.onnx.OnlineRecognizer

/** Bounded acoustic second look at an unfinished word, using the existing model only. */
internal class MandarinTail {
    // Keep 2.4 s of features' input, plus the endpoint detector's silence.
    private val ring = FloatArray(3 * recordingRate)
    private var size = 0
    private var end = 0

    fun reset() {
        size = 0
        end = 0
    }

    fun add(samples: FloatArray) {
        val part = minOf(samples.size, ring.size - end)
        samples.copyInto(ring, end, 0, part)
        if (part < samples.size) samples.copyInto(ring, 0, part)
        end = (end + samples.size) % ring.size
        size = minOf(size + samples.size, ring.size)
    }

    fun preview(model: OnlineRecognizer, first: String, silence: Int): String =
        if (shortQuestion.containsMatchIn(first)) verify(model, first, silence) else first

    fun verify(model: OnlineRecognizer, first: String, silence: Int): String {
        if (first.length < 4 || (silence >= 6400 && !shortQuestion.containsMatchIn(first)))
            return first
        val count = minOf(size - silence, 38400)
        if (count < 9600) return first
        // Anchor the second decode at the last voiced frame, not the variable
        // start of the utterance. Right padding is synthetic and never saved.
        val audio = FloatArray(1600 + count + 19200)
        val start = (end - silence - count + ring.size) % ring.size
        val n = minOf(count, ring.size - start)
        ring.copyInto(audio, 1600, start, start + n)
        if (n < count) ring.copyInto(audio, 1600 + n, 0, count - n)
        val stream = model.createStream()
        try {
            stream.acceptWaveform(audio, recordingRate)
            stream.inputFinished()
            while (model.isReady(stream)) model.decode(stream)
            return extended(first, model.getResult(stream).text.trim())
        } finally {
            stream.release()
        }
    }

    companion object {
        private val shortQuestion = Regex("(?:什么|哪个|哪些|怎么|如何|为什么|哪种|哪项|多少).?$")

        // Only an overlapping acoustic hypothesis can extend a suffix. Never
        // replace an existing word or extend prices, quantities or negation.
        internal fun extended(first: String, replay: String): String {
            // A replay can start mid-word. Compare the stable part nearest the
            // end instead of requiring its first, potentially partial syllable.
            for (extra in 0..2) {
                val overlap = replay.dropLast(extra)
                if (first.length < 4 || overlap.length < 4 || !first.endsWith(overlap.takeLast(4)))
                    continue
                val suffix = replay.takeLast(extra)
                if (
                    suffix.length !in 1..2 ||
                        suffix.any {
                            it !in '\u4e00'..'\u9fff' ||
                                it in "零〇一二两三四五六七八九十百千万亿点半成元块角分年月日天周倍不没无非否别未莫"
                        }
                )
                    return first
                if (first.last().isDigit() || first.last() in "零一二两三四五六七八九十百千万亿点半") return first
                if (first.endsWith(suffix)) return first
                return first + suffix
            }
            return first
        }
    }
}
