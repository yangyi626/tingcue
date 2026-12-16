// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.JsonReader
import android.util.JsonToken

internal val dataTypes =
    setOf("text/csv", "text/tab-separated-values", "application/json", "application/csv")

internal fun dataFormat(name: String, type: String?) =
    when (val ext = name.substringAfterLast('.', "").lowercase()) {
        "csv",
        "tsv",
        "json" -> ext
        else ->
            when (type) {
                "text/tab-separated-values" -> "tsv"
                "application/json" -> "json"
                "text/csv",
                "application/csv" -> "csv"
                else -> null
            }
    }

// Validate without converting large integers to doubles or reserializing the evidence.
internal fun validateData(text: String, format: String) {
    if (format != "json") {
        require(text.contains(if (format == "tsv") '\t' else ',')) { "dataInvalid" }
        return
    }
    try {
        JsonReader(text.reader()).use { reader ->
            var depth = 0
            require(
                reader.peek() == JsonToken.BEGIN_ARRAY || reader.peek() == JsonToken.BEGIN_OBJECT
            )
            while (reader.peek() != JsonToken.END_DOCUMENT) {
                when (reader.peek()) {
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        depth++
                    }
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        depth++
                    }
                    JsonToken.END_ARRAY -> {
                        reader.endArray()
                        depth--
                    }
                    JsonToken.END_OBJECT -> {
                        reader.endObject()
                        depth--
                    }
                    JsonToken.NAME -> reader.nextName()
                    else -> reader.skipValue()
                }
                require(depth <= 64)
            }
            require(depth == 0)
        }
    } catch (_: Exception) {
        error("dataInvalid")
    }
}
