// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID

internal data class MemoryOrigin(val rootId: String, val reason: String)

internal fun Library.newMemoryProject(label: String): String {
    require(label.isNotBlank() && label.length <= 120)
    val id = UUID.randomUUID().toString()
    exec("INSERT INTO mc_project(id,label) VALUES(?,?)", id, label)
    return id
}

internal fun Library.ungroupedMemoryProject() =
    rows("SELECT id FROM mc_project WHERE ungrouped=1") { it.getText(0) }.single()

internal fun Library.renameMemoryProject(project: String, label: String) {
    require(label.isNotBlank() && label.length <= 120)
    exec("UPDATE mc_project SET label=?,epoch=epoch+1 WHERE id=? AND ungrouped=0", label, project)
    check(rows("SELECT changes()") { it.getLong(0) }.single() == 1L)
    exec(
        "UPDATE docs SET project=? WHERE id IN (SELECT doc FROM mc_source WHERE project=?)",
        label,
        project,
    )
}

// Writer only. Real-time readers use MemoryEpochs.currentEpoch.
internal fun Library.memoryEpoch(project: String) =
    rows("SELECT epoch FROM mc_project WHERE id=?", project) { it.getLong(0) }.single()

internal fun Library.independentRoots(project: String) =
    rows(
            """SELECT count(DISTINCT s.root) FROM mc_source s JOIN docs d ON d.id=s.doc
    JOIN mc_root r ON s.root=r.id WHERE s.project=? AND d.enabled=1 AND s.version=d.updated
    AND s.blocked=0 AND r.origin IS NOT NULL""",
            project,
        ) {
            it.getLong(0).toInt()
        }
        .single()

/** Count only authorized, already selected evidence. Unverified inputs cannot inflate support. */
internal fun Library.independentRoots(project: String, evidence: List<EvidenceRef>): Int =
    synchronized(this) {
        evidence
            .filter { ref ->
                ref.text != null &&
                    memoryEvidence(project, ref.docId, ref.text) == ref &&
                    rows("SELECT 1 FROM mc_root WHERE id=? AND origin IS NOT NULL", ref.rootId) {
                            true
                        }
                        .isNotEmpty()
            }
            .map { it.rootId }
            .distinct()
            .size
    }

// Only a trusted native meeting or verified provenance may supply an origin key.
// Text equality can identify a copy but can never establish a new independent event.
private fun Library.origin(
    doc: String,
    project: String?,
    hash: String,
    key: String?,
): MemoryOrigin {
    val existing =
        rows("SELECT root,reason FROM mc_source WHERE doc=?", doc) {
                MemoryOrigin(it.getText(0), it.getText(1))
            }
            .singleOrNull()
    if (existing != null && key == null) return existing
    if (key != null) {
        require(key.isNotBlank())
        // Exports and crash recovery can still refer to a meeting by its native handle.
        // Prefer its recorded lineage (including a disabled root) over hashing the copy ID.
        val id =
            if (key.startsWith("meeting:")) {
                val meeting = key.removePrefix("meeting:")
                rows(
                        "SELECT s.root FROM mc_source s JOIN mc_root r ON r.id=s.root WHERE s.doc=? AND r.origin IS NOT NULL",
                        meeting,
                    ) {
                        it.getText(0)
                    }
                    .singleOrNull()
                    ?: rows("SELECT seed FROM mc_study_capture WHERE doc=?", meeting) {
                            learningKey("origin", it.getText(0))
                        }
                        .singleOrNull()
                    ?: learningKey("origin", key)
            } else learningKey("origin", key)
        exec("INSERT OR IGNORE INTO mc_root(id,origin) VALUES(?,?)", id, id)
        require(existing == null || existing.rootId == id)
        return MemoryOrigin(id, "verified")
    }
    if (project != null) {
        val roots =
            rows(
                "SELECT DISTINCT root FROM mc_source WHERE project=? AND hash=? LIMIT 2",
                project,
                hash,
            ) {
                it.getText(0)
            }
        if (roots.size == 1) return MemoryOrigin(roots.single(), "exact")
    }
    val id = UUID.randomUUID().toString()
    exec("INSERT INTO mc_root(id) VALUES(?)", id)
    return MemoryOrigin(id, "unverified")
}

/** In the caller's write transaction. Supply the exact pages used by insertDocument. */
internal fun Library.bindMemorySource(
    doc: String,
    project: String,
    pages: List<String>,
    originKey: String? = null,
    eventTimeMs: Long? = null,
    precision: TimePrecision = TimePrecision.UNKNOWN,
    timeZone: String? = null,
): MemoryOrigin {
    require((eventTimeMs == null) == (precision == TimePrecision.UNKNOWN))
    if (timeZone != null) java.time.ZoneId.of(timeZone)
    val body = pages.joinToString("\n\n")
    require(rows("SELECT body FROM docs WHERE id=?", doc) { it.getText(0) }.single() == body)
    val hash = learningKey(body)
    val source = origin(doc, project, hash, originKey)
    val label = rows("SELECT label FROM mc_project WHERE id=?", project) { it.getText(0) }.single()
    exec("UPDATE docs SET project=? WHERE id=? AND project<>?", label, doc, label)
    // A retried import must not retire its already reviewed facts. Check page boundaries
    // separately because two different paginations can have the same joined body.
    val same =
        rows(
                """SELECT 1 FROM mc_source s JOIN docs d ON d.id=s.doc
        WHERE s.doc=? AND s.project=? AND s.root=? AND s.hash=? AND s.version=d.updated
        AND coalesce(CAST(event AS TEXT),'')=? AND precision=? AND coalesce(zone,'')=?""",
                doc,
                project,
                source.rootId,
                hash,
                eventTimeMs?.toString().orEmpty(),
                precision.name,
                timeZone.orEmpty(),
            ) {
                true
            }
            .isNotEmpty()
    if (
        same &&
            rows("SELECT size FROM mc_page WHERE doc=? ORDER BY page", doc) {
                it.getLong(0).toInt()
            } == pages.map { it.length }
    )
        return source
    val blocked =
        rows("SELECT blocked FROM mc_source WHERE doc=?", doc) { it.getLong(0) }.singleOrNull()
            ?: 0L
    exec("DELETE FROM mc_source WHERE doc=?", doc)
    exec(
        """INSERT INTO mc_source(doc,project,root,reason,hash,version,imported,event,precision,zone,blocked)
        SELECT id,?,?,?,?,updated,created,NULLIF(?,''),?,NULLIF(?,''),? FROM docs WHERE id=?""",
        project,
        source.rootId,
        source.reason,
        hash,
        eventTimeMs?.toString().orEmpty(),
        precision.name,
        timeZone.orEmpty(),
        blocked.toString(),
        doc,
    )
    var offset = 0
    pages.forEachIndexed { i, page ->
        exec(
            "INSERT INTO mc_page VALUES(?,?,?,?)",
            doc,
            (i + 1).toString(),
            offset.toString(),
            page.length.toString(),
        )
        offset += page.length + 2
    }
    return source
}

internal fun Library.memoryEvidence(
    project: String,
    doc: String,
    range: TextRange,
    history: Boolean = false,
): EvidenceRef? = memoryQuote(project, doc, range, history)?.first

internal fun Library.memoryQuote(
    project: String,
    doc: String,
    range: TextRange,
    history: Boolean,
): Pair<EvidenceRef, String>? =
    rows(
            """SELECT s.root,s.version,s.imported,s.event,s.precision,s.zone,p.start,p.size,d.body
        FROM mc_source s JOIN docs d ON d.id=s.doc JOIN mc_page p ON p.doc=s.doc
        WHERE s.project=? AND s.doc=? AND s.version=d.updated AND p.page=? AND s.blocked<>2
        AND ((s.blocked=0 AND d.enabled=1) OR ?='true')""",
            project,
            doc,
            range.page.toString(),
            history.toString(),
        ) { row ->
            if (range.offset + range.length > row.getLong(7)) return@rows null
            val body = row.getText(8)
            val start = row.getLong(6).toInt() + range.offset
            val end = start + range.length
            if (
                start < 0 ||
                    end > body.length ||
                    body[start].isLowSurrogate() ||
                    body[end - 1].isHighSurrogate()
            )
                return@rows null
            val quote = body.substring(start, end)
            if (quote.isBlank()) return@rows null
            EvidenceRef(
                row.getText(0),
                doc,
                row.getLong(1),
                row.getLong(2),
                text = range,
                eventTimeMs = if (row.isNull(3)) null else row.getLong(3),
                precision = TimePrecision.valueOf(row.getText(4)),
                timeZone = if (row.isNull(5)) null else row.getText(5),
                digest = learningKey(quote),
            ) to quote
        }
        .singleOrNull()

/** Call after the legacy tables in Library.openDatabase, within its transaction. */
internal fun Library.migrateMemoryData() {
    exec(
        """CREATE TABLE IF NOT EXISTS mc_project(id TEXT PRIMARY KEY,label TEXT NOT NULL,
        ungrouped INTEGER NOT NULL DEFAULT 0,epoch INTEGER NOT NULL DEFAULT 1 CHECK(epoch BETWEEN 1 AND 9007199254740991))"""
    )
    exec(
        "CREATE UNIQUE INDEX IF NOT EXISTS mc_singleton ON mc_project(ungrouped) WHERE ungrouped=1"
    )
    exec(
        "INSERT OR IGNORE INTO mc_project(id,label,ungrouped) VALUES(?,'',1)",
        UUID.randomUUID().toString(),
    )
    exec("CREATE TABLE IF NOT EXISTS mc_root(id TEXT PRIMARY KEY,origin TEXT UNIQUE)")
    exec(
        """CREATE TABLE IF NOT EXISTS mc_source(doc TEXT PRIMARY KEY REFERENCES docs(id) ON DELETE CASCADE,
        project TEXT REFERENCES mc_project(id),root TEXT NOT NULL REFERENCES mc_root(id),reason TEXT NOT NULL,
        hash TEXT NOT NULL,version INTEGER NOT NULL,imported INTEGER NOT NULL,event INTEGER,
        precision TEXT NOT NULL DEFAULT 'UNKNOWN',zone TEXT,blocked INTEGER NOT NULL DEFAULT 0)"""
    )
    exec("CREATE INDEX IF NOT EXISTS mc_copy ON mc_source(project,hash)")
    exec("CREATE INDEX IF NOT EXISTS mc_by_root ON mc_source(root)")
    exec(
        """CREATE TABLE IF NOT EXISTS mc_page(doc TEXT NOT NULL REFERENCES mc_source(doc) ON DELETE CASCADE,
        page INTEGER NOT NULL,start INTEGER NOT NULL,size INTEGER NOT NULL,PRIMARY KEY(doc,page))"""
    )
    createStudyOrigins()
    // A legacy label (including an empty one) proves neither membership nor consent.
    while (true) {
        val batch =
            rows(
                """SELECT d.id,coalesce(n.meeting,m.id) FROM docs d LEFT JOIN recording_notes n ON n.doc=d.id
            LEFT JOIN meetings m ON m.id=d.id WHERE NOT EXISTS (SELECT 1 FROM mc_source s WHERE s.doc=d.id) LIMIT 128"""
            ) {
                it.getText(0) to if (it.isNull(1)) null else "meeting:" + it.getText(1)
            }
        if (batch.isEmpty()) break
        for ((doc, key) in batch) {
            val hash =
                rows("SELECT body FROM docs WHERE id=?", doc) { learningKey(it.getText(0)) }
                    .single()
            val source = origin(doc, null, hash, key)
            exec(
                """INSERT INTO mc_source(doc,root,reason,hash,version,imported)
                SELECT id,?,?,?,updated,created FROM docs WHERE id=?""",
                source.rootId,
                source.reason,
                hash,
                doc,
            )
        }
    }
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_attach AFTER INSERT ON mc_source BEGIN
        UPDATE mc_project SET epoch=epoch+1 WHERE id=new.project; END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_detach BEFORE DELETE ON mc_source BEGIN
        UPDATE mc_project SET epoch=epoch+1 WHERE id=old.project; END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_changed AFTER UPDATE OF body,updated,enabled ON docs
        WHEN old.body<>new.body OR old.updated<>new.updated OR old.enabled<>new.enabled BEGIN
        UPDATE mc_source SET version=0 WHERE doc=new.id; END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_invalid BEFORE UPDATE OF version,blocked ON mc_source BEGIN
        UPDATE mc_project SET epoch=epoch+1 WHERE id=old.project; END"""
    )
    createFactTables()
    createMemoryCleanup()
}
