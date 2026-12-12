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
fun terms(text: String): List<String> {
    val tokens = mutableListOf<String>()
    val runs = Regex("""\p{IsHan}+|[\p{L}\p{N}&&[^\p{IsHan}]]+""")
    for (match in runs.findAll(text.lowercase())) {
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
) {
    fun json() =
        obj("id" to id, "title" to title, "text" to text, "page" to page, "offset" to offset)
}

data class Pending(val id: String, val topic: String, val lang: String, val text: String)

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
            exec("CREATE VIRTUAL TABLE IF NOT EXISTS idx USING fts5(words)")
            exec(
                "CREATE TRIGGER IF NOT EXISTS remove_chunk AFTER DELETE ON chunks BEGIN DELETE FROM idx WHERE rowid=old.n; END"
            )
            exec("CREATE TABLE IF NOT EXISTS prefs(text TEXT PRIMARY KEY)")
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
            recordingStatus(id, "deleted")
        }
    }

    fun visibleDocuments(): JSONArray {
        val result = documents()
        for (doc in
            readRows(
                "SELECT m.id,m.topic,m.lang FROM meetings m JOIN recordings r ON r.meeting=m.id LEFT JOIN docs d ON d.id=m.id WHERE d.id IS NULL AND m.state!='active' AND r.status IN ('interrupted','ready','deleted') ORDER BY m.rowid DESC"
            ) {
                obj(
                    "id" to it.getText(0),
                    "title" to
                        it.getText(1).ifBlank { if (it.getText(2) == "en") "Meeting" else "会议" },
                    "kind" to "recording",
                    "excerpt" to "",
                )
            }) result.put(doc)
        return result
    }

    fun readMeeting(id: String): JSONObject? {
        val record =
            readRows(
                    "SELECT r.status,m.topic,m.lang FROM recordings r JOIN meetings m ON m.id=r.meeting WHERE r.meeting=? AND m.state!='active' AND r.status IN ('ready','interrupted','deleted')",
                    id,
                ) {
                    Triple(it.getText(0), it.getText(1), it.getText(2))
                }
                .firstOrNull()
        val doc = document(id)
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
                                "SELECT sample,reason FROM recording_gaps WHERE meeting=? ORDER BY sample",
                                id,
                            ) {
                                obj("sample" to it.getLong(0), "reason" to it.getText(1))
                            }
                        ),
                ),
            )
    }

    @Synchronized
    fun saveArchive(p: Pending, title: String, note: String) {
        if (rows("SELECT 1 FROM meetings WHERE id=? AND state='pending'", p.id) { true }.isEmpty())
            return
        addDocument(p.id, title, "meeting", listOf(note))
        archived(p.id)
    }

    @Synchronized
    fun addDocument(id: String, title: String, kind: String, pages: List<String>): String =
        transaction {
            if (rows("SELECT id FROM docs WHERE id=?", id) { it.getText(0) }.isNotEmpty())
                return@transaction id
            val body = pages.joinToString("\n\n")
            require(body.isNotBlank()) { "noText" }
            require(body.length <= 2_000_000) { "fileLarge" }
            exec(
                "INSERT INTO docs VALUES(?,?,?,?,?)",
                id,
                title.take(180),
                kind,
                body,
                System.currentTimeMillis().toString(),
            )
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
            id
        }

    fun search(question: String, topic: String, pinned: String = ""): List<Source> {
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
        val tokens = terms("$question $topic").distinct().filterNot { it in ignored }.take(60)
        fun source(s: SQLiteStatement) =
            Source(
                s.getText(0),
                s.getText(1),
                s.getText(2),
                s.getLong(3).toInt(),
                s.getLong(4).toInt(),
            )
        val columns = "SELECT d.id,d.title,c.body,c.page,c.offset "
        val selected =
            if (pinned.isBlank()) emptyList()
            else
                readRows(
                    columns +
                        "FROM chunks c JOIN docs d ON d.id=c.doc WHERE d.id=? ORDER BY c.n LIMIT 1",
                    pinned,
                    read = ::source,
                )
        val ranked =
            if (tokens.isEmpty()) emptyList()
            else
                readRows(
                    "SELECT d.id,d.title,c.body,c.page,c.offset,d.rowid " +
                        "FROM idx JOIN chunks c ON c.n=idx.rowid JOIN docs d ON d.id=c.doc WHERE idx MATCH ? ORDER BY bm25(idx),d.rowid DESC LIMIT 32",
                    tokens.joinToString(" OR ") { "\"" + it + "\"" },
                ) {
                    source(it) to it.getLong(5)
                }
        val found = ranked.map { it.first }
        // Reserve room for recent evidence when older meeting questions use nearly identical
        // wording.
        val keywords = terms(question).distinct().filterNot { it in ignored }
        val newest =
            ranked
                .filter { (hit, _) ->
                    val words = terms(hit.text).toHashSet()
                    keywords.isNotEmpty() &&
                        keywords.count { it in words } >= minOf(2, keywords.size)
                }
                .maxByOrNull { it.second }
                ?.first
        val pinnedHit =
            selected.firstOrNull()?.let { first -> found.firstOrNull { it.id == pinned } ?: first }
        return (listOfNotNull(pinnedHit, found.firstOrNull(), newest) + found)
            .distinctBy { it.text }
            .take(3)
    }

    fun recent(): List<Source> =
        readRows(
            "SELECT d.id,d.title,c.body,c.page,c.offset FROM docs d JOIN chunks c ON c.n=(SELECT min(n) FROM chunks WHERE doc=d.id) ORDER BY d.created DESC LIMIT 3"
        ) { s ->
            Source(
                s.getText(0),
                s.getText(1),
                s.getText(2),
                s.getLong(3).toInt(),
                s.getLong(4).toInt(),
            )
        }

    fun documents() =
        jsonList(
            readRows("SELECT id,title,kind,substr(body,1,180) FROM docs ORDER BY created DESC") {
                obj(
                    "id" to it.getText(0),
                    "title" to it.getText(1),
                    "kind" to it.getText(2),
                    "excerpt" to it.getText(3),
                )
            }
        )

    fun document(id: String) =
        readRows("SELECT title,body FROM docs WHERE id=?", id) {
                obj("title" to it.getText(0), "text" to it.getText(1))
            }
            .firstOrNull()

    @Synchronized
    fun delete(id: String) {
        deleteAudio(id)
        transaction {
            exec("DELETE FROM docs WHERE id=?", id)
            exec("DELETE FROM meetings WHERE id=?", id)
        }
    }

    fun preferences() = readRows("SELECT text FROM prefs ORDER BY rowid") { it.getText(0) }

    @Synchronized
    fun editPreference(previous: String, value: String) = transaction {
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
            exec("INSERT OR IGNORE INTO prefs VALUES(?)", value.trim())
        }
    }

    @Synchronized
    fun start(topic: String, lang: String, id: String = UUID.randomUUID().toString()): String =
        id.also { exec("INSERT INTO meetings VALUES(?,?,?,'active')", it, topic, lang) }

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
