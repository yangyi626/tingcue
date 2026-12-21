// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject

// Validate before JSONObject collapses duplicate names. Never log a response or a field name.
internal fun checkedReviewResponse(bytes: ByteArray): JSONObject {
    require(bytes.size <= 65536) { "provider" }
    val raw = bytes.decodeToString(throwOnInvalidSequence = true)
    JsonReader(raw.reader()).use { reader ->
        fun consume(depth: Int) {
            require(depth <= 32) { "provider" }
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val names = HashSet<String>()
                    while (reader.hasNext()) {
                        require(names.add(reader.nextName())) { "provider" }
                        consume(depth + 1)
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) consume(depth + 1)
                    reader.endArray()
                }
                JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> reader.nextNull()
                else -> error("provider")
            }
        }
        require(reader.peek() == JsonToken.BEGIN_OBJECT) { "provider" }
        consume(0)
        require(reader.peek() == JsonToken.END_DOCUMENT) { "provider" }
    }
    return JSONObject(raw)
}
