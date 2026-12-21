// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** Only derive a timestamp from the beginning of a real transcript line. */
private val timestamp = Regex("""(?m)^\[(\d+:[0-5]\d)] """)

internal fun transcriptStamp(id: String, chunk: String, at: Int): String? {
    if (!id.startsWith("media-") && !id.startsWith("rec-")) return null
    return timestamp
        .findAll(chunk)
        .takeWhile { it.range.first <= at }
        .lastOrNull()
        ?.groupValues
        ?.get(1)
}

private val number = Regex("""[+-]?\d+(?:[.,:/-]\d+)*%?""")
private val csvNumber = Regex("""[+-]?\d+(?:[.:/-]\d+)*%?""")

internal fun supportedFigures(
    source: String,
    details: List<String>,
    csv: Boolean = false,
): Boolean {
    val figure = if (csv) csvNumber else number
    val numbers = figure.findAll(source).map { it.value }.toSet()
    return details.all { field -> figure.findAll(field).all { it.value in numbers } }
}

// Bounded, on-demand index of explicit decisions in saved project notes. Never read raw
// turns, pending reviews or checklists. A quote stays an excerpt, never a new indexed claim.
private val sentence = Regex("""[^\n。！？!?]+[。！？!?]?""")
private val subject =
    Regex(
        """^([\p{L}\p{N} _-]{1,32}?)(?:已?改到|已?改为|延期至|推迟至|定于|不在|取消|决定|更正为|暂定|确认|必须|不得|未通过|通过| (?:moved to|rescheduled to|changed to|is scheduled for|on|cancelled|must|requires|postponed to|corrected to) )""",
        RegexOption.IGNORE_CASE,
    )

private data class ProjectNote(
    val id: String,
    val updated: Long,
    val body: String,
    val created: Long,
)

internal fun projectExcerpts(db: Library): List<JSONObject> =
    db.readRows(
            """SELECT d.id,d.updated,substr(d.body,1,12001),d.created FROM docs d
        WHERE d.enabled=1 AND d.project<>'' AND d.kind IN ('meeting','note','image')
        AND NOT EXISTS(SELECT 1 FROM meetings m WHERE m.id=d.id AND m.state<>'archived')
        ORDER BY d.updated DESC,d.id LIMIT 200"""
        ) { row ->
            ProjectNote(row.getText(0), row.getLong(1), row.getText(2), row.getLong(3))
        }
        // Run text matching after releasing the shared database reader.
        .flatMap { note ->
            sentence
                .findAll(note.body)
                .mapNotNull { match ->
                    val quote = match.value.trim()
                    if (
                        quote.length !in 3..240 ||
                            quote.endsWith('?') ||
                            quote.endsWith('？') ||
                            match.range.last >= 12000
                    )
                        return@mapNotNull null
                    val name =
                        subject.find(quote)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                    obj(
                        "id" to note.id,
                        "updated" to note.updated,
                        "created" to note.created,
                        "excerpt" to true,
                        "concept" to name,
                        "statement" to quote,
                        "quote" to quote,
                        "length" to quote.length,
                        "offset" to match.range.first + match.value.indexOf(quote),
                    )
                }
                .take(12)
                .toList()
        }
