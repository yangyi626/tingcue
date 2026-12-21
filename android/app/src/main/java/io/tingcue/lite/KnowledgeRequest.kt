// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal fun knowledgeRequest(instructions: String, content: Any) =
    obj(
        "model" to "deepseek-flash",
        "stream" to false,
        "max_tokens" to 4096,
        "temperature" to 0,
        "thinking" to obj("type" to "disabled"),
        "response_format" to obj("type" to "json_object"),
        "messages" to
            JSONArray()
                .put(obj("role" to "system", "content" to instructions))
                .put(obj("role" to "user", "content" to content)),
    )

internal fun knowledgeFields(response: JSONObject, invalid: String): JSONObject {
    val choice = response.optJSONArray("choices")?.optJSONObject(0) ?: error("provider")
    check(choice.optString("finish_reason") == "stop") { invalid }
    val msg = choice.optJSONObject("message") ?: error(invalid)
    check(msg.isNull("refusal") || msg.optString("refusal").isBlank()) { invalid }
    val content = msg.opt("content") as? String ?: error(invalid)
    require('\u0000' !in content) { invalid }
    return runCatching {
            val tokens = JSONTokener(content)
            val fields = tokens.nextValue() as JSONObject
            check(tokens.nextClean() == '\u0000')
            fields
        }
        .getOrNull() ?: error(invalid)
}
