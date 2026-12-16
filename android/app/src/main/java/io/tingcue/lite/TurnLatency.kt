// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/**
 * Device-clock intervals only. Negative speculative ASR offsets are valid. Concurrent intervals may
 * overlap. Never add their percentiles or treat them as acoustic timing.
 */
internal object TurnLatency {
    private fun JSONObject.ms(name: String) = (opt(name) as? Number)?.toLong()

    fun source(row: JSONObject): String {
        val t = row.optJSONObject("timings") ?: return "unknown"
        val local = listOf("prepared", "session", "bundled").filter { t.ms(it + "VoiceMs") != null }
        val requests = row.optJSONObject("requests")?.optInt("tts", 0)
        val submitted = t.ms("ttsRequestMs") != null
        return when {
            local.isEmpty() && requests == 1 && submitted -> "live"
            local.size == 1 && requests == 0 && !submitted -> local.single()
            else -> "unknown"
        }
    }

    fun describe(row: JSONObject): JSONObject {
        val t = row.getJSONObject("timings")
        val result = obj("ttsPath" to source(row))
        fun interval(name: String, from: String, to: String) {
            val start = t.ms(from) ?: return
            val end = t.ms(to) ?: return
            if (end >= start) result.put(name, end - start)
        }
        interval("asrQueueMs", "asrQueuedMs", "asrStartMs")
        interval("asrWorkMs", "asrStartMs", "asrDoneMs")
        interval("verifyMs", "verifyStartMs", "verifyDoneMs")
        interval("screenQueueMs", "screenQueuedMs", "screenWorkerMs")
        interval("screenWorkMs", "screenWorkerMs", "decisionReadyMs")
        interval("searchMs", "retrievalStartMs", "retrievedMs")
        interval("cueQueueMs", "cueQueuedMs", "retrievalStartMs")
        interval("toFirstTextMs", "cueStartMs", "firstTextMs")
        interval("finishTextMs", "firstTextMs", "sentenceReadyMs")
        interval("ttsQueueMs", "ttsSubmitMs", "ttsRequestMs")
        interval("synthesisMs", "ttsRequestMs", "audioReadyMs")
        interval("playerMs", "audioReadyMs", "ttsStartMs")

        // A joint call has no independent permission timestamp. Keep its first text
        // and all subsequent local checks; remove only the wait to finish the line.
        // For a separate call, keep any time hidden behind the actual floor decision.
        if (row.optString("result") != "PLAYED") return result
        val player = t.ms("ttsStartMs") ?: return result
        val submit = t.ms("ttsSubmitMs") ?: return result
        val ready = t.ms("sentenceReadyMs") ?: return result
        val begin = t.ms("cueStartMs") ?: return result
        val first = t.ms("firstTextMs") ?: return result
        if (
            begin !in 0..first ||
                first > ready ||
                ready > submit ||
                submit > player ||
                (t.ms("ttsFinishedMs") ?: return result) < player
        )
            return result
        val joint =
            t.ms("jointDecisionMs")?.let { it in 0..begin } == true &&
                row.optJSONObject("requests")?.optInt("cue", 0) == 0
        val floor = if (joint) first else t.ms("approvedMs") ?: return result
        if (floor !in 0..submit) return result
        val saved = (ready - maxOf(begin, floor)).coerceAtLeast(0L)
        return result
            .put("estimateBasis", if (joint) "AFTER_FIRST_TEXT" else "AFTER_APPROVAL")
            .put("playerWithoutGenerationWaitMs", player - saved)
    }
}
