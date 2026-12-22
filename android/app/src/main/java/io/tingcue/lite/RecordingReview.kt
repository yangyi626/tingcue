// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Unconfirmed speech and AI drafts have no entries in docs, idx, turns or personal memory. */
internal class RecordingReview(private val db: Library) {
    companion object {
        fun create(db: Library) {
            db.exec(
                """CREATE TABLE IF NOT EXISTS recording_jobs(
                meeting TEXT PRIMARY KEY REFERENCES recordings(meeting) ON DELETE CASCADE,
                ticket TEXT UNIQUE NOT NULL, options TEXT NOT NULL, phase TEXT NOT NULL,
                done INTEGER NOT NULL, total INTEGER NOT NULL, issue TEXT NOT NULL DEFAULT '')"""
            )
            db.exec(
                """CREATE TABLE IF NOT EXISTS recording_steps(
                ticket TEXT REFERENCES recording_jobs(ticket) ON DELETE CASCADE,
                stage TEXT, step INTEGER, value TEXT NOT NULL, PRIMARY KEY(ticket,stage,step))"""
            )
            db.exec(
                """CREATE TABLE IF NOT EXISTS recording_notes(
                meeting TEXT PRIMARY KEY REFERENCES recordings(meeting) ON DELETE CASCADE,
                doc TEXT UNIQUE NOT NULL REFERENCES docs(id) ON DELETE CASCADE)"""
            )
            // Process death does not renew permission to make billable calls.
            db.exec("UPDATE recording_jobs SET phase='paused' WHERE phase IN ('speech','analysis')")
            db.exec(
                "DELETE FROM recording_jobs WHERE meeting IN (SELECT meeting FROM recordings WHERE status NOT IN ('ready','interrupted'))"
            )
        }

        fun options(input: JSONObject, lang: String) =
            obj(
                "summary" to input.optBoolean("summary", true),
                "tasks" to input.optBoolean("tasks", true),
                "insights" to input.optBoolean("insights", true),
                "lang" to if (lang == "en") "en" else "zh",
            )

        fun stamp(ms: Long) = String.format(Locale.ROOT, "%02d:%02d", ms / 60000, ms / 1000 % 60)
    }

    fun list() =
        jsonList(
            db.readRows(
                """
        SELECT j.meeting, j.ticket,j.phase,j.done,j.total,j.issue,j.options,'' FROM recording_jobs j
        UNION ALL SELECT meeting,'','saved',0,0,'','{}',doc FROM recording_notes"""
            ) {
                obj(
                    "id" to it.getText(0),
                    "ticket" to it.getText(1),
                    "phase" to it.getText(2),
                    "done" to it.getLong(3),
                    "total" to it.getLong(4),
                    "issue" to it.getText(5),
                    "options" to JSONObject(it.getText(6)),
                    "doc" to it.getText(7),
                )
            }
        )

    private fun valid(id: String, ticket: String) =
        db.rows(
                """
        SELECT j.phase FROM recording_jobs j JOIN recordings r USING(meeting)
        WHERE j.meeting=? AND j.ticket=? AND r.status IN ('ready','interrupted')""",
                id,
                ticket,
            ) {
                it.getText(0)
            }
            .singleOrNull()

    fun discard(id: String, ticket: String) =
        synchronized(db) {
            check(valid(id, ticket) in setOf("paused", "failed", "review")) { "STALE" }
            db.exec("DELETE FROM recording_jobs WHERE ticket=?", ticket)
            true
        }

    private fun steps(ticket: String, stage: String) =
        db.readRows(
            "SELECT value FROM recording_steps WHERE ticket=? AND stage=? ORDER BY step",
            ticket,
            stage,
        ) {
            it.getText(0)
        }

    private fun passages(ticket: String): List<JSONObject> = buildList {
        for (raw in steps(ticket, "speech")) {
            val segment = JSONObject(raw)
            val text = segment.getString("text")
            var start = 0
            while (start < text.length) {
                var end = minOf(start + 240, text.length)
                if (end < text.length) {
                    val boundary =
                        text.lastIndexOfAny(
                            charArrayOf('。', '！', '？', '\n', '.', '!', '?', ' '),
                            end - 1,
                        )
                    if (boundary > start + 100) end = boundary + 1
                    else if (text[end - 1].isHighSurrogate()) end--
                }
                val value = text.substring(start, end).trim()
                if (value.isNotEmpty())
                    add(obj("n" to size, "ms" to segment.getLong("ms"), "text" to value))
                start = end
            }
        }
    }

    fun process(
        id: String,
        resume: String,
        choices: JSONObject,
        token: Generation,
        recognize: (AudioPart, Generation) -> String,
        analyze: (JSONObject, Generation) -> JSONObject,
        update: () -> Unit,
        code: (Throwable) -> String,
    ) {
        val parts = db.parts(id)
        check(parts.isNotEmpty() && parts.all { it.file.isFile && it.count in 1..segmentSamples }) {
            "recordingFailed"
        }
        val ticket = resume.ifEmpty { UUID.randomUUID().toString() }
        val options =
            synchronized(db) {
                check(!token.cancelled) { "importCancelled" }
                if (resume.isEmpty()) {
                    check(
                        db.rows(
                                """SELECT 1 FROM recordings r JOIN meetings m ON r.meeting=m.id
                    WHERE r.meeting=? AND r.status IN ('ready','interrupted') AND m.state!='active'
                    AND NOT EXISTS(SELECT 1 FROM recording_jobs WHERE meeting=r.meeting)
                    AND NOT EXISTS(SELECT 1 FROM recording_notes WHERE meeting=r.meeting)""",
                                id,
                            ) {
                                true
                            }
                            .isNotEmpty()
                    ) {
                        "STALE"
                    }
                    db.exec(
                        "INSERT INTO recording_jobs(meeting,ticket,options,phase,done,total) VALUES(?,?,?,'speech',0,?)",
                        id,
                        ticket,
                        choices.toString(),
                        parts.size.toString(),
                    )
                    choices
                } else {
                    check(valid(id, ticket) in setOf("paused", "failed")) { "STALE" }
                    val restored =
                        JSONObject(
                            db.rows("SELECT options FROM recording_jobs WHERE ticket=?", ticket) {
                                    it.getText(0)
                                }
                                .single()
                        )
                    // Claim a resumed job under the same lock as the phase check.
                    // A second runner must not send the next unfinished segment.
                    db.exec("UPDATE recording_jobs SET phase='speech' WHERE ticket=?", ticket)
                    restored
                }
            }
        fun active() {
            check(!token.cancelled) { "importCancelled" }
            check(synchronized(db) { valid(id, ticket) != null }) { "STALE" }
        }
        fun progress(stage: String, n: Int, total: Int, value: JSONObject? = null) {
            synchronized(db) {
                active()
                db.transaction {
                    if (value != null)
                        db.exec(
                            "INSERT INTO recording_steps VALUES(?,?,?,?)",
                            ticket,
                            stage,
                            n.toString(),
                            value.toString(),
                        )
                    db.exec(
                        "UPDATE recording_jobs SET phase=?,done=?,total=?,issue='' WHERE ticket=?",
                        stage,
                        n.toString(),
                        total.toString(),
                        ticket,
                    )
                }
            }
            update()
        }
        try {
            val last = steps(ticket, "speech").size
            progress("speech", last, parts.size)
            for (i in last until parts.size) {
                active()
                val part = parts[i]
                val text = recognize(part, token).trim()
                require(text.length <= 12000 && '\u0000' !in text) { "provider" }
                progress("speech", i + 1, parts.size, obj("ms" to part.start / 16, "text" to text))
            }
            val lines = passages(ticket)
            check(lines.isNotEmpty()) { "noSpeech" }
            if (listOf("summary", "tasks", "insights").any { options.optBoolean(it) }) {
                val batches = lines.chunked(22)
                val done = steps(ticket, "analysis").size
                progress("analysis", done, batches.size)
                for (i in done until batches.size) {
                    active()
                    val batch = batches[i]
                    val answer = analyze(RecordingAnalysis.request(batch, options), token)
                    val result = RecordingAnalysis.parse(answer, batch, options)
                    progress("analysis", i + 1, batches.size, result)
                }
            }
            progress("review", parts.size, parts.size)
        } catch (e: Exception) {
            synchronized(db) {
                db.exec(
                    "UPDATE recording_jobs SET phase=?,issue=? WHERE ticket=?",
                    if (token.cancelled) "paused" else "failed",
                    if (token.cancelled) "" else code(e),
                    ticket,
                )
            }
            update()
        }
    }

    fun draft(id: String, ticket: String): JSONObject {
        check(synchronized(db) { valid(id, ticket) == "review" }) { "STALE" }
        val lines = passages(ticket)
        val results = steps(ticket, "analysis").map(::JSONObject)
        fun collect(key: String, field: String): JSONArray {
            val seen = mutableSetOf<String>()
            val items = JSONArray()
            for (result in results) {
                val list = result.getJSONArray(key)
                for (i in 0 until list.length()) {
                    val row = list.getJSONObject(i)
                    if (seen.add(row.getString(field).lowercase())) items.put(row)
                }
            }
            return items
        }
        return obj(
            "segments" to jsonList(lines),
            "summary" to
                results
                    .map { it.optString("summary") }
                    .filter { it.isNotBlank() }
                    .joinToString("\n"),
            "tasks" to collect("tasks", "title"),
            "insights" to collect("insights", "statement"),
        )
    }

    fun save(id: String, ticket: String, input: JSONObject): String =
        synchronized(db) {
            val original = draft(id, ticket)
            val lines = original.getJSONArray("segments")
            val summary = input.optString("summary").trim()
            require(summary.length <= 100000 && '\u0000' !in summary) { "LIMIT" }
            val title = input.getString("title").trim()
            require(title.length in 1..180 && !title.contains('\n')) { "invalid" }
            val pages = mutableListOf<String>()
            if (summary.isNotBlank()) pages.add(summary)
            val first = pages.size
            for (i in 0 until lines.length()) {
                val line = lines.getJSONObject(i)
                pages.add("[" + stamp(line.getLong("ms")) + "] " + line.getString("text"))
            }
            val doc = "rec-" + id
            db.sourceTransaction {
                check(valid(id, ticket) == "review") { "STALE" }
                val scope =
                    db.rows(
                            """SELECT coalesce(d.project,m.project,''),coalesce(d.enabled,1)
                FROM meetings m LEFT JOIN docs d ON d.id=m.id WHERE m.id=?""",
                            id,
                        ) {
                            it.getText(0) to it.getLong(1)
                        }
                        .single()
                val version = db.insertDocument(doc, title, "file", pages) ?: error("STALE")
                db.exec(
                    "UPDATE docs SET project=?,enabled=? WHERE id=?",
                    scope.first,
                    scope.second.toString(),
                    doc,
                )
                db.exec("INSERT INTO recording_notes VALUES(?,?)", id, doc)
                db.memory.archive(id, doc, pages)
                // Editing text or removing rows is allowed. Moving a result to
                // another passage or duplicating a source slot is not.
                fun checkedRows(field: String): JSONArray {
                    val allowed = original.getJSONArray(field)
                    val remaining =
                        (0 until allowed.length())
                            .groupingBy { allowed.getJSONObject(it).getInt("n") }
                            .eachCount()
                            .toMutableMap()
                    val rows = input.getJSONArray(field)
                    require(rows.length() <= allowed.length()) { "invalid" }
                    for (i in 0 until rows.length()) {
                        val n = rows.getJSONObject(i).opt("n") as? Int ?: error("invalid")
                        val count = remaining[n] ?: 0
                        require(count > 0) { "invalid" }
                        remaining[n] = count - 1
                    }
                    return rows
                }
                val insights = checkedRows("insights")
                val verified = JSONArray()
                for (i in 0 until insights.length()) {
                    val item = insights.getJSONObject(i)
                    val n = item.getInt("n")
                    val quote = lines.getJSONObject(n).getString("text")
                    val page = first + n + 1
                    val (chunk, offset) =
                        db.rows(
                                "SELECT n,offset FROM chunks WHERE doc=? AND page=?",
                                doc,
                                page.toString(),
                            ) {
                                it.getLong(0) to it.getLong(1)
                            }
                            .single()
                    verified.put(
                        JSONObject(item.toString())
                            .put("chunk", chunk)
                            .put("offset", offset + pages[page - 1].length - quote.length)
                            .put("quote", quote)
                    )
                }
                if (verified.length() > 0)
                    FileInsights.saveReviewed(db, doc, version, verified, recording = true)
                val tasks = checkedRows("tasks")
                val seen = db.meetingTaskTitles(id)
                for (i in tasks.length() - 1 downTo 0) {
                    val titleText = tasks.getJSONObject(i).getString("title").trim()
                    require(titleText.length in 1..240) { "invalid" }
                    if (seen.add(TaskExtraction.titleKey(titleText)))
                        db.writeTask(obj("title" to titleText, "status" to "open", "meeting" to id))
                }
                db.exec("DELETE FROM recording_jobs WHERE ticket=?", ticket)
                doc
            }
        }
}
