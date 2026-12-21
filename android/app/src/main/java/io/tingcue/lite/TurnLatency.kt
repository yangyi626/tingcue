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
        val counts = row.optJSONObject("requests") ?: return "unknown"
        val requests = if (counts.has("tts")) counts.ms("tts") else 0L
        val submitted = t.ms("ttsRequestMs") != null
        return when {
            local.isEmpty() && requests == 1L && submitted -> "live"
            local.size == 1 && requests == 0L && !submitted && !t.has("ttsFirstPacketMs") ->
                local.single()
            else -> "unknown"
        }
    }

    fun describe(row: JSONObject): JSONObject {
        val path = source(row)
        val result = obj("ttsPath" to path)
        val t = row.optJSONObject("timings") ?: return result
        // Acquisition with no connect attempt suggests a pooled socket. A new
        // connection alone does not establish that the app itself was cold.
        val wire = row.optJSONObject("transport")
        fun connection(stage: String) =
            when (wire?.optJSONObject(stage)?.opt("connectAttempted")) {
                true -> "connect"
                false -> "pooled"
                else -> "unknown"
            }
        val asrStage =
            if (
                t.ms("earlyAsrMs") != null &&
                    t.ms("earlyAsrMs") == t.ms("asrStartMs") &&
                    wire?.has("asr") != true
            )
                "earlyAsr"
            else "asr"
        result.put("asrConnection", connection(asrStage))
        (wire?.optJSONObject(asrStage)?.opt("firstTrackedCall") as? Boolean)?.let {
            result.put("asrWasFirstTrackedCall", it)
        }
        result.put("decisionConnection", connection("screen"))
        result.put("cueConnection", connection("cue"))
        result.put("ttsConnection", connection("tts"))
        result.put(
            "preparedLookup",
            when {
                path == "prepared" -> "hit"
                t.ms("preparedOfferMs") == null -> "none"
                path == "unknown" -> "unknown"
                else -> "miss"
            },
        )
        fun interval(name: String, from: String, to: String) {
            val start = t.ms(from) ?: return
            val end = t.ms(to) ?: return
            if (end >= start) result.put(name, end - start)
        }
        interval("asrQueueMs", "asrQueuedMs", "asrStartMs")
        interval("asrWorkMs", "asrStartMs", "asrDoneMs")
        val confirm = t.ms("confirmedMs")?.takeIf { it >= 0 }
        val start = t.ms("asrStartMs")
        val done = t.ms("asrDoneMs")
        if (confirm != null && done != null && (start == null || start <= done)) {
            val input = maxOf(confirm, done)
            result.put("inputReadyMs", input)
            t.ms("decisionReadyMs")
                ?.takeIf { it >= input }
                ?.let { result.put("inputToDecisionMs", it - input) }
        }
        interval("sentenceToSubmitMs", "sentenceReadyMs", "ttsSubmitMs")
        if (confirm != null && start != null) {
            val queued = t.ms("asrQueuedMs")
            if (queued != null && queued <= start)
                result.put("asrQueueAfterVadMs", (start - maxOf(confirm, queued)).coerceAtLeast(0L))
            if (done != null && start <= done)
                result.put("asrOverlapMs", (minOf(done, confirm) - start).coerceAtLeast(0L))
        }
        interval("verifyMs", "verifyStartMs", "verifyDoneMs")
        interval("isolationMs", "isolateStartMs", "isolateDoneMs")
        interval("screenQueueMs", "screenQueuedMs", "screenWorkerMs")
        interval("screenWorkMs", "screenWorkerMs", "decisionReadyMs")
        interval("decisionHandoffMs", "decisionReadyMs", "approvedMs")
        interval("searchMs", "retrievalStartMs", "retrievedMs")
        interval("cueQueueMs", "cueQueuedMs", "retrievalStartMs")
        interval("toFirstTextMs", "cueStartMs", "firstTextMs")
        interval("finishTextMs", "firstTextMs", "sentenceReadyMs")
        interval("generationMs", "cueStartMs", "sentenceReadyMs")
        interval("pickupWaitMs", "quoteWaitMs", "quoteResumeMs")
        interval("ttsQueueMs", "ttsSubmitMs", "ttsRequestMs")
        interval("requestToPacketMs", "ttsRequestMs", "ttsFirstPacketMs")
        interval("packetToAudioMs", "ttsFirstPacketMs", "audioReadyMs")
        interval("synthesisMs", "ttsRequestMs", "audioReadyMs")
        interval("audioToWriteMs", "audioReadyMs", "ttsFirstWriteMs")
        interval("writeToHeadMs", "ttsFirstWriteMs", "ttsStartMs")
        interval("playerMs", "audioReadyMs", "ttsStartMs")
        interval("submitToHeadMs", "ttsSubmitMs", "ttsStartMs")
        interval("playoutMs", "ttsStartMs", "ttsFinishedMs")

        if (row.optString("result") != "PLAYED") return result
        val player = t.ms("ttsStartMs") ?: return result
        val submit = t.ms("ttsSubmitMs") ?: return result
        if (submit !in 0..player || (t.ms("ttsFinishedMs") ?: return result) < player) return result
        if (confirm != null && done != null && (start == null || start <= done)) {
            criticalPath(t, path, confirm, done, submit, player)?.let {
                result.put("criticalPath", it)
            }
        }

        // A joint call has no independent permission timestamp. Keep its first text
        // and all subsequent local checks; remove only the wait to finish the line.
        // For a separate call, keep any time hidden behind the actual floor decision.
        val ready = t.ms("sentenceReadyMs") ?: return result
        val approval = t.ms("approvedMs")
        if (approval != null && approval in 0..submit && ready in 0..submit)
            result.put("dispatchMs", submit - maxOf(approval, ready))
        val begin = t.ms("cueStartMs") ?: return result
        val first = t.ms("firstTextMs") ?: return result
        if (begin !in 0..first || first > ready || ready > submit) return result
        val joint =
            t.ms("jointDecisionMs")?.let { it in 0..begin } == true &&
                row.optJSONObject("requests")?.optInt("cue", 0) == 0
        val floor = if (joint) first else approval ?: return result
        if (floor !in 0..submit) return result
        val saved = (ready - maxOf(begin, floor)).coerceAtLeast(0L)
        return result
            .put("estimateBasis", if (joint) "AFTER_FIRST_TEXT" else "AFTER_APPROVAL")
            .put("generationWaitMs", saved)
            .put("playerWithoutGenerationWaitMs", player - saved)
    }

    // Only this partition is additive within a row. Verification, retrieval and the
    // joint decision may overlap other work. Keep them inside inputToSubmitMs.
    private fun criticalPath(
        t: JSONObject,
        path: String,
        confirm: Long,
        asr: Long,
        submit: Long,
        player: Long,
    ): JSONObject? {
        val input = maxOf(confirm, asr)
        val selected =
            when (path) {
                "live" -> t.ms("ttsRequestMs")
                "unknown" -> null
                else -> t.ms(path + "VoiceMs")
            } ?: return null
        val audio = t.ms("audioReadyMs") ?: return null
        val write = t.ms("ttsFirstWriteMs") ?: return null
        if (
            input > submit ||
                submit > selected ||
                selected > audio ||
                audio > write ||
                write > player
        )
            return null
        if (path == "live" && (t.ms("ttsFirstPacketMs") ?: return null) !in selected..audio)
            return null
        return obj(
            "vadMs" to confirm,
            "asrAfterVadMs" to input - confirm,
            "inputToSubmitMs" to submit - input,
            "queueAndLookupMs" to selected - submit,
            "sourceToAudioMs" to audio - selected,
            "audioToWriteMs" to write - audio,
            "writeToHeadMs" to player - write,
        )
    }
}
