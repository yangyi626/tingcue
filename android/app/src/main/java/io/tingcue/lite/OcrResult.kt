// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

internal object OcrResult {
    // Drop only paired layout tags. Bracketed numbers outside a box can be source data.
    private val boxes = Regex("""<[|｜]box[|｜]>[\s\S]*?<[|｜]/box[|｜]>""")
    private val refs = Regex("""<[|｜]ref[|｜]>[\s\S]*?<[|｜]/ref[|｜]>""")
    private val marker = Regex("""<[|｜]/?(?:ref|box)[|｜]>""")

    fun page(response: JSONObject): String {
        val pages = response.optJSONArray("pages") ?: error("ocrIncomplete")
        require(response.optInt("page_count") == 1 && pages.length() == 1) { "ocrIncomplete" }
        val page = pages.optJSONObject(0) ?: error("ocrIncomplete")
        require(page.optInt("index", -1) == 0 && page.optString("finish_reason") == "stop") {
            "ocrIncomplete"
        }
        val raw = page.opt("text") as? String ?: error("ocrIncomplete")
        val text = raw.replace(boxes, "").replace(refs, "").trim()
        require(!marker.containsMatchIn(text) && '\u0000' !in text) { "ocrIncomplete" }
        return text
    }
}
