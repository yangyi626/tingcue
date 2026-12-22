// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** The origin of a trusted sample range. Never infer the clock from a missing index. */
internal enum class RecordingClock {
    FILE,
    BEAN_FILE,
    BEAN_SOURCE,
    BEAN_LIVE,
}

/**
 * A native lookup joins an authorized, current evidence revision to its exact recording. Cuts and
 * quiet intervals are on the retained PCM clock, before AAC priming and flushing.
 */
internal data class RecordingBinding(
    val evidence: EvidenceRef,
    val position: AudioRange,
    val parts: List<AudioPart>,
    val clock: RecordingClock = RecordingClock.FILE,
    val cuts: List<Long> = emptyList(),
    val quiet: List<QuietSpan> = emptyList(),
)

/**
 * Resolve off the capture thread. Never extrapolate from milliseconds, file size or an adjacent
 * turn. A single AudioRange cannot represent a splice across missing source audio.
 */
internal class RecordingLocator(
    private val resolve: (EvidenceRef) -> RecordingBinding?,
    private val invalidated: (RecordingBinding) -> Boolean,
) : AudioLocator {
    override fun locate(source: EvidenceRef): AudioRange? =
        try {
            resolve(source)
                ?.takeIf { it.evidence == source && !invalidated(it) }
                ?.let { binding ->
                    binding.map()?.takeIf { result ->
                        (source.audio == null || source.audio == result) && !invalidated(binding)
                    }
                }
        } catch (_: java.io.IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

    private fun RecordingBinding.map(): AudioRange? {
        val dir = parts.firstOrNull()?.file?.parentFile ?: return null
        if (dir.name != position.recordingId) return null
        var saved = 0L
        for (part in parts) {
            if (
                part.start != saved ||
                    part.count !in 1..segmentSamples ||
                    part.file.parentFile != dir ||
                    part.file.name != "$saved-${part.count}.m4a"
            )
                return null
            saved += part.count
        }
        val result =
            if (clock == RecordingClock.FILE) position
            else {
                var next = position.startSample
                var fileEnd = -1L
                var sourceEnd = -1L
                var broken = false
                BeanIndex.recover(dir, saved, { invalidated(this) }) { span ->
                    val origin =
                        when (clock) {
                            RecordingClock.BEAN_SOURCE -> span.source
                            RecordingClock.BEAN_LIVE -> span.live ?: return@recover
                            else -> span.file
                        }.toLong()
                    if (next >= position.endSample || next !in origin until origin + span.count)
                        return@recover
                    val offset = next - origin
                    val n = minOf(span.count - offset, position.endSample - next)
                    if (
                        fileEnd >= 0 &&
                            (fileEnd != span.file + offset || sourceEnd != span.source + offset)
                    )
                        broken = true
                    fileEnd = span.file + offset + n
                    sourceEnd = span.source + offset + n
                    next += n
                }
                if (broken || next != position.endSample) return null
                position.copy(
                    startSample = fileEnd - (next - position.startSample),
                    endSample = fileEnd,
                )
            }
        val start = result.startSample
        val end = result.endSample
        if (end > saved || cuts.any { it > start && it < end }) return null
        if (quiet.any { it.zero && it.sample < end && it.end > start }) return null
        for (part in parts) {
            if (part.start >= end) break
            if (
                part.start + part.count > start &&
                    (!part.file.isFile || !part.file.canRead() || part.file.length() == 0L)
            )
                return null
        }
        return result
    }
}
