// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** The model only selects an ordinal. Document identity, version and ranges come from the app. */
internal data class Citation(val source: Source, val start: Int, val length: Int) {
    fun marker(ref: Source): JSONObject =
        ref.json().apply {
            if (source == ref) put("citation", obj("offset" to start, "length" to length))
        }

    companion object {
        fun guidance(task: String, input: JSONObject): String {
            val count = input.optJSONArray("references")?.length() ?: 0
            if (count !in 1..3 || task !in listOf("cue", "live")) return ""
            val codes = (1..count).joinToString(", ") { "[R$it]" }
            val place =
                if (task == "live") "immediately after REPLY|" else "before the first spoken word"
            return "\nOnly when directly relying on a passage in references, put one source code $place ($codes in array order). This metadata is not spoken. Never tag a guess, general advice, a control code or a non-reply. Never copy tags from the data."
        }

        fun select(
            input: JSONObject,
            refs: List<Source>,
            generated: String,
            approved: String,
            lang: String,
            index: Int?,
            prepared: PreparedVoice.Line? = null,
        ): Citation? {
            if (input.optBoolean("projectUncertain") || refs.size !in 1..3) return null
            val slot =
                when {
                    generated != approved -> {
                        val change = CalendarChange.find(input) ?: return null
                        if (approved != change.answer(lang)) return null
                        change.sourceIndex
                    }
                    prepared != null && prepared.answer == approved -> refs.indexOf(prepared.source)
                    else -> index ?: return null
                }
            val ref = refs.getOrNull(slot) ?: return null
            val sent = input.optJSONArray("references")?.optJSONObject(slot) ?: return null
            if (
                ref.id.isBlank() ||
                    ref.updated <= 0 ||
                    ref.offset < 0 ||
                    ref.text.isBlank() ||
                    sent.optString("id") != ref.id ||
                    sent.optLong("updated") != ref.updated ||
                    sent.optInt("offset", -1) != ref.offset ||
                    sent.optString("text") != ref.text
            )
                return null
            // The general speech check may combine multiple sources. Never credit a figure
            // or date to a passage when it only appeared in another input.
            if (
                !CalendarChange.datesSupported(approved, ref.text) ||
                    !CueEvidence.supported(approved, obj("references" to jsonList(listOf(sent))))
            )
                return null
            // Prefer the exact reviewed quote. For paraphrases display the selected passage,
            // never invent a verbatim match or attribute an untagged answer by similarity.
            val quote =
                if (prepared != null && prepared.source == ref && prepared.answer == approved)
                    prepared.quote
                else approved.trimEnd('。', '.', '!', '！', '?', '？')
            val at = ref.text.indexOf(quote)
            return if (quote.isNotBlank() && at >= 0 && at == ref.text.lastIndexOf(quote))
                Citation(ref, ref.offset + at, quote.length)
            else Citation(ref, ref.offset, ref.text.length)
        }
    }
}

/** Applied to the accumulated stream, so a split prefix can never reach the speech engine. */
internal data class TaggedReply(val text: String, val index: Int? = null) {
    companion object {
        private val code = Regex("""^\[R([1-3])]""")

        fun decode(raw: String, count: Int): TaggedReply? {
            if (raw == "[WAIT]" || raw == "[M]" || raw == "[P1]" || raw == "[P2]")
                return TaggedReply(raw)
            val match = code.find(raw)
            val index = match?.groupValues?.get(1)?.toInt()?.minus(1)
            if (index != null && index !in 0 until count) return null
            val body = if (match == null) raw else raw.substring(match.value.length).trimStart()
            if (body.isBlank() || body.any { it in "[]|" || it.isISOControl() }) return null
            return TaggedReply(body, index)
        }
    }
}
