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
    val takeaways: String = "",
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
            .apply { if (takeaways.isNotBlank()) put("takeaways", takeaways) }
}

// The meeting owns its project. A later edit to its pinned document cannot move it.
data class MeetingScope(val project: String, val pin: String, val pinProject: String?)

data class Pending(val id: String, val topic: String, val lang: String, val text: String)

internal data class StyleTask(
    val id: String,
    val version: Long,
    val consent: Long,
    val lang: String,
    val sample: String,
    val turn: Long,
    val revision: Long,
    val retries: Long,
)

internal const val DATABASE_SCHEMA = 3L

class Library(context: Context, name: String = "tingcue.db") {
    internal val appContext = context.applicationContext
    private val audioRoot =
        File(context.filesDir, if (name == "tingcue.db") "recordings" else "recordings-$name")
    private val path = context.getDatabasePath(name).apply { parentFile?.mkdirs() }.path
    private val db = BundledSQLiteDriver().open(path)
    private val reader by lazy {
        BundledSQLiteDriver().open(path).also { c ->
            c.prepare("PRAGMA query_only=ON").use { it.step() }
        }
    }
    internal val experienceEpoch = java.util.concurrent.atomic.AtomicLong()
    private val readLock = Any()
    internal val live = LiveMemory(this)
    internal val memory = ProjectMemory(this)
    internal val epochs = MemoryEpochs(this) { id, _ ->
        live.invalidate(id)
        experienceEpoch.incrementAndGet()
        memory.changed()
    }

    internal fun <T> sourceTransaction(block: () -> T): T =
        epochs.write(block).also { memory.cleanup() }

    private fun bind(s: SQLiteStatement, params: Array<out String>) {
        params.forEachIndexed { i, v -> s.bindText(i + 1, v) }
    }

    // The bundled driver shares one non-serialized writer handle. Hold its monitor
    // through the entire transaction, including reads from extension functions.
    // WAL queries on the dedicated reader retain their separate lock.
    @Synchronized
    internal fun exec(sql: String, vararg args: String) {
        db.prepare(sql).use {
            bind(it, args)
            it.step()
        }
    }

    @Synchronized
    internal fun <T> rows(sql: String, vararg args: String, read: (SQLiteStatement) -> T): List<T> =
        query(db, sql, args, read)

    internal fun <T> readRows(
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

    @Synchronized
    internal fun <T> transaction(block: () -> T): T {
        exec("BEGIN IMMEDIATE")
        try {
            return block().also { exec("COMMIT") }
        } catch (e: Throwable) {
            runCatching { exec("ROLLBACK") }
            throw e
        }
    }

    init {
        try {
            openDatabase()
        } catch (t: Throwable) {
            runCatching { db.close() }
            throw t
        }
    }

    internal fun installProjectSchema() {
        migrateMemoryData()
        memory.install()
        exec("PRAGMA user_version=$DATABASE_SCHEMA")
    }

    private fun openDatabase() {
        val schema = rows("PRAGMA user_version") { it.getLong(0) }.single()
        check(schema in 0L..DATABASE_SCHEMA) { "DATABASE" }
        val upgrading = schema < DATABASE_SCHEMA ||
            rows(
                "SELECT name FROM sqlite_master WHERE type='table' AND name IN ('docs','personal_profile')"
            ) {
                it.getText(0)
            } == listOf("docs")
        if (upgrading)
            check(rows("PRAGMA quick_check") { it.getText(0) } == listOf("ok")) { "DATABASE" }
        exec("PRAGMA journal_mode=WAL")
        exec("PRAGMA foreign_keys=ON")
        transaction {
            exec(
                "CREATE TABLE IF NOT EXISTS docs(id TEXT PRIMARY KEY,title TEXT NOT NULL,kind TEXT NOT NULL,body TEXT NOT NULL,created INTEGER NOT NULL)"
            )
            exec(
                "CREATE TABLE IF NOT EXISTS chunks(n INTEGER PRIMARY KEY,doc TEXT REFERENCES docs(id) ON DELETE CASCADE,body TEXT NOT NULL,page INTEGER NOT NULL,offset INTEGER NOT NULL)"
            )
            FileInsights.create(this)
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
                "CREATE TABLE IF NOT EXISTS recording_inputs(meeting TEXT PRIMARY KEY REFERENCES recordings(meeting) ON DELETE CASCADE, source TEXT NOT NULL)"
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
            exec("CREATE TABLE IF NOT EXISTS recording_quality(meeting TEXT PRIMARY KEY REFERENCES recordings(meeting) ON DELETE CASCADE, report TEXT NOT NULL)")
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
            val styleColumns = rows("PRAGMA table_info(meeting_style)") { it.getText(1) }
            for (column in listOf("source_revision", "retries", "retry_at")) {
                if (column !in styleColumns)
                    exec("ALTER TABLE meeting_style ADD COLUMN $column INTEGER NOT NULL DEFAULT 0")
            }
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
            exec("CREATE TABLE IF NOT EXISTS removed_audio(meeting TEXT PRIMARY KEY)")
            RecordingReview.create(this)
            DiagnosticArchive.create(this)
            createPersonalTables()
            createOwnerTables()
            createAttributionTables()
            createStyleSources()
            createMemoryTables()
            createExperienceTables(schema)
            createHermesSchema(schema)
            if (schema < DATABASE_SCHEMA) installProjectSchema()
            exec("UPDATE meetings SET state='pending' WHERE state='active'")
            if (upgrading)
                check(rows("PRAGMA quick_check") { it.getText(0) } == listOf("ok")) { "DATABASE" }
        }
        recoverRecordings()
        retryAudioRemovals()
        memory.start()
    }

    internal fun audioDir(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(audioRoot, id)
    }

    @Synchronized
    internal fun beginRecording(id: String, bean: Boolean = false) = transaction {
        exec("INSERT INTO recordings VALUES(?, 'writing')", id)
        exec("INSERT INTO recording_inputs VALUES(?,?)", id, if (bean) "bean" else "phone")
    }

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
    internal fun finishRecording(id: String, status: String, quiet: List<QuietSpan>, quality: JSONObject? = null) = transaction {
        if (quality != null) exec("INSERT OR REPLACE INTO recording_quality VALUES(?,?)", id, quality.toString())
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
        readRows(
            """SELECT start,count FROM recording_segments JOIN recordings USING(meeting)
            WHERE meeting=? AND status IN ('ready','interrupted') ORDER BY start""",
            id,
        ) {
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
            val directory = audioDir(id)
            val files = directory.listFiles() ?: if (directory.exists()) continue else emptyArray()
            files.filter { it.name.endsWith(".part") }.forEach { it.delete() }
            val parts =
                files
                    .mapNotNull { file ->
                        if (!file.name.endsWith(".m4a") || file.length() == 0L)
                            return@mapNotNull null
                        val start =
                            file.name.substringBefore('-').toLongOrNull() ?: return@mapNotNull null
                        val count =
                            file.nameWithoutExtension.substringAfter('-').toIntOrNull()
                                ?: return@mapNotNull null
                        if (
                            start < 0 ||
                                count !in 1..segmentSamples ||
                                file.name != "$start-$count.m4a"
                        )
                            return@mapNotNull null
                        AudioPart(file, start, count)
                    }
                    .sortedBy { it.start }
            val recovered = mutableListOf<AudioPart>()
            var end = 0L
            for (part in parts) {
                if (part.start != end) break
                recovered.add(part)
                end += part.count
            }
            // A kill after the atomic rename can leave a duplicate journal. Published AAC wins.
            // Do not hold a database transaction while the platform encoder drains.
            // Missing files may later become readable. Only discard duplicated journal data.
            for (part in recovered) File(directory, "${part.start}.tail").delete()
            if (parts.size == recovered.size) {
                runCatching { RecordingTail.restore(directory, end) }
                    .getOrNull()
                    ?.let { recovered.add(it) }
            }
            // Recovery is serialized at database open. Never recreate a deleted recording,
            // extrapolate missing sample coordinates or advertise an unconfirmed tail as intact.
            val saved = recovered.sumOf { it.count.toLong() }
            val gaps = try {
                BeanIndex.recoverGaps(directory, saved)
            } catch (_: java.io.IOException) {
                emptyList()
            }
            transaction {
                val state = rows("SELECT status FROM recordings WHERE meeting=?", id) {
                    it.getText(0)
                }.singleOrNull()
                if (state != "writing" && state != "interrupted") return@transaction
                exec("DELETE FROM recording_segments WHERE meeting=?", id)
                for (part in recovered) segment(id, part)
                for (sample in gaps) recordingGap(id, sample, InputRecovery.NO_FRAMES)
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
        exec("DELETE FROM recording_jobs WHERE meeting=?", id)
        memory.changed()
        recordingStatus(id, "deleting")
        val directory = audioDir(id)
        check(!directory.exists() || directory.deleteRecursively()) { "recordingFailed" }
        transaction {
            exec("DELETE FROM recording_segments WHERE meeting=?", id)
            preserveStudyQuality(id)
            exec("DELETE FROM mc_audio WHERE doc=?",id)
            exec("DELETE FROM recording_gaps WHERE meeting=?", id)
            exec("DELETE FROM recording_quiet WHERE meeting=?", id)
            exec("DELETE FROM recording_inputs WHERE meeting=?", id)
            exec("DELETE FROM recording_quality WHERE meeting=?", id)
            recordingStatus(id, "deleted")
        }
    }

    internal fun pinnedQuotes(id: String, lang: String): List<PreparedVoice.Quote> {
        if (live.managed) return live.quotes(id, lang)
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
                """SELECT f.id,f.title,f.due,f.status,coalesce(f.meeting,''),a.n,a.revision
                FROM followups f LEFT JOIN commitment c ON c.task=f.id
                LEFT JOIN turns t ON t.n=c.n AND t.meeting=f.meeting AND t.role='room'
                LEFT JOIN turn_attribution a ON a.n=t.n AND a.identity='SELF' AND a.quality='clear'
                ORDER BY f.position DESC, f.rowid DESC"""
            ) {
                obj(
                        "id" to it.getText(0),
                        "title" to it.getText(1),
                        "due" to it.getText(2),
                        "status" to it.getText(3),
                        "meeting" to it.getText(4),
                    )
                    .also { task ->
                        if (!it.isNull(5))
                            task
                                .put("sourceTurn", it.getLong(5))
                                .put("sourceRevision", it.getLong(6))
                    }
            }
        )

    internal fun meetingTaskTitles(id: String) =
        rows("SELECT title FROM followups WHERE meeting=?", id) {
                TaskExtraction.titleKey(it.getText(0))
            }
            .toMutableSet()

    @Synchronized
    fun addTasks(items: JSONArray): JSONArray {
        require(items.length() in 1..TaskExtraction.maxTasks)
        transaction {
            // A retried extraction must not move an existing task or reopen a
            // completed one. Meeting-specific items remain scoped to their source.
            val seen =
                rows("SELECT title,due FROM followups WHERE status='open' AND meeting IS NULL") {
                        TaskExtraction.titleKey(it.getText(0)) to it.getText(1)
                    }
                    .toMutableSet()
            for (i in items.length() - 1 downTo 0) {
                val item = items.getJSONObject(i)
                val title = item.get("title") as String
                val due = item.getString("due")
                require(title.trim().length in 1..240)
                if (!seen.add(TaskExtraction.titleKey(title) to due)) continue
                // Never accept IDs, meeting links or status changes from extracted data.
                writeTask(
                    obj(
                        "title" to title,
                        "due" to due,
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
        transaction { writeTask(args) }
        return tasks()
    }

    internal fun writeTask(args: JSONObject) {
        val id = args.optString("id")
        val status = args.getString("status")
        if (id.isNotEmpty() && args.has("sourceTurn")) {
            check(
                rows(
                        """SELECT 1 FROM commitment c JOIN turn_attribution a ON a.n=c.n
                WHERE c.task=? AND c.n=? AND a.revision=? AND a.identity='SELF' AND a.quality='clear'""",
                        id,
                        args.getLong("sourceTurn").toString(),
                        args.getLong("sourceRevision").toString(),
                    ) {
                        true
                    }
                    .isNotEmpty()
            ) {
                "stale"
            }
        }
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
                    """DELETE FROM commitment WHERE task=? AND NOT EXISTS
                    (SELECT 1 FROM turns t WHERE t.n=commitment.n AND t.meeting=?)""",
                    id,
                    meeting,
                )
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
    fun renameMeeting(id: String, newTitle: String) = sourceTransaction {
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
                FileInsights.attach(this@Library, id, this)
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
        if (doc?.optString("kind") == "meeting")
            doc.put("speakers", speakers(id)).put("tipInputs", tipInputs(id))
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
            .put("tipInputs", tipInputs(id))
            .put("speakers", speakers(id))
            .put(
                "recording",
                obj(
                    "status" to record.first,
                    "source" to
                        readRows("SELECT source FROM recording_inputs WHERE meeting=?", id) {
                                it.getText(0)
                            }
                            .firstOrNull(),
                    "samples" to parts(id).sumOf { it.count.toLong() },
                    "quality" to readRows("SELECT report FROM recording_quality WHERE meeting=?", id) {
                        runCatching { JSONObject(it.getText(0)) }.getOrNull()
                    }.firstOrNull(),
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
    fun saveArchive(p: Pending, title: String, note: String): Long? = sourceTransaction {
        if (rows("SELECT 1 FROM meetings WHERE id=? AND state='pending'", p.id) { true }.isEmpty())
            return@sourceTransaction null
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
        val knownTitles = meetingTaskTitles(p.id)
        // Only explicit checklist entries from the new archive become suggestions.
        // Never infer an owner or schedule a date without confirmation.
        if (version != null)
            note
                .lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("- [ ] ") }
                .map { it.removePrefix("- [ ] ").trim() }
                .filter { it.length in 1..240 && !it.contains("【金额待核实】") && !personalChecklist(it) }
                .distinctBy(TaskExtraction::titleKey)
                .filterNot { TaskExtraction.titleKey(it) in knownTitles }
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
            if (!allowed("paused")) {
                val epoch =
                    rows("SELECT consent FROM meeting_style WHERE meeting=?", p.id) {
                            it.getLong(0)
                        }
                        .single()
                considerDecision(p.id, epoch)
            }
            val source = styleSource(p.id)
            if (source != null)
                exec(
                    """UPDATE meeting_style SET version=?,source_turn=?,
                    source_revision=(SELECT revision FROM turn_attribution WHERE n=?) WHERE meeting=?""",
                    version.toString(),
                    source.toString(),
                    source.toString(),
                    p.id,
                )
        }
        commitmentDrafts(p.id)
        archived(p.id)
        if (version != null) {
            archiveMemoryAudio(p.id, version)
            val projectId = memory.captured(p.id)
            if (!finishNativeStudy(p.id, listOf(note), projectId))
                memory.archive(p.id, p.id, listOf(note))
        }
        version
    }

    @Synchronized
    fun addDocument(
        id: String,
        title: String,
        kind: String,
        pages: List<String>,
        project: String = "",
    ): String = transaction {
        require(project.length <= 120) { "LIMIT" }
        if (insertDocument(id, title, kind, pages) != null && project.isNotBlank())
            exec("UPDATE docs SET project=? WHERE id=?", project, id)
        id
    }

    internal fun insertDocument(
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
        memory.layout(id, pages)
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
    fun revise(
        id: String,
        expected: Long,
        project: String,
        enabled: Boolean,
        text: String?,
        imageTitle: String? = null,
    ) = sourceTransaction {
        val old =
            rows("SELECT kind,body,updated FROM docs WHERE id=?", id) {
                    Triple(it.getText(0), it.getText(1), it.getLong(2))
                }
                .singleOrNull() ?: error("stale")
        check(old.third == expected) { "stale" }
        invalidatePersonalSource(id)
        if (imageTitle != null) {
            require(old.first == "image" && imageTitle.trim().length in 1..180) { "invalid" }
            exec("UPDATE docs SET title=? WHERE id=?", imageTitle.trim(), id)
        }
        val changed = imageTitle != null || (text != null && text != old.second)
        require(!changed || old.first in setOf("note", "meeting", "image")) { "invalid" }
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
        if (old.first == "meeting") {
            for (child in
                rows("SELECT doc FROM recording_notes WHERE meeting=?", id) { it.getText(0) }) {
                invalidatePersonalSource(child)
                exec(
                    "UPDATE docs SET project=?,enabled=CASE WHEN ?='0' THEN 0 ELSE enabled END,updated=max(updated+1,CAST(? AS INTEGER)) WHERE id=?",
                    project.trim(),
                    if (enabled) "1" else "0",
                    version.toString(),
                    child,
                )
            }
        }
        if (changed || !enabled)
            exec("DELETE FROM followups WHERE meeting=? AND status='draft'", id)
        if (changed) {
            val title = rows("SELECT title FROM docs WHERE id=?", id) { it.getText(0) }.single()
            exec("DELETE FROM chunks WHERE doc=?", id)
            indexPages(id, title, listOf(body))
        }
    }

    private val referenceColumns =
        "SELECT d.id,d.title,c.body,c.page,c.offset,d.project,d.updated," +
            "coalesce((SELECT substr(group_concat(rtrim(statement||' '||concept||' '||basis||' '||scope||' '||method),char(10)),1,480) FROM file_insights WHERE chunk=c.n),'') "

    fun search(
        question: String,
        topic: String,
        pinned: String = "",
        browse: Boolean = false,
        meetingScope: MeetingScope? = null,
    ): List<Source> {
        if (live.managed && !browse) return live.search(question, pinned)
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
                s.getText(7),
            )
        val columns = referenceColumns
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
            meetingScope?.project
                ?: (if (pinned.isNotBlank())
                    readRows(
                            "SELECT project FROM docs WHERE id=? AND enabled=1 AND project<>''",
                            pinned,
                        ) {
                            it.getText(0)
                        }
                        .firstOrNull()
                else null)
                ?: topic.trim()
        val scoped =
            scope.isNotBlank() &&
                (meetingScope != null ||
                    readRows("SELECT 1 FROM docs WHERE project=? LIMIT 1", scope) { true }
                        .isNotEmpty())
        // A numeric project suffix must not count as a match for an unrelated date.
        val tokens =
            terms(if (scoped) question else "$question $topic")
                .distinct()
                .filterNot { it in ignored }
                .take(60)
        if (scoped && question.trim() == scope && pinned.isBlank()) {
            return readRows(
                columns +
                    "FROM docs d JOIN chunks c ON c.n=coalesce((SELECT chunk FROM file_insights WHERE doc=d.id AND position=0),(SELECT min(n) FROM chunks WHERE doc=d.id)) WHERE d.project=? AND d.enabled=1 ORDER BY d.updated DESC,d.rowid DESC LIMIT 3",
                scope,
                read = ::source,
            )
        }
        val selected =
            if (pinned.isBlank()) emptyList()
            else
                readRows(
                        columns +
                            "FROM chunks c JOIN docs d ON d.id=c.doc WHERE d.id=? AND d.enabled=1 ORDER BY c.n=(SELECT chunk FROM file_insights WHERE doc=d.id AND position=0) DESC,c.n LIMIT 1",
                        pinned,
                        read = ::source,
                    )
                    .filter {
                        meetingScope == null ||
                            (it.id == meetingScope.pin && it.project == meetingScope.pinProject)
                    }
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
                source(it) to it.getLong(8)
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
        if (live.managed) live.recent() else readRows(
            referenceColumns +
                "FROM docs d JOIN chunks c ON c.n=coalesce((SELECT chunk FROM file_insights WHERE doc=d.id AND position=0),(SELECT min(n) FROM chunks WHERE doc=d.id)) WHERE d.enabled=1 AND d.project='' ORDER BY d.updated DESC LIMIT 3"
        ) { s ->
            Source(
                s.getText(0),
                s.getText(1),
                s.getText(2),
                s.getLong(3).toInt(),
                s.getLong(4).toInt(),
                s.getText(5),
                s.getLong(6),
                s.getText(7),
            )
        }

    fun documents() =
        jsonList(
            readRows(
                "SELECT id,title,kind,coalesce((SELECT statement FROM file_insights WHERE doc=docs.id AND position=0),substr(body,1,180)),project,enabled,updated FROM docs ORDER BY updated DESC,rowid DESC"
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
    fun delete(id: String): Boolean {
        sourceTransaction {
            check(
                rows("SELECT 1 FROM meetings WHERE id=? AND state='active'", id) { true }.isEmpty()
            ) {
                "BUSY"
            }
            val status =
                rows("SELECT status FROM recordings WHERE meeting=?", id) { it.getText(0) }
                    .singleOrNull()
            check(status != "writing") { "BUSY" }
            if (status != null && status != "deleted") {
                audioDir(id) // validate the opaque identifier before committing
                exec("INSERT OR IGNORE INTO removed_audio VALUES(?)", id)
            }
            exec("DELETE FROM followups WHERE meeting=? AND status='draft'", id)
            for (child in
                rows("SELECT doc FROM recording_notes WHERE meeting=?", id) { it.getText(0) }) {
                invalidatePersonalSource(child)
                exec("DELETE FROM docs WHERE id=?", child)
            }
            invalidatePersonalSource(id)
            exec("DELETE FROM docs WHERE id=?", id)
            exec("DELETE FROM meetings WHERE id=?", id)
            exec("""DELETE FROM learning_job WHERE stage='invalid' AND NOT EXISTS(
                SELECT 1 FROM experience_evidence WHERE job=learning_job.id)""")
        }
        return runCatching { finishAudioRemoval(id) }.getOrDefault(false)
    }

    fun preferences() = readRows("SELECT text FROM prefs ORDER BY rowid") { it.getText(0) }

    internal fun preferenceDetails() =
        synchronized(this) {
            jsonList(
                rows(
                    """SELECT p.text,coalesce(s.scene,''),coalesce(s.lang,''),coalesce(m.active,1),m.uid,m.revision,m.doc,coalesce(d.project,'')
            FROM prefs p LEFT JOIN pref_scope s ON p.text=s.text LEFT JOIN pref_metadata m ON p.text=m.text LEFT JOIN docs d ON d.id=m.doc ORDER BY p.rowid"""
                ) {
                    val proofs = styleEvidence(it.getText(4))
                    obj(
                        "sources" to jsonList(proofs.map { it.describe() }),
                        "project" to it.getText(7),
                        "text" to it.getText(0),
                        "scene" to it.getText(1),
                        "lang" to it.getText(2),
                        "active" to (it.getLong(3) == 1L),
                        "uid" to it.getText(4),
                        "revision" to it.getLong(5),
                        "derived" to !it.isNull(6),
                    )
                }
            )
        }

    // Read only confirmed, applicable rows. More specific and recently edited
    // preferences come last. Never put other scopes on the wire.
    internal fun preferencesFor(scene: String, lang: String) =
        readRows(
            """SELECT p.text FROM prefs p LEFT JOIN pref_scope s ON p.text=s.text
            WHERE NOT EXISTS(SELECT 1 FROM pref_metadata m WHERE m.text=p.text AND active=0)
            AND NOT EXISTS(SELECT 1 FROM personal_consent WHERE feature='paused' AND enabled=1)
            AND (coalesce(s.scene,'')='' OR s.scene=?)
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

    // Compare the exact sentence that could leave the device. A longer coach
    // turn or room transcript can wrap it in greetings and other sentences.
    @Synchronized
    internal fun eligibleTurns(id: String, observe: (Long, String) -> Unit): Boolean {
        val window = StyleEvidence.Window()
        val coach = rows("SELECT n,body FROM turns WHERE meeting=? AND role='coach'", id) {
            it.getLong(0) to StyleEvidence.signature(it.getText(1))
        }
        val echoes = coach.mapTo(hashSetOf()) { it.second }
        val firstCue = coach.minOfOrNull { it.first } ?: Long.MAX_VALUE
        db.prepare(
                """SELECT t.n,t.body,coalesce(a.identity='SELF' AND a.quality='clear',0)
            FROM turns t LEFT JOIN turn_attribution a ON a.n=t.n
            WHERE t.meeting=? AND t.role='room' ORDER BY t.n"""
            )
            .use { stmt ->
                stmt.bindText(1, id)
                while (stmt.step()) {
                    val text = stmt.getText(1)
                    if (!window.accept(text)) {
                        if (window.revoked) return false
                        continue
                    }
                    // A reworded cue may have no lexical overlap. Until validated, don't
                    // count any subsequent utterance as independent preference evidence.
                    if (stmt.getLong(0) > firstCue || stmt.getLong(2) != 1L ||
                        StyleEvidence.signature(text) in echoes) continue
                    val sample = styleExample(text)
                    if (sample != null) {
                        val signature = StyleEvidence.signature(sample)
                        if (echoes.any { signature in it }) continue
                    }
                    observe(stmt.getLong(0), text)
                }
            }
        return true
    }

    internal fun styleSource(id: String): Long? {
        var selected: Long? = null
        val valid = eligibleTurns(id) { n, text -> if (StyleEvidence.supported(text)) selected = n }
        return if (valid) selected else null
    }

    // Recheck the original turn for queued work from older app versions.
    @Synchronized
    internal fun currentStyleSource(task: StyleTask): Boolean =
        task.turn == styleSource(task.id) &&
            rows(
                    """SELECT t.body FROM turns t JOIN meeting_style s ON s.meeting=t.meeting
            JOIN docs d ON d.id=s.meeting JOIN turn_attribution a ON a.n=t.n
            WHERE t.meeting=? AND t.n=s.source_turn AND t.n=?
            AND s.source_revision=a.revision AND a.revision=? AND s.claimed=1 AND s.consent=? AND d.enabled=1 AND d.updated=s.version AND d.updated=?""",
                    task.id,
                    task.turn.toString(),
                    task.revision.toString(),
                    task.consent.toString(),
                    task.version.toString(),
                ) {
                    styleExample(it.getText(0))
                }
                .singleOrNull() == task.sample

    // A task may wait through a second meeting or an app restart. Only the
    // original consent epoch and an unchanged, enabled note can release it.
    private val waitingStyle =
        """
        FROM meeting_style s JOIN meetings m ON m.id=s.meeting
        JOIN docs d ON d.id=s.meeting JOIN turns t ON t.n=s.source_turn AND t.meeting=m.id
        JOIN turn_attribution a ON a.n=t.n AND a.revision=s.source_revision
        WHERE s.consent=? AND s.claimed=0 AND d.enabled=1 AND d.updated=s.version
        AND m.state='archived' AND t.role='room' AND a.identity='SELF' AND a.quality='clear'
    """

    internal fun nextStyle(
        consent: Long,
        meeting: String = "",
        now: Long = System.currentTimeMillis(),
    ): StyleTask? =
        readRows(
                """SELECT s.meeting,s.version,m.lang,t.body,t.n,s.source_revision,s.retries
                $waitingStyle AND s.retry_at<=? AND (?='' OR s.meeting=?)
                ORDER BY s.version,s.meeting LIMIT 1""",
                consent.toString(),
                now.toString(),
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
                    it.getLong(5),
                    it.getLong(6),
                )
            }
            .firstOrNull()

    internal fun nextStyleRetry(consent: Long): Long? =
        readRows(
                "SELECT s.retry_at $waitingStyle AND s.retry_at>0 ORDER BY s.retry_at LIMIT 1",
                consent.toString(),
            ) {
                it.getLong(0)
            }
            .firstOrNull()

    // Compare the exact version, turn and attempt. A correction can leave the note timestamp
    // intact.
    @Synchronized
    internal fun claimStyle(task: StyleTask, offlineAt: Long? = null): Boolean = transaction {
        val retryAt =
            when {
                offlineAt == null -> 0L
                task.retries == 0L -> offlineAt + 15_000L
                task.retries == 1L -> offlineAt + 60_000L
                else -> 0L
            }
        exec(
            """UPDATE meeting_style SET claimed=?,retry_at=?,retries=retries+?
            WHERE meeting=? AND version=? AND consent=? AND source_turn=? AND source_revision=? AND retries=?
            AND claimed=0 AND EXISTS(SELECT 1 FROM docs WHERE id=meeting_style.meeting AND updated=meeting_style.version AND enabled=1)
            AND EXISTS(SELECT 1 FROM turn_attribution a WHERE a.n=meeting_style.source_turn
                AND a.revision=meeting_style.source_revision AND a.identity='SELF' AND a.quality='clear')""",
            if (retryAt > 0) "0" else "1",
            retryAt.toString(),
            if (retryAt > 0) "1" else "0",
            task.id,
            task.version.toString(),
            task.consent.toString(),
            task.turn.toString(),
            task.revision.toString(),
            task.retries.toString(),
        )
        val changed = rows("SELECT changes()") { it.getLong(0) }.single() == 1L
        if (changed && offlineAt != null) event(if (retryAt > 0) "retrying" else "offline", task.id)
        changed
    }

    fun candidates(consent: Long = 0L) =
        jsonList(
            readRows(
                """SELECT d.id,d.title,c.suggestion,coalesce(s.scene,''),coalesce(m.lang,''),coalesce(t.body,''),coalesce(a.origin,'')
                   FROM style_candidates c JOIN docs d ON d.id=c.doc
                   LEFT JOIN meeting_style s ON s.meeting=c.doc AND s.version=d.updated AND s.consent=c.consent
                   LEFT JOIN meetings m ON m.id=s.meeting
                   LEFT JOIN turns t ON t.n=s.source_turn AND t.meeting=m.id AND t.role='room'
                   LEFT JOIN turn_attribution a ON a.n=t.n AND a.identity='SELF' AND a.revision=s.source_revision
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
                    "origin" to it.getText(6),
                )
            }
        )

    @Synchronized
    fun dismissCandidate(id: String) {
        exec("DELETE FROM style_candidates WHERE doc=?", id)
        if (rows("SELECT changes()") { it.getLong(0) }.single() > 0) event("ignored", id)
    }

    @Synchronized
    fun clearCandidates(before: Long, record: Boolean = false) = transaction {
        revokeExperiments(before)
        exec("DELETE FROM style_candidates WHERE consent<?", before.toString())
        exec(
            "DELETE FROM personal_memory WHERE status='pending' AND id IN(SELECT item FROM memory_source JOIN decision_signal USING(doc) WHERE consent<?)",
            before.toString(),
        )
        exec("DELETE FROM decision_signal WHERE consent<?", before.toString())
        exec("DELETE FROM meeting_style WHERE consent<?", before.toString())
        if (record) event("revoked")
    }

    @Synchronized
    internal fun updatePreference(args: JSONObject, consent: Long) = transaction {
        styleOperation(args) {
            val previous = args.optString("old")
            val candidate = args.optString("candidate")
            val text = args.optString("text").trim()
            val scene = args.optString("scene")
            val lang = args.optString("lang")
            check(previous.isNotBlank() || text.isNotBlank()) { "invalid" }
            check(candidate.isBlank() || (previous.isBlank() && text.isNotBlank())) { "invalid" }
            val group = if (candidate.isBlank()) null else reviewedGroup(args, consent)
            if (previous.isNotBlank()) {
                val active =
                    rows(
                            "SELECT active FROM pref_metadata WHERE text=? AND uid=? AND revision=?",
                            previous,
                            args.getString("uid"),
                            args.getLong("expectedRevision").toString(),
                        ) {
                            it.getLong(0) == 1L
                        }
                        .singleOrNull() ?: error("STALE")
                if (active) checkStyleReplacement(args)
            } else {
                check(args.optString("uid").isEmpty() && args.getLong("expectedRevision") == 0L) {
                    "STALE"
                }
                checkStyleReplacement(args)
            }
            writePreference(previous, text, candidate, scene, lang, consent, group?.sources)
        }
    }

    @Synchronized
    fun editPreference(
        previous: String,
        value: String,
        candidate: String = "",
        scene: String = "",
        lang: String = "",
        consent: Long = 0L,
    ) = transaction { writePreference(previous, value, candidate, scene, lang, consent) }

    private fun writePreference(
        previous: String,
        value: String,
        candidate: String,
        scene: String,
        lang: String,
        consent: Long,
        approved: List<StyleSource>? = null,
    ) {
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
        }
        val oldInfo =
            rows(
                    "SELECT uid,coalesce(doc,''),coalesce(source_turn,0),revision,active FROM pref_metadata WHERE text=?",
                    previous,
                ) { s ->
                    List(5) { s.getText(it) }
                }
                .firstOrNull()
        val proofs =
            approved
                ?: oldInfo?.let { styleEvidence(it[0]) }
                ?: if (candidate.isNotEmpty())
                    styleGroups(consent)
                        .firstOrNull { it.sources.any { source -> source.doc == candidate } }
                        ?.sources
                        .orEmpty()
                else emptyList()
        if (candidate.isNotEmpty()) exec("DELETE FROM style_candidates WHERE doc=?", candidate)
        val prefs = rows("SELECT text FROM prefs ORDER BY rowid") { it.getText(0) }
        if (previous.isNotEmpty()) {
            require(previous in prefs) { "stale" }
            if (value.isBlank()) event("forgotten", item = oldInfo?.get(0).orEmpty())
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
            val uid = oldInfo?.get(0) ?: UUID.randomUUID().toString()
            val doc = oldInfo?.get(1) ?: candidate
            val sourceTurn =
                oldInfo?.get(2)
                    ?: rows(
                            "SELECT source_turn FROM meeting_style WHERE meeting=? AND source_turn IS NOT NULL",
                            candidate,
                        ) {
                            it.getText(0)
                        }
                        .firstOrNull()
                        .orEmpty()
            exec(
                "INSERT INTO pref_metadata VALUES(?,?,nullif(?,''),nullif(?,''),?,?)",
                text,
                uid,
                doc,
                sourceTurn,
                ((oldInfo?.get(3)?.toLong() ?: 0) + 1).toString(),
                oldInfo?.get(4) ?: "1",
            )
            event(if (candidate.isBlank()) "saved" else "accepted", doc, uid)
            if (scene.isNotEmpty() || lang.isNotEmpty())
                exec("INSERT INTO pref_scope VALUES(?,?,?)", text, scene, lang)
            for (proof in proofs) {
                linkStyle(uid, proof)
                if (candidate.isNotEmpty())
                    exec("DELETE FROM style_candidates WHERE doc=?", proof.doc)
            }
            if (candidate.isNotEmpty() && proofs.isEmpty() && sourceTurn.isNotEmpty()) {
                exec(
                    """INSERT OR IGNORE INTO pref_evidence SELECT ?,s.meeting,s.version,s.source_turn,s.source_revision
                    FROM meeting_style s JOIN docs d ON d.id=s.meeting AND d.updated=s.version
                    WHERE s.meeting=? AND s.source_turn IS NOT NULL""",
                    uid,
                    candidate,
                )
            }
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
    ): String {
        startSession(topic, lang, id, pinned, scene, styleConsent)
        return id
    }

    @Synchronized
    internal fun startSession(
        topic: String,
        lang: String,
        id: String,
        pinned: String,
        scene: String,
        styleConsent: Long?,
        learningRole: String? = null,
        nativeStudy: Boolean = false,
    ): MeetingScope = transaction {
        // Freeze both reads in the same transaction as the archive's project assignment.
        val pinProject =
            if (pinned.isBlank()) null
            else
                rows("SELECT project FROM docs WHERE id=? AND enabled=1", pinned) { it.getText(0) }
                    .singleOrNull()
        val project =
            pinProject?.takeIf { it.isNotBlank() }
                ?: topic
                    .trim()
                    .takeIf {
                        it.isNotBlank() &&
                            rows("SELECT 1 FROM docs WHERE project=? LIMIT 1", it) { true }
                                .isNotEmpty()
                    }
                    .orEmpty()
        exec(
            "INSERT INTO meetings(id,topic,lang,state,project,started) VALUES(?,?,?,'active',?,?)",
            id,
            topic,
            lang,
            project,
            System.currentTimeMillis().toString(),
        )
        exec(
            "INSERT INTO meeting_context VALUES(?,?,?)",
            id,
            scene,
            java.time.ZoneId.systemDefault().id,
        )
        if (styleConsent != null) {
            require(scene in setOf("discussion", "briefing", "speech") && lang in setOf("zh", "en"))
            exec(
                // Eligibility belongs to the capture session, not the later archive job.
                """INSERT INTO meeting_style(meeting,scene,consent)
                SELECT ?,?,? WHERE NOT EXISTS (
                    SELECT 1 FROM personal_consent WHERE feature='paused' AND enabled=1
                )""",
                id,
                scene,
                styleConsent.toString(),
            )
        }
        if (learningRole != null && !pinProject.isNullOrBlank() && scene in setOf("discussion","briefing","speech"))
            enrollLearningMeeting(id,pinned,learningRole)
        val projectId = memory.capture(id, pinned)
        if (nativeStudy && learningRole != null) startNativeStudy(id, pinned, projectId)
        MeetingScope(project, pinned, pinProject)
    }

    // The live bridge stays bounded. Page from the beginning so appending speech
    // cannot shift earlier results. Session-only speech never enters this table.
    internal fun savedTurns(meeting: String, after: Long): JSONObject {
        require(after >= 0) { "invalid" }
        val size = 25
        val page =
            readRows(
                """SELECT n,body,start_sample FROM turns
            WHERE meeting=? AND role='room' AND n>? ORDER BY n LIMIT ${size + 1}""",
                meeting,
                after.toString(),
            ) {
                obj(
                    "n" to it.getLong(0),
                    "text" to it.getText(1),
                    "start" to if (it.isNull(2)) null else it.getLong(2),
                )
            }
        return obj("lines" to jsonList(page.take(size)), "more" to (page.size > size))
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
    fun correct(id: String, row: Long, text: String) = sourceTransaction {
        exec(
            """UPDATE turns SET body=? WHERE meeting=? AND n=? AND role='room' AND body<>?
                AND NOT EXISTS(SELECT 1 FROM turn_attribution WHERE n=turns.n AND origin='manual')""",
            text,
            id,
            row.toString(),
            text,
        )
        if (rows("SELECT changes()") { it.getLong(0) }.single() == 0L) return@sourceTransaction
        exec(
            "UPDATE turn_attribution SET identity='UNKNOWN',origin='unassigned',revision=revision+1 WHERE n=?",
            row.toString(),
        )
        if (rows("SELECT 1 FROM docs WHERE id=?", id) { true }.isNotEmpty()) {
            // Archive text and its derived jobs must become unusable in the same transaction.
            suspendSummary(id)
            detachCommitment(row)
            invalidatePersonalSource(id)
            event("corrected", id)
        }
    }

    @Synchronized
    fun finish(id: String, interrupted: Boolean = false) = transaction {
        exec("UPDATE meetings SET state='pending' WHERE id=? AND state='active'", id)
        if (interrupted && rows("SELECT changes()") { it.getLong(0) }.single() == 1L)
            markStudyInterrupted(id)
    }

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
        experienceEpoch.incrementAndGet()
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
