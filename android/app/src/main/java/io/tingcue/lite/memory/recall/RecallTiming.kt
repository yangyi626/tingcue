// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** Offline diagnostic over TurnMetrics offsets. No inference of acoustic onset from AudioTrack. */
internal object RecallTiming {
    fun audibleOnTime(externalOffsetMs: Long?) = externalOffsetMs?.let { it in 0L..2000L }

    fun firstProblem(row: JSONObject, expectedReply: Boolean): String {
        val times = row.optJSONObject("timings") ?: return "INPUT"
        val starts = row.optInt("starts", -1)
        if (starts > 1) return "DUPLICATE"
        if (!expectedReply && starts > 0) return "FALSE_START"
        fun checkStage(key: String, reason: String): String? {
            val at = (times.opt(key) as? Number)?.toLong() ?: return reason
            return if (at > 2000L) "${reason}_LATE" else null
        }
        checkStage("inputMs", "INPUT")?.let { return it }
        // Encoded-recording replays must provide the upstream trace. Direct PCM has no codec.
        if (row.optBoolean("recorded")) {
            checkStage("segmentMs", "SEGMENT")?.let { return it }
            checkStage("encodedMs", "ENCODE")?.let { return it }
            checkStage("savedMs", "SAVE")?.let { return it }
            checkStage("decodedMs", "DECODE")?.let { return it }
        }
        checkStage("asrDoneMs", "ASR")?.let { return it }
        checkStage("decisionReadyMs", "SCREEN")?.let { return it }
        if (!expectedReply && starts == 0 &&
            row.optString("decision") in listOf("NOTE", "BACKGROUND", "DROP", "PARTIAL")) return "NONE"
        if (!expectedReply || row.optString("decision") != "REPLY") return "SCREEN"
        checkStage("retrievedMs", "RECALL")?.let { return it }
        checkStage("sentenceReadyMs", "GENERATION")?.let { return it }
        if (times.has("routeLostMs")) return "ROUTE"
        checkStage("ttsSubmitMs", "SUBMIT")?.let { return it }
        checkStage("audioReadyMs", "SYNTHESIS")?.let { return it }
        checkStage("ttsStartMs", "PLAYBACK")?.let { return it }
        if (starts != 1 || times.getLong("ttsStartMs") < 0L) return "PLAYBACK"
        if (!row.isNull("playError")) return "INTERRUPTED"
        return "NONE"
    }
}
