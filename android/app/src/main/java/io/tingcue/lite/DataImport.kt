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
        require(format == "csv" || format == "tsv") { "dataInvalid" }
        validateTable(text, if (format == "tsv") '\t' else ',')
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

// Validate records in place so quoted newlines, escaped quotes, precision and offsets survive.
private fun validateTable(text: String, separator: Char) {
    var width = 0
    var columns = 1
    var quoted = false
    var closed = false
    var fieldStart = true
    var hasData = false
    var i = 0
    while (i <= text.length) {
        val c = text.getOrNull(i++) ?: '\n'
        if (quoted) {
            if (!c.isWhitespace() && c != '"') hasData = true
            if (c == '"') {
                if (text.getOrNull(i) == '"') i++
                else {
                    quoted = false
                    closed = true
                }
            }
            continue
        }
        when (c) {
            separator -> columns++
            '\r',
            '\n' -> {
                if (columns > 1 || !fieldStart) {
                    if (width == 0) width = columns
                    require(width > 1 && columns == width) { "dataInvalid" }
                }
                columns = 1
            }
            else -> {
                require(!closed && (c != '"' || fieldStart)) { "dataInvalid" }
                quoted = c == '"'
                fieldStart = false
                if (!c.isWhitespace() && !quoted) hasData = true
                continue
            }
        }
        fieldStart = true
        closed = false
    }
    require(!quoted && width > 1 && hasData) { "dataInvalid" }
}
