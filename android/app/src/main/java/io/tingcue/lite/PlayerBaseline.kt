// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/**
 * Summarize retained, submitted replies only. The player cannot measure earbud latency or infer how
 * many questions should have been answered. Never retain user content.
 */
internal object PlayerBaseline {
    private const val targetMs = 2000L

    private fun JSONObject.ms(field: String) = (opt(field) as? Number)?.toLong()

    private data class Timed(val start: Long, val stages: LongArray?)

    private fun completed(row: JSONObject, live: Boolean): Timed? {
        if (row.optString("result") != "PLAYED") return null
        val times = row.getJSONObject("timings")
        val submit = times.ms("ttsSubmitMs") ?: return null
        val start = times.ms("ttsStartMs") ?: return null
        val finish = times.ms("ttsFinishedMs") ?: return null
        if (submit < 0 || start < submit || finish < start) return null
        val stages = if (live) liveStages(times, submit, start) else null
        return Timed(start, stages)
    }

    // Disjoint intervals from VAD end to player onset. The ASR request
    // overlaps endpoint confirmation, and retrieval can overlap generation.
    private fun liveStages(t: JSONObject, submit: Long, start: Long): LongArray? {
        val confirm = t.ms("confirmedMs") ?: return null
        val asr = t.ms("asrDoneMs") ?: return null
        val request = t.ms("ttsRequestMs") ?: return null
        val audio = t.ms("audioReadyMs") ?: return null
        val input = maxOf(confirm, asr)
        if (confirm < 0 || input > submit || submit > request || request > audio || audio > start)
            return null
        return longArrayOf(input, request - input, audio - request, start - audio)
    }

    private fun median(values: List<Long>): Double {
        val sorted = values.sorted()
        return (sorted[(values.size - 1) / 2].toDouble() + sorted[values.size / 2]) / 2
    }

    private fun group(rows: List<JSONObject>, live: Boolean = false): JSONObject {
        val timed = rows.mapNotNull { completed(it, live) }
        val times = timed.map { it.start }.sorted()
        val result =
            obj(
                "submitted" to rows.size,
                "measured" to times.size,
                "within2s" to times.count { it <= targetMs },
                "unfinished" to rows.count { it.optString("result") != "PLAYED" },
            )
        if (times.isNotEmpty()) {
            result.put("medianMs", median(times))
            result.put("p95Ms", times[(95 * times.size - 1) / 100])
        }
        val stages = timed.mapNotNull { it.stages }
        if (stages.isNotEmpty()) {
            // A counterfactual at the observed service times. Not a
            // hardware lower bound, and never a reason to bypass review.
            result.put("stageSamples", stages.size)
            result.put("overWithoutDecision", stages.count { it[0] + it[2] + it[3] > targetMs })
            listOf("input", "decision", "synthesis", "player").forEachIndexed { index, name ->
                result.put(name + "MedianMs", median(stages.map { it[index] }))
            }
        }
        return result
    }

    fun summarize(rows: List<JSONObject>): JSONObject {
        val submitted = rows.filter { it.optJSONObject("timings")?.ms("ttsSubmitMs") != null }
        val sources =
            submitted.groupBy { row ->
                val times = row.getJSONObject("timings")
                val local =
                    listOf("bundledVoiceMs", "sessionVoiceMs", "preparedVoiceMs").count {
                        times.ms(it) != null
                    }
                val calls = row.optJSONObject("requests")?.optInt("tts", 0)
                val requested = times.ms("ttsRequestMs")
                when {
                    local == 0 && calls == 1 && requested != null -> "live"
                    local == 1 && calls == 0 && requested == null -> "reused"
                    else -> "unknown"
                }
            }
        return obj(
            "total" to group(submitted),
            "live" to group(sources["live"].orEmpty(), true),
            "reused" to group(sources["reused"].orEmpty()),
            "unknown" to sources["unknown"].orEmpty().size,
            "replyWithoutSubmission" to
                rows.count {
                    it.optString("decision") == "REPLY" &&
                        it.optString("result") != "ALREADY_PLAYING" &&
                        it.optJSONObject("timings")?.ms("ttsSubmitMs") == null
                },
        )
    }
}
