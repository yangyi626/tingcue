package io.tingcue.lite

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

fun obj(vararg fields: Pair<String, Any?>) =
    JSONObject().apply { fields.forEach { put(it.first, it.second ?: JSONObject.NULL) } }

fun jsonList(items: Iterable<Any>) = JSONArray().apply { items.forEach { put(it) } }

// Port of WeKnora v0.9.1 tokenizeCJKBigram: each Han run uses overlapping pairs.
private val termRuns = Regex("""\p{IsHan}+|[\p{L}\p{N}&&[^\p{IsHan}]]+""")
private val questionClause = Regex("""[^。！？.!?；;\n]+[？?]""")

fun terms(text: String): List<String> {
    val tokens = mutableListOf<String>()
    for (match in termRuns.findAll(text.lowercase())) {
        val run = match.value
        val points = run.codePoints().toArray()
        if (
            Character.UnicodeScript.of(points[0]) == Character.UnicodeScript.HAN && points.size > 1
        ) {
            for (i in 0 until points.lastIndex) tokens.add(String(points, i, 2))
        } else tokens.add(run)
    }
    return tokens
}

data class Source(
    val id: String,
    val title: String,
    val text: String,
    val page: Int,
    val offset: Int,
    val project: String = "",
    val updated: Long = 0,
) {
    fun json() =
        obj(
            "id" to id,
            "title" to title,
            "text" to text,
            "page" to page,
            "offset" to offset,
            "project" to project,
            "updated" to updated,
        )
}

data class Pending(val id: String, val topic: String, val lang: String, val text: String)

internal data class StyleTask(
    val id: String,
    val version: Long,
    val consent: Long,
    val lang: String,
    val sample: String,
    val turn: Long,
)

class Library(context: Context, name: String = "tingcue.db") {
    private val audioRoot =
        File(context.filesDir, if (name == "tingcue.db") "recordings" else "recordings-$name")
    private val path = context.getDatabasePath(name).apply { parentFile?.mkdirs() }.path
    private val db = BundledSQLiteDriver().open(path)
    private val reader by lazy {
        BundledSQLiteDriver().open(path).also { c ->
            c.prepare("PRAGMA query_only=ON").use { it.step() }
        }
    }
    private val readLock = Any()

    private fun bind(s: SQLiteStatement, params: Array<out String>) {
        params.forEachIndexed { i, v -> s.bindText(i + 1, v) }
    }

    private fun exec(sql: String, vararg args: String) {
        db.prepare(sql).use {
            bind(it, args)
            it.step()
        }
    }

    private fun <T> rows(sql: String, vararg args: String, read: (SQLiteStatement) -> T): List<T> =
        query(db, sql, args, read)

    private fun <T> readRows(
        sql: String,
        vararg args: String,
        read: (SQLiteStatement) -> T,
    ): List<T> = synchronized(readLock) { query(reader, sql, args, read) }

    private fun <T> query(
        connection: SQLiteConnection,
        sql: String,
        args: Array<out String>,
        read: (SQLiteStatement) -> T,
    ): List<T> =
        connection.prepare(sql).use { s ->
            bind(s, args)
            buildList { while (s.step()) add(read(s)) }
        }

    private fun <T> transaction(block: () -> T): T {
        exec("BEGIN IMMEDIATE")
        try {
            return block().also { exec("COMMIT") }
        } catch (e: Throwable) {
            exec("ROLLBACK")
            throw e
        }
    }

    init {
        exec("PRAGMA journal_mode=WAL")
        exec("PRAGMA foreign_keys=ON")
        transaction {
            exec(
                "CREATE TABLE IF NOT EXISTS docs(id TEXT PRIMARY KEY,title TEXT NOT NULL,kind TEXT NOT NULL,body TEXT NOT NULL,created INTEGER NOT NULL)"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS chunks(n INTEGER PRIMARY KEY,doc TEXT REFERENCES docs(id) ON DELETE CASCADE,body TEXT NOT NULL,page INTEGER NOT NULL,offset INTEGER NOT NULL)"
            )
            val docColumns = rows("PRAGMA table_info(docs)") { it.getText(1) }
            if ("project" !in docColumns)
                exec("ALTER TABLE docs ADD COLUMN project TEXT NOT NULL DEFAULT ''")
            if ("enabled" !in docColumns)
                exec("ALTER TABLE docs ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1")
            if ("updated" !in docColumns) {
                exec("ALTER TABLE docs ADD COLUMN updated INTEGER NOT NULL DEFAULT 0")
                exec("UPDATE docs SET updated=created")
            }
            exec(
                "CREATE TABLE IF NOT EXISTS doc_history(doc TEXT REFERENCES docs(id) ON DELETE CASCADE,updated INTEGER,body TEXT,project TEXT,enabled INTEGER,PRIMARY KEY(doc,updated))"
            )
            exec("CREATE INDEX IF NOT EXISTS active_project ON docs(project,enabled,updated)")
            exec("CREATE VIRTUAL TABLE IF NOT EXISTS idx USING fts5(words)")
            exec(
                "CREATE TRIGGER IF NOT EXISTS remove_chunk AFTER DELETE ON chunks BEGIN DELETE FROM idx WHERE rowid=old.n; END"
            )
            exec("CREATE TABLE IF NOT EXISTS prefs(text TEXT PRIMARY KEY)")
            // Pre-scope rows keep their original all-scene, bilingual behavior.
            exec(
                "CREATE TABLE IF NOT EXISTS pref_scope(text TEXT PRIMARY KEY REFERENCES prefs(text) ON DELETE CASCADE, scene TEXT NOT NULL, lang TEXT NOT NULL)"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS style_candidates(doc TEXT PRIMARY KEY REFERENCES docs(id) ON DELETE CASCADE, suggestion TEXT NOT NULL)"
            )
            if ("consent" !in rows("PRAGMA table_info(style_candidates)") { it.getText(1) })
                exec("ALTER TABLE style_candidates ADD COLUMN consent INTEGER NOT NULL DEFAULT 0")
            exec(
                "CREATE TABLE IF NOT EXISTS meetings(id TEXT PRIMARY KEY,topic TEXT,lang TEXT,state TEXT)"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS turns(n INTEGER PRIMARY KEY,meeting TEXT REFERENCES meetings(id) ON DELETE CASCADE,role TEXT,body TEXT)"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS recordings(meeting TEXT PRIMARY KEY REFERENCES meetings(id) ON DELETE CASCADE,status TEXT NOT NULL)"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS recording_segments(meeting TEXT REFERENCES recordings(meeting) ON DELETE CASCADE,start INTEGER,count INTEGER,PRIMARY KEY(meeting,start))"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS recording_gaps(meeting TEXT REFERENCES recordings(meeting) ON DELETE CASCADE, sample INTEGER, reason TEXT, PRIMARY KEY(meeting,sample,reason))"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS recording_quiet(meeting TEXT REFERENCES recordings(meeting) ON DELETE CASCADE, sample INTEGER, stop INTEGER, kind TEXT, PRIMARY KEY(meeting,sample))"
            )
            if ("project" !in rows("PRAGMA table_info(meetings)") { it.getText(1) })
                exec("ALTER TABLE meetings ADD COLUMN project TEXT NOT NULL DEFAULT ''")
            exec("CREATE INDEX IF NOT EXISTS meeting_turns ON turns(meeting,role,n)")
            // Absent rows (including all pre-upgrade sessions) never opt in retrospectively.
            exec(
                """CREATE TABLE IF NOT EXISTS meeting_style(
                    meeting TEXT PRIMARY KEY REFERENCES meetings(id) ON DELETE CASCADE,
                    scene TEXT NOT NULL, consent INTEGER NOT NULL,
                    source_turn INTEGER REFERENCES turns(n) ON DELETE CASCADE,
                    version INTEGER, claimed INTEGER NOT NULL DEFAULT 0
                )"""
            )
            exec(
                "CREATE INDEX IF NOT EXISTS waiting_style ON meeting_style(consent,claimed,version)"
            )
            if (
                rows("PRAGMA table_info(meetings)") { it.getText(1) }.none { it == "display_title" }
            )
                exec("ALTER TABLE meetings ADD COLUMN display_title TEXT")
            if (rows("PRAGMA table_info(meetings)") { it.getText(1) }.none { it == "started" })
                exec("ALTER TABLE meetings ADD COLUMN started INTEGER NOT NULL DEFAULT 0")
            exec(
                """CREATE TABLE IF NOT EXISTS followups(
                id TEXT PRIMARY KEY, title TEXT NOT NULL, due TEXT NOT NULL,
                status TEXT NOT NULL CHECK(status IN ('draft','open','done')),
                meeting TEXT REFERENCES meetings(id) ON DELETE SET NULL
            )"""
            )
            if (rows("PRAGMA table_info(followups)") { it.getText(1) }.none { it == "position" }) {
                exec("ALTER TABLE followups ADD COLUMN position INTEGER NOT NULL DEFAULT 0")
                exec("UPDATE followups SET position=rowid")
            }
            exec("CREATE INDEX IF NOT EXISTS followup_position ON followups(position)")
            exec("CREATE INDEX IF NOT EXISTS followup_meeting ON followups(meeting)")
            val columns = rows("PRAGMA table_info(turns)") { it.getText(1) }
            if ("start_sample" !in columns)
                exec("ALTER TABLE turns ADD COLUMN start_sample INTEGER")
            if ("end_sample" !in columns) exec("ALTER TABLE turns ADD COLUMN end_sample INTEGER")
            exec("UPDATE meetings SET state='pending' WHERE state='active'")
        }
        recoverRecordings()
    }

    internal fun audioDir(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(audioRoot, id)
    }

    @Synchronized
    internal fun beginRecording(id: String) =
        exec("INSERT INTO recordings VALUES(?, 'writing')", id)

    @Synchronized
    internal fun segment(id: String, part: AudioPart) =
        exec(
            "INSERT OR REPLACE INTO recording_segments VALUES(?,?,?)",
            id,
            part.start.toString(),
            part.count.toString(),
        )

    @Synchronized
    internal fun recordingStatus(id: String, status: String) =
        exec("UPDATE recordings SET status=? WHERE meeting=?", status, id)

    @Synchronized
    internal fun finishRecording(id: String, status: String, quiet: List<QuietSpan>) = transaction {
        for (span in quiet) exec(
            "INSERT OR REPLACE INTO recording_quiet VALUES(?,?,?,?)",
            id,
            span.sample.toString(),
            span.end.toString(),
            if (span.zero) "DIGITAL_SILENCE" else "FAINT",
        )
        recordingStatus(id, status)
    }

    @Synchronized
    internal fun recordingGap(id: String, sample: Long, reason: InputRecovery) =
        exec(
            "INSERT OR IGNORE INTO recording_gaps VALUES(?,?,?)",
            id,
            sample.toString(),
            reason.name,
        )

    internal fun parts(id: String): List<AudioPart> =
        readRows("SELECT start,count FROM recording_segments WHERE meeting=? ORDER BY start", id) {
            val start = it.getLong(0)
            val count = it.getLong(1).toInt()
            AudioPart(File(audioDir(id), "$start-$count.m4a"), start, count)
        }

    private fun recoverRecordings() {
        for ((id, status) in
            rows(
                "SELECT meeting,status FROM recordings WHERE status IN ('writing','interrupted','deleting')"
            ) {
                it.getText(0) to it.getText(1)
            }) {
            if (status == "deleting") {
                runCatching { deleteAudio(id) }
                continue
            }
            val files = audioDir(id).listFiles().orEmpty()
            files.filter { it.name.endsWith(".part") }.forEach { it.delete() }
            var end = 0L
            transaction {
                exec("DELETE FROM recording_segments WHERE meeting=?", id)
                for (file in
                    files
                        .filter { it.name.matches(Regex("[0-9]+-[0-9]+[.]m4a")) }
                        .sortedBy { it.name.substringBefore('-').toLong() }) {
                    val start = file.name.substringBefore('-').toLong()
                    val count = file.nameWithoutExtension.substringAfter('-').toInt()
                    if (start != end || count !in 1..segmentSamples || file.length() == 0L) break
                    segment(id, AudioPart(file, start, count))
                    end += count
                }
                recordingStatus(id, "interrupted")
            }
        }
    }

    @Synchronized
    fun deleteAudio(id: String) {
        val status =
            rows("SELECT status FROM recordings WHERE meeting=?", id) { it.getText(0) }
                .firstOrNull() ?: return
        if (status == "deleted") return
        check(status != "writing") { "recordingFailed" }
        recordingStatus(id, "deleting")
        val directory = audioDir(id)
        check(!directory.exists() || directory.deleteRecursively()) { "recordingFailed" }
        transaction {
            exec("DELETE FROM recording_segments WHERE meeting=?", id)
            exec("DELETE FROM recording_gaps WHERE meeting=?", id)
            exec("DELETE FROM recording_quiet WHERE meeting=?", id)
            recordingStatus(id, "deleted")
        }
    }

    internal fun pinnedQuotes(id: String, lang: String): List<PreparedVoice.Quote> {
        if (id.isBlank()) return emptyList()
        return readRows(
                "SELECT d.id,d.title,c.body,c.page,c.offset,d.project,d.updated FROM chunks c JOIN docs d ON d.id=c.doc WHERE d.id=? AND d.enabled=1 AND c.offset=0 AND c.page=1 LIMIT 1",
                id,
            ) {
                Source(
                    it.getText(0),
                    it.getText(1),
                    it.getText(2),
                    it.getLong(3).toInt(),
                    it.getLong(4).toInt(),
                    it.getText(5),
                    it.getLong(6),
                )
            }
            .firstOrNull()
            ?.let { PreparedVoice.quotes(it, lang) }
            .orEmpty()
    }

    fun visibleDocuments(pin: String = "", lang: String = "zh"): JSONArray {
        val result = documents()
        val quotes = pinnedQuotes(pin, lang)
        if (quotes.isNotEmpty())
            for (i in 0 until result.length()) {
                val doc = result.getJSONObject(i)
                if (
                    doc.getString("id") == pin &&
                        doc.getLong("updated") == quotes.first().line.source.updated
                ) {
                    doc.put(
                        "voiceQuotes",
                        jsonList(
                            quotes.map {
                                obj("ticket" to it.ticket, "text" to it.line.answer, "lang" to lang)
                            }
                        ),
                    )
                }
            }
        for (doc in
            readRows(
                "SELECT m.id,coalesce(m.display_title,m.topic),m.lang FROM meetings m JOIN recordings r ON r.meeting=m.id LEFT JOIN docs d ON d.id=m.id WHERE d.id IS NULL AND m.state!='active' AND r.status IN ('interrupted','ready','deleted') ORDER BY m.rowid DESC"
            ) {
                obj(
                    "id" to it.getText(0),
                    "title" to
                        it.getText(1).ifBlank { if (it.getText(2) == "en") "Meeting" else "会议" },
                    "kind" to "recording",
                    "excerpt" to "",
                )
            }) result.put(doc)
        // Read only metadata for the timeline, never open recordings on this path.
        val info =
            readRows(
                    """SELECT m.id,m.started,CASE WHEN r.status IN ('ready','interrupted')
            THEN COALESCE((SELECT sum(count) FROM recording_segments WHERE meeting=m.id),0)
            ELSE 0 END FROM meetings m LEFT JOIN recordings r ON r.meeting=m.id
            WHERE m.state!='active'"""
                        .trimIndent()
                ) {
                    it.getText(0) to (it.getLong(1) to it.getLong(2))
                }
                .toMap()
        for (i in 0 until result.length()) {
            val doc = result.getJSONObject(i)
            val meta = info[doc.getString("id")] ?: continue
            if (meta.first > 0) doc.put("started", meta.first)
            doc.put("audioMs", meta.second / 16)
        }
        return result
    }

    fun tasks() =
        jsonList(
            readRows(
                "SELECT id,title,due,status,coalesce(meeting,'') FROM followups ORDER BY position DESC, rowid DESC"
            ) {
                obj(
                    "id" to it.getText(0),
                    "title" to it.getText(1),
                    "due" to it.getText(2),
                    "status" to it.getText(3),
                    "meeting" to it.getText(4),
                )
            }
        )

    @Synchronized
    fun addTasks(items: JSONArray): JSONArray {
        require(items.length() in 1..TaskExtraction.maxTasks)
        transaction {
            for (i in items.length() - 1 downTo 0) {
                val item = items.getJSONObject(i)
                // Never accept IDs, meeting links or status changes from extracted data.
                writeTask(
                    obj(
                        "title" to (item.get("title") as String),
                        "due" to item.getString("due"),
                        "status" to "open",
                    )
                )
            }
        }
        return tasks()
    }

    @Synchronized
    fun orderTasks(ids: JSONArray): JSONArray {
        transaction {
            val positions =
                rows(
                    "SELECT id,position FROM followups WHERE status='open' ORDER BY position DESC"
                ) {
                    it.getText(0) to it.getLong(1)
                }
            val order = List(ids.length()) { ids.getString(it) }
            check(
                order.size == positions.size && order.toSet() == positions.map { it.first }.toSet()
            ) {
                "stale"
            }
            positions.forEachIndexed { index, (previous, position) ->
                if (previous != order[index])
                    exec(
                        "UPDATE followups SET position=? WHERE id=?",
                        position.toString(),
                        order[index],
                    )
            }
        }
        return tasks()
    }

    @Synchronized
    fun changeTask(args: JSONObject): JSONArray {
        writeTask(args)
        return tasks()
    }

    private fun writeTask(args: JSONObject) {
        val id = args.optString("id")
        val status = args.getString("status")
        if (status == "delete") {
            require(id.isNotBlank())
            exec("DELETE FROM followups WHERE id=?", id)
        } else {
            val title = args.getString("title").trim()
            val due = args.optString("due")
            val meeting = args.optString("meeting")
            require(title.length in 1..240 && status in setOf("open", "done"))
            require(due.isEmpty() || java.time.LocalDate.parse(due).toString() == due)
            if (id.isEmpty()) {
                exec(
                    "INSERT INTO followups(id,title,due,status,meeting,position) VALUES(?,?,?,?,nullif(?,''),(SELECT coalesce(max(position),0)+1 FROM followups))",
                    UUID.randomUUID().toString(),
                    title,
                    due,
                    status,
                    meeting,
                )
            } else {
                exec(
                    "UPDATE followups SET title=?,due=?,status=?,meeting=nullif(?,'') WHERE id=?",
                    title,
                    due,
                    status,
                    meeting,
                    id,
                )
                check(rows("SELECT changes()") { it.getLong(0) }.single() == 1L) { "stale" }
            }
        }
    }

    @Synchronized
    fun renameMeeting(id: String, newTitle: String) = transaction {
        val title = newTitle.trim()
        require(title.length in 1..180 && !title.contains('\n') && !title.contains('\r')) {
            "invalid"
        }
        val meeting =
            rows("SELECT 1 FROM meetings WHERE id=? AND state!='active'", id) { true }.isNotEmpty()
        val archived =
            rows("SELECT 1 FROM docs WHERE id=? AND kind='meeting'", id) { true }.isNotEmpty()
        check(meeting || archived) { "stale" }
        if (meeting) exec("UPDATE meetings SET display_title=? WHERE id=?", title, id)
        if (archived) {
            // A display name change must not invalidate a note revision, project, preferences or
            // tasks.
            exec("UPDATE docs SET title=? WHERE id=?", title, id)
            for ((n, part) in
                rows("SELECT n,body FROM chunks WHERE doc=?", id) {
                    it.getLong(0) to it.getText(1)
                }) exec(
                "UPDATE idx SET words=? WHERE rowid=?",
                terms("$title $part").joinToString(" "),
                n.toString(),
            )
        }
    }

    fun readMeeting(id: String): JSONObject? {
        val record =
            readRows(
                    "SELECT r.status,coalesce(m.display_title,m.topic),m.lang FROM recordings r JOIN meetings m ON m.id=r.meeting WHERE r.meeting=? AND m.state!='active' AND r.status IN ('ready','interrupted','deleted')",
                    id,
                ) {
                    Triple(it.getText(0), it.getText(1), it.getText(2))
                }
                .firstOrNull()
        val doc =
            document(id)?.apply {
                put(
                    "versions",
                    jsonList(
                        readRows(
                            "SELECT updated,substr(body,1,500),project,enabled FROM doc_history WHERE doc=? ORDER BY updated DESC LIMIT 40",
                            id,
                        ) {
                            obj(
                                "updated" to it.getLong(0),
                                "excerpt" to it.getText(1),
                                "project" to it.getText(2),
                                "enabled" to (it.getLong(3) == 1L),
                            )
                        }
                    ),
                )
                if (optString("kind") == "meeting")
                    put(
                        "transcript",
                        jsonList(
                            readRows(
                                "SELECT body FROM turns WHERE meeting=? AND role='room' ORDER BY n",
                                id,
                            ) {
                                it.getText(0)
                            }
                        ),
                    )
            }
        if (record == null) return doc
        val turns =
            readRows(
                "SELECT n,body,start_sample,end_sample FROM turns WHERE meeting=? AND role='room' AND start_sample IS NOT NULL ORDER BY n",
                id,
            ) {
                obj(
                    "n" to it.getLong(0),
                    "text" to it.getText(1),
                    "start" to it.getLong(2),
                    "end" to it.getLong(3),
                )
            }
        return (doc
                ?: obj(
                    "title" to
                        record.second.ifBlank { if (record.third == "en") "Meeting" else "会议" },
                    "text" to "",
                ))
            .put(
                "recording",
                obj(
                    "status" to record.first,
                    "samples" to parts(id).sumOf { it.count.toLong() },
                    "turns" to jsonList(turns),
                    "gaps" to
                        jsonList(
                            readRows(
                                """SELECT sample, reason, 0 AS stop FROM recording_gaps AS g
                                WHERE meeting=? AND NOT EXISTS (
                                    SELECT 1 FROM recording_quiet AS q WHERE q.meeting=g.meeting
                                    AND q.sample=g.sample AND q.kind=g.reason)
                                UNION ALL SELECT sample, kind, stop FROM recording_quiet WHERE meeting=?
                                ORDER BY sample""",
                                id,
                                id,
                            ) {
                                obj("sample" to it.getLong(0), "reason" to it.getText(1)).also { row
                                    ->
                                    if (it.getLong(2) > 0) row.put("end", it.getLong(2))
                                }
                            }
                        ),
                ),
            )
    }

    // Publish the document, search index and archive state together. Only a
    // newly committed version can start a preference proposal.
    @Synchronized
    fun saveArchive(p: Pending, title: String, note: String): Long? = transaction {
        if (rows("SELECT 1 FROM meetings WHERE id=? AND state='pending'", p.id) { true }.isEmpty())
            return@transaction null
        // A recording can be renamed while the summary is still being generated.
        val custom =
            rows(
                    "SELECT display_title FROM meetings WHERE id=? AND display_title IS NOT NULL",
                    p.id,
                ) {
                    it.getText(0)
                }
                .firstOrNull()
        val version = insertDocument(p.id, custom ?: title, "meeting", listOf(note))
        // Only explicit checklist entries from the new archive become suggestions.
        // Never infer an owner or schedule a date without confirmation.
        if (version != null)
            note
                .lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("- [ ] ") }
                .map { it.removePrefix("- [ ] ").trim() }
                .filter { it.length in 1..240 && !it.contains("【金额待核实】") }
                .distinct()
                .take(20)
                .forEach { titleText ->
                    exec(
                        "INSERT INTO followups(id,title,due,status,meeting,position) VALUES(?,?,'','draft',?,(SELECT coalesce(max(position),0)+1 FROM followups))",
                        UUID.randomUUID().toString(),
                        titleText,
                        p.id,
                    )
                }
        // A pre-upgrade crash may have already written the note. Never overwrite
        // it or propose a new preference from a stale transcript on retry.
        if (
            version != null &&
                rows("SELECT 1 FROM meeting_style WHERE meeting=?", p.id) { true }.isNotEmpty()
        ) {
            // Keep a link to the exact room turn, never a second copy of the transcript.
            val source = styleSource(p.id)
            if (source != null)
                exec(
                    "UPDATE meeting_style SET version=?,source_turn=? WHERE meeting=?",
                    version.toString(),
                    source.toString(),
                    p.id,
                )
        }
        archived(p.id)
        version
    }

    @Synchronized
    fun addDocument(id: String, title: String, kind: String, pages: List<String>): String =
        transaction {
            insertDocument(id, title, kind, pages)
            id
        }

    private fun insertDocument(
        id: String,
        title: String,
        kind: String,
        pages: List<String>,
    ): Long? {
        if (rows("SELECT 1 FROM docs WHERE id=?", id) { true }.isNotEmpty()) return null
        val body = pages.joinToString("\n\n")
        require(body.isNotBlank()) { "noText" }
        require(body.length <= 2_000_000) { "fileLarge" }
        val now = System.currentTimeMillis().toString()
        exec(
            "INSERT INTO docs(id,title,kind,body,created,updated) VALUES(?,?,?,?,?,?)",
            id,
            title.take(180),
            kind,
            body,
            now,
            now,
        )
        if (kind == "meeting")
            exec(
                "UPDATE docs SET project=COALESCE((SELECT project FROM meetings WHERE id=?),'') WHERE id=?",
                id,
                id,
            )
        indexPages(id, title, pages)
        return now.toLong()
    }

    private fun indexPages(id: String, title: String, pages: List<String>) {
        var pageOffset = 0
        pages.forEachIndexed { page, text ->
            var start = 0
            while (start < text.length) {
                val limit = minOf(start + 600, text.length)
                val boundary =
                    if (limit == text.length) limit
                    else
                        text.lastIndexOfAny(
                            charArrayOf('\n', '。', '！', '？', '.', '!', '?'),
                            limit - 1,
                        ) + 1
                val end = if (boundary > start + 240) boundary else limit
                val part = text.substring(start, end)
                if (part.isNotBlank()) {
                    exec(
                        "INSERT INTO chunks(doc,body,page,offset) VALUES(?,?,?,?)",
                        id,
                        part,
                        (page + 1).toString(),
                        (pageOffset + start).toString(),
                    )
                    exec(
                        "INSERT INTO idx(rowid,words) VALUES(last_insert_rowid(),?)",
                        terms("$title $part").joinToString(" "),
                    )
                }
                start = if (end == text.length) end else end - 55
            }
            pageOffset += text.length + 2
        }
    }

    /** Keep original turns immutable. Only active, current text is available to the agent. */
    @Synchronized
    fun revise(id: String, expected: Long, project: String, enabled: Boolean, text: String?) =
        transaction {
            val old =
                rows("SELECT kind,body,updated FROM docs WHERE id=?", id) {
                        Triple(it.getText(0), it.getText(1), it.getLong(2))
                    }
                    .singleOrNull() ?: error("stale")
            check(old.third == expected) { "stale" }
            dismissCandidate(id)
            exec("DELETE FROM meeting_style WHERE meeting=?", id)
            val changed = text != null && text != old.second
            require(!changed || old.first in setOf("note", "meeting")) { "invalid" }
            require(project.trim().length <= 120) { "invalid" }
            val body = text ?: old.second
            require(body.isNotBlank()) { "noText" }
            require(body.length <= 2_000_000) { "fileLarge" }
            exec(
                "INSERT INTO doc_history SELECT id,updated,body,project,enabled FROM docs WHERE id=?",
                id,
            )
            val version = maxOf(System.currentTimeMillis(), expected + 1)
            exec(
                "UPDATE docs SET body=?,project=?,enabled=?,updated=? WHERE id=?",
                body,
                project.trim(),
                if (enabled) "1" else "0",
                version.toString(),
                id,
            )
            if (changed || !enabled)
                exec("DELETE FROM followups WHERE meeting=? AND status='draft'", id)
            if (changed) {
                val title = rows("SELECT title FROM docs WHERE id=?", id) { it.getText(0) }.single()
                exec("DELETE FROM chunks WHERE doc=?", id)
                indexPages(id, title, listOf(body))
            }
        }

    fun search(
        question: String,
        topic: String,
        pinned: String = "",
        browse: Boolean = false,
    ): List<Source> {
        val ignored =
            setOf(
                "什么",
                "我们",
                "怎么",
                "一个",
                "应该",
                "怎么",
                "可以",
                "建议",
                "the",
                "what",
                "should",
                "which",
                "how",
                "we",
            )
        fun source(s: SQLiteStatement) =
            Source(
                s.getText(0),
                s.getText(1),
                s.getText(2),
                s.getLong(3).toInt(),
                s.getLong(4).toInt(),
                s.getText(5),
                s.getLong(6),
            )
        val columns = "SELECT d.id,d.title,c.body,c.page,c.offset,d.project,d.updated "
        // Browsing is scoped by the user's exact project filter, including
        // disabled documents for review. Never apply the live three-source
        // budget or merge identical passages from different meetings here.
        if (browse) {
            val words = terms(question).distinct().take(60)
            if (words.isEmpty()) return emptyList()
            val query = words.joinToString(" OR ") { "\"" + it + "\"" }
            return readRows(
                columns +
                    """FROM idx JOIN chunks c ON c.n=idx.rowid JOIN docs d ON d.id=c.doc
                WHERE idx MATCH ? AND (?='' OR d.project=?)
                ORDER BY bm25(idx),d.updated DESC,d.rowid DESC,c.n LIMIT 32""",
                query,
                topic,
                topic,
                read = ::source,
            )
        }
        val scope =
            (if (pinned.isNotBlank())
                readRows(
                        "SELECT project FROM docs WHERE id=? AND enabled=1 AND project<>''",
                        pinned,
                    ) {
                        it.getText(0)
                    }
                    .firstOrNull()
            else null) ?: topic.trim()
        val scoped =
            scope.isNotBlank() &&
                readRows("SELECT 1 FROM docs WHERE project=? LIMIT 1", scope) { true }.isNotEmpty()
        // A numeric project suffix must not count as a match for an unrelated date.
        val tokens =
            terms(if (scoped) question else "$question $topic")
                .distinct()
                .filterNot { it in ignored }
                .take(60)
        if (scoped && question.trim() == scope && pinned.isBlank()) {
            return readRows(
                columns +
                    "FROM docs d JOIN chunks c ON c.n=(SELECT min(n) FROM chunks WHERE doc=d.id) WHERE d.project=? AND d.enabled=1 ORDER BY d.updated DESC,d.rowid DESC LIMIT 3",
                scope,
                read = ::source,
            )
        }
        val selected =
            if (pinned.isBlank()) emptyList()
            else
                readRows(
                    columns +
                        "FROM chunks c JOIN docs d ON d.id=c.doc WHERE d.id=? AND d.enabled=1 ORDER BY c.n LIMIT 1",
                    pinned,
                    read = ::source,
                )
        val match = tokens.joinToString(" OR ") { "\"" + it + "\"" }
        val limit = 32
        val byDate = "d.updated DESC,d.rowid DESC,c.n"
        fun matches(order: String) =
            readRows(
                columns.trimEnd() +
                    ",d.rowid " +
                    "FROM idx JOIN chunks c ON c.n=idx.rowid JOIN docs d ON d.id=c.doc WHERE idx MATCH ? AND d.enabled=1 AND d.project=? ORDER BY $order LIMIT $limit",
                match,
                if (scoped) scope else "",
            ) {
                source(it) to it.getLong(7)
            }
        val ranked = if (tokens.isEmpty()) emptyList() else matches("bm25(idx),$byDate")
        val found = ranked.map { it.first }
        // Older questions can fill the entire relevance window. Fetch recent matches
        // independently in that case, retaining project and visibility constraints.
        val keywords = terms(question).distinct().filterNot { it in ignored }.take(60)
        val recent =
            if (ranked.size == limit && keywords.isNotEmpty()) matches(byDate)
            else
                ranked.sortedWith(
                    compareByDescending<Pair<Source, Long>> { it.first.updated }
                        .thenByDescending { it.second }
                )
        val newest =
            if (keywords.isEmpty()) null
            else
                recent
                    .firstOrNull { (hit, _) ->
                        // A transcript may contain a question AND its answer. Only count terms
                        // outside question clauses for the live evidence slot.
                        val text =
                            if ('？' !in hit.text && '?' !in hit.text) hit.text
                            else questionClause.replace(hit.text, " ")
                        val words = terms(text).toHashSet()
                        keywords.count { it in words } >= minOf(2, keywords.size)
                    }
                    ?.first
        val pinnedHit =
            selected.firstOrNull()?.let { first -> found.firstOrNull { it.id == pinned } ?: first }
        return (listOfNotNull(pinnedHit, found.firstOrNull(), newest) + found)
            .distinctBy { it.text }
            .take(3)
    }

    fun recent(): List<Source> =
        readRows(
            "SELECT d.id,d.title,c.body,c.page,c.offset,d.project,d.updated FROM docs d JOIN chunks c ON c.n=(SELECT min(n) FROM chunks WHERE doc=d.id) WHERE d.enabled=1 AND d.project='' ORDER BY d.updated DESC LIMIT 3"
        ) { s ->
            Source(
                s.getText(0),
                s.getText(1),
                s.getText(2),
                s.getLong(3).toInt(),
                s.getLong(4).toInt(),
                s.getText(5),
                s.getLong(6),
            )
        }

    fun documents() =
        jsonList(
            readRows(
                "SELECT id,title,kind,substr(body,1,180),project,enabled,updated FROM docs ORDER BY updated DESC,rowid DESC"
            ) {
                obj(
                    "id" to it.getText(0),
                    "title" to it.getText(1),
                    "kind" to it.getText(2),
                    "excerpt" to it.getText(3),
                    "project" to it.getText(4),
                    "enabled" to (it.getLong(5) == 1L),
                    "updated" to it.getLong(6),
                )
            }
        )

    fun document(id: String) =
        readRows("SELECT title,body,kind,project,enabled,updated FROM docs WHERE id=?", id) {
                obj(
                    "title" to it.getText(0),
                    "text" to it.getText(1),
                    "kind" to it.getText(2),
                    "project" to it.getText(3),
                    "enabled" to (it.getLong(4) == 1L),
                    "updated" to it.getLong(5),
                )
            }
            .firstOrNull()

    @Synchronized
    fun delete(id: String) {
        deleteAudio(id)
        transaction {
            exec("DELETE FROM followups WHERE meeting=? AND status='draft'", id)
            exec("DELETE FROM docs WHERE id=?", id)
            exec("DELETE FROM meetings WHERE id=?", id)
        }
    }

    fun preferences() = readRows("SELECT text FROM prefs ORDER BY rowid") { it.getText(0) }

    internal fun preferenceDetails() =
        jsonList(
            readRows(
                """SELECT p.text,coalesce(s.scene,''),coalesce(s.lang,'')
            FROM prefs p LEFT JOIN pref_scope s ON p.text=s.text ORDER BY p.rowid"""
            ) {
                obj("text" to it.getText(0), "scene" to it.getText(1), "lang" to it.getText(2))
            }
        )

    // Read only confirmed, applicable rows. More specific and recently edited
    // preferences come last. Never put other scopes on the wire.
    internal fun preferencesFor(scene: String, lang: String) =
        readRows(
            """SELECT p.text FROM prefs p LEFT JOIN pref_scope s ON p.text=s.text
            WHERE (coalesce(s.scene,'')='' OR s.scene=?)
            AND (coalesce(s.lang,'')='' OR s.lang=?)
            ORDER BY (coalesce(s.scene,'')<>'')+(coalesce(s.lang,'')<>''),p.rowid""",
            scene,
            lang,
        ) {
            it.getText(0)
        }

    @Synchronized
    fun saveCandidate(id: String, version: Long, suggestion: String, consent: Long = 0L) {
        require(suggestion.isNotBlank() && suggestion.length <= 180) { "invalid" }
        exec(
            "INSERT OR IGNORE INTO style_candidates(doc,suggestion,consent) SELECT id,?,? FROM docs WHERE id=? AND updated=? AND enabled=1 AND NOT EXISTS(SELECT 1 FROM prefs WHERE text=?)",
            suggestion,
            consent.toString(),
            id,
            version.toString(),
            suggestion,
        )
    }

    // Scan accepted room speech in order so a later retraction can
    // invalidate the candidate. Keep no extra copy of the transcript.
    private fun styleSource(id: String): Long? {
        val window = StyleEvidence.Window()
        db.prepare("SELECT n,body FROM turns WHERE meeting=? AND role='room' ORDER BY n").use { stmt
            ->
            stmt.bindText(1, id)
            while (stmt.step()) window.observe(stmt.getLong(0), stmt.getText(1))
        }
        return window.selected
    }

    // Recheck the original turn for queued work from older app versions.
    @Synchronized
    internal fun currentStyleSource(task: StyleTask): Boolean =
        task.turn == styleSource(task.id) &&
            rows(
                    """SELECT t.body FROM turns t JOIN meeting_style s ON s.meeting=t.meeting
            JOIN docs d ON d.id=s.meeting WHERE t.meeting=? AND t.n=s.source_turn AND t.n=?
            AND s.claimed=1 AND s.consent=? AND d.enabled=1 AND d.updated=s.version AND d.updated=?""",
                    task.id,
                    task.turn.toString(),
                    task.consent.toString(),
                    task.version.toString(),
                ) {
                    styleExample(it.getText(0))
                }
                .singleOrNull() == task.sample

    // A task may wait through a second meeting or an app restart. Only the
    // original consent epoch and an unchanged, enabled note can release it.
    internal fun nextStyle(consent: Long, meeting: String = ""): StyleTask? =
        readRows(
                """SELECT s.meeting,s.version,m.lang,t.body,t.n
               FROM meeting_style s JOIN meetings m ON m.id=s.meeting
               JOIN docs d ON d.id=s.meeting JOIN turns t ON t.n=s.source_turn AND t.meeting=m.id
               WHERE s.consent=? AND s.claimed=0 AND d.enabled=1 AND d.updated=s.version
                 AND m.state='archived' AND t.role='room' AND (?='' OR s.meeting=?)
               ORDER BY s.version,s.meeting LIMIT 1""",
                consent.toString(),
                meeting,
                meeting,
            ) {
                StyleTask(
                    it.getText(0),
                    it.getLong(1),
                    consent,
                    it.getText(2),
                    styleExample(it.getText(3)).orEmpty(),
                    it.getLong(4),
                )
            }
            .firstOrNull()

    // Claim before any external call. A crash after this point must not
    // automatically send the same statement a second time.
    @Synchronized
    internal fun claimStyle(task: StyleTask): Boolean {
        exec(
            """UPDATE meeting_style SET claimed=1 WHERE meeting=? AND version=? AND consent=?
            AND claimed=0 AND EXISTS(SELECT 1 FROM docs
                WHERE id=meeting_style.meeting AND updated=meeting_style.version AND enabled=1)""",
            task.id,
            task.version.toString(),
            task.consent.toString(),
        )
        return rows("SELECT changes()") { it.getLong(0) }.single() == 1L
    }

    fun candidates(consent: Long = 0L) =
        jsonList(
            readRows(
                """SELECT d.id,d.title,c.suggestion,coalesce(s.scene,''),coalesce(m.lang,''),coalesce(t.body,'')
                   FROM style_candidates c JOIN docs d ON d.id=c.doc
                   LEFT JOIN meeting_style s ON s.meeting=c.doc AND s.version=d.updated AND s.consent=c.consent
                   LEFT JOIN meetings m ON m.id=s.meeting
                   LEFT JOIN turns t ON t.n=s.source_turn AND t.meeting=m.id AND t.role='room'
                   WHERE d.enabled=1 AND c.consent=? ORDER BY d.updated DESC LIMIT 10""",
                consent.toString(),
            ) {
                obj(
                    "id" to it.getText(0),
                    "title" to it.getText(1),
                    "text" to it.getText(2),
                    "scene" to it.getText(3),
                    "lang" to it.getText(4),
                    "sample" to styleExample(it.getText(5)).orEmpty(),
                )
            }
        )

    @Synchronized
    fun dismissCandidate(id: String) = exec("DELETE FROM style_candidates WHERE doc=?", id)

    @Synchronized
    fun clearCandidates(before: Long) = transaction {
        exec("DELETE FROM style_candidates WHERE consent<?", before.toString())
        exec("DELETE FROM meeting_style WHERE consent<?", before.toString())
    }

    @Synchronized
    fun editPreference(
        previous: String,
        value: String,
        candidate: String = "",
        scene: String = "",
        lang: String = "",
        consent: Long = 0L,
    ) = transaction {
        require(
            scene in setOf("", "briefing", "discussion", "speech") && lang in setOf("", "zh", "en")
        ) {
            "invalid"
        }
        if (candidate.isNotEmpty()) {
            require(
                rows(
                        "SELECT 1 FROM style_candidates WHERE doc=? AND consent=?",
                        candidate,
                        consent.toString(),
                    ) {
                        true
                    }
                    .isNotEmpty()
            ) {
                "stale"
            }
            dismissCandidate(candidate)
        }
        val prefs = rows("SELECT text FROM prefs ORDER BY rowid") { it.getText(0) }
        if (previous.isNotEmpty()) {
            require(previous in prefs) { "stale" }
            exec("DELETE FROM prefs WHERE text=?", previous)
        }
        if (value.isNotBlank()) {
            require(
                value.trim().length <= 1375 &&
                    (prefs.filterNot { it == previous } + value.trim())
                        .distinct()
                        .joinToString("\n§\n")
                        .length <= 1375
            ) {
                "styleLong"
            }
            val text = value.trim()
            require(text == previous || text !in prefs) { "duplicateStyle" }
            exec("INSERT INTO prefs(text) VALUES(?)", text)
            if (scene.isNotEmpty() || lang.isNotEmpty())
                exec("INSERT INTO pref_scope VALUES(?,?,?)", text, scene, lang)
            exec("DELETE FROM style_candidates WHERE suggestion=?", value.trim())
        }
    }

    @Synchronized
    fun start(
        topic: String,
        lang: String,
        id: String = UUID.randomUUID().toString(),
        pinned: String = "",
        scene: String = "",
        styleConsent: Long? = null,
    ): String = transaction {
        // Freeze the selected project now, even if its source is renamed before archiving.
        val project =
            rows(
                    "SELECT project FROM docs WHERE project<>'' AND ((id=? AND enabled=1) OR project=?) ORDER BY (id=?) DESC LIMIT 1",
                    pinned,
                    topic.trim(),
                    pinned,
                ) {
                    it.getText(0)
                }
                .firstOrNull()
                .orEmpty()
        exec(
            "INSERT INTO meetings(id,topic,lang,state,project,started) VALUES(?,?,?,'active',?,?)",
            id,
            topic,
            lang,
            project,
            System.currentTimeMillis().toString(),
        )
        if (styleConsent != null) {
            require(scene in setOf("discussion", "briefing", "speech") && lang in setOf("zh", "en"))
            exec(
                "INSERT INTO meeting_style(meeting,scene,consent) VALUES(?,?,?)",
                id,
                scene,
                styleConsent.toString(),
            )
        }
        id
    }

    @Synchronized
    fun line(id: String, role: String, text: String, range: LongRange? = null): Long {
        exec("INSERT INTO turns(meeting,role,body) VALUES(?,?,?)", id, role, text)
        val row = rows("SELECT last_insert_rowid()") { it.getLong(0) }.single()
        if (range != null)
            exec(
                "UPDATE turns SET start_sample=?,end_sample=? WHERE n=?",
                range.first.toString(),
                (range.last + 1).toString(),
                row.toString(),
            )
        return row
    }

    @Synchronized
    fun correct(id: String, row: Long, text: String) =
        exec(
            "UPDATE turns SET body=? WHERE meeting=? AND n=? AND role='room'",
            text,
            id,
            row.toString(),
        )

    @Synchronized
    fun finish(id: String) = exec("UPDATE meetings SET state='pending' WHERE id=?", id)

    @Synchronized
    fun pending(): List<Pending> =
        rows("SELECT id,topic,lang FROM meetings WHERE state='pending' ORDER BY rowid") {
            val id = it.getText(0)
            Pending(
                id,
                it.getText(1),
                it.getText(2),
                rows("SELECT body FROM turns WHERE meeting=? AND role='room' ORDER BY n", id) { r ->
                        r.getText(0)
                    }
                    .joinToString("\n"),
            )
        }

    @Synchronized
    fun archived(id: String) = exec("UPDATE meetings SET state='archived' WHERE id=?", id)

    @Synchronized
    fun close() {
        synchronized(readLock) {
            reader.close()
            db.close()
        }
    }

    companion object {
        fun fileId(bytes: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it)
            }
    }
}
