// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.sqlite.SQLiteStatement

internal fun Library.createFactTables() {
    exec(
        """CREATE TABLE IF NOT EXISTS mc_alias(project TEXT REFERENCES mc_project(id),alias TEXT,
        PRIMARY KEY(project,alias))"""
    )
    exec("INSERT OR IGNORE INTO mc_alias SELECT id,trim(label) FROM mc_project WHERE ungrouped=0")
    for (change in listOf("INSERT", "UPDATE OF label")) {
        exec(
            """CREATE TRIGGER IF NOT EXISTS mc_alias_${change.substringBefore(' ')} AFTER $change ON mc_project
        WHEN new.ungrouped=0 BEGIN INSERT OR IGNORE INTO mc_alias VALUES(new.id,trim(new.label)); END"""
        )
    }
    exec(
        """CREATE TABLE IF NOT EXISTS mc_hold(
        project TEXT REFERENCES mc_project(id),item TEXT NOT NULL,through INTEGER NOT NULL,
        PRIMARY KEY(project,item))"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS mc_fact(
        id TEXT NOT NULL,revision INTEGER NOT NULL,project TEXT NOT NULL REFERENCES mc_project(id),
        kind TEXT NOT NULL,subject TEXT NOT NULL,predicate TEXT NOT NULL,value TEXT NOT NULL,unit TEXT,
        negated INTEGER NOT NULL,start INTEGER,until INTEGER,status TEXT NOT NULL,
        parent TEXT,parent_revision INTEGER,outcome TEXT NOT NULL,item TEXT NOT NULL,through INTEGER NOT NULL,head INTEGER NOT NULL DEFAULT 1,
        PRIMARY KEY(id,revision),FOREIGN KEY(parent,parent_revision) REFERENCES mc_fact(id,revision))"""
    )
    exec("CREATE INDEX IF NOT EXISTS mc_links ON mc_fact(parent)")
    exec("CREATE UNIQUE INDEX IF NOT EXISTS mc_head ON mc_fact(id) WHERE head=1")
    exec(
        "CREATE INDEX IF NOT EXISTS mc_key ON mc_fact(project,kind,predicate,subject) WHERE head=1"
    )
    exec(
        """CREATE TABLE IF NOT EXISTS mc_proof(
        id TEXT NOT NULL,revision INTEGER NOT NULL,pos INTEGER NOT NULL,
        root TEXT NOT NULL REFERENCES mc_root(id),doc TEXT NOT NULL,version INTEGER NOT NULL,
        imported INTEGER NOT NULL,page INTEGER NOT NULL,offset INTEGER NOT NULL,length INTEGER NOT NULL,
        event INTEGER,precision TEXT NOT NULL,zone TEXT,digest TEXT NOT NULL,
        PRIMARY KEY(id,revision,pos),FOREIGN KEY(id,revision) REFERENCES mc_fact(id,revision) ON DELETE CASCADE)"""
    )
    exec("CREATE INDEX IF NOT EXISTS mc_reference ON mc_proof(doc,version)")
    exec(
        """CREATE TABLE IF NOT EXISTS mc_receipt(
        principal TEXT NOT NULL,request TEXT NOT NULL,payload TEXT NOT NULL,
        id TEXT NOT NULL,revision INTEGER,result TEXT,error TEXT,
        PRIMARY KEY(principal,request))"""
    )
}

internal val FactRevision.version
    get() = MemoryVersion(factId, revision)

internal fun Library.appendFact(f: FactRevision, outcome: DraftOutcome) {
    if (f.revision > 1) {
        exec(
            "UPDATE mc_fact SET head=0 WHERE id=? AND revision=? AND head=1",
            f.factId,
            (f.revision - 1).toString(),
        )
        check(rows("SELECT changes()") { it.getLong(0) }.single() == 1L)
    }
    exec(
        """INSERT INTO mc_fact(id,revision,project,kind,subject,predicate,value,unit,negated,start,until,status,parent,parent_revision,outcome,item,through)
        VALUES(?,?,?,?,?,?,?,NULLIF(?,''),?,NULLIF(?,''),NULLIF(?,''),?,NULLIF(?,''),NULLIF(?,''),?,?,?)""",
        f.factId,
        f.revision.toString(),
        f.projectId,
        f.kind.name,
        f.subject.trim(),
        f.predicate.trim(),
        f.value,
        f.unit.orEmpty(),
        if (f.negated) "1" else "0",
        f.validFromMs.sql(),
        f.validUntilMs.sql(),
        f.status.name,
        f.predecessor?.id.orEmpty(),
        f.predecessor?.revision.sql(),
        outcome.name,
        holdKey(f),
        (f.latest()?.last ?: Long.MAX_VALUE).toString(),
    )
    f.evidence.forEachIndexed { i, e ->
        val text = requireNotNull(e.text)
        exec(
            """INSERT INTO mc_proof VALUES(?,?,?,?,?,?,?,?,?,?,NULLIF(?,''),?,NULLIF(?,''),?)""",
            f.factId,
            f.revision.toString(),
            i.toString(),
            e.rootId,
            e.docId,
            e.sourceVersion.sql(),
            e.importedAtMs.sql(),
            text.page.toString(),
            text.offset.toString(),
            text.length.toString(),
            e.eventTimeMs.sql(),
            e.precision.name,
            e.timeZone.orEmpty(),
            requireNotNull(e.digest),
        )
    }
}

private fun Long?.sql() = this?.toString().orEmpty()

private fun SQLiteStatement.number(i: Int) = if (isNull(i)) null else getLong(i)

private fun SQLiteStatement.string(i: Int) = if (isNull(i)) null else getText(i)

private fun Library.proofs(id: String, revision: Long) =
    rows(
        """SELECT root,doc,version,imported,page,offset,length,event,precision,zone,digest
        FROM mc_proof WHERE id=? AND revision=? ORDER BY pos""",
        id,
        revision.sql(),
    ) {
        EvidenceRef(
            it.getText(0),
            it.getText(1),
            it.getLong(2),
            it.getLong(3),
            TextRange(it.getLong(4).toInt(), it.getLong(5).toInt(), it.getLong(6).toInt()),
            eventTimeMs = it.number(7),
            precision = TimePrecision.valueOf(it.getText(8)),
            timeZone = it.string(9),
            digest = it.getText(10),
        )
    }

internal data class FactRow(val fact: FactRevision, val outcome: DraftOutcome, val head: Boolean)

internal fun Library.factRow(id: String, rev: Long? = null): FactRow? =
    rows(
            """SELECT revision,project,kind,subject,predicate,value,unit,negated,start,until,status,parent,parent_revision,outcome,head
    FROM mc_fact WHERE id=? AND ${if(rev==null)"head=1" else "revision=$rev"}""",
            id,
        ) {
            val f =
                FactRevision(
                    id,
                    it.getLong(0),
                    it.getText(1),
                    FactKind.valueOf(it.getText(2)),
                    it.getText(3),
                    it.getText(4),
                    it.getText(5),
                    it.string(6),
                    it.getLong(7) == 1L,
                    false,
                    it.number(8),
                    it.number(9),
                    FactStatus.valueOf(it.getText(10)),
                    proofs(id, it.getLong(0)),
                    it.string(11)?.let { parent -> MemoryVersion(parent, it.getLong(12)) },
                )
            FactRow(f, DraftOutcome.valueOf(it.getText(13)), it.getLong(14) == 1L)
        }
        .singleOrNull()

// Alias matching is scoped to one project. A label never grants membership.
internal fun Library.overlap(f: FactRevision): List<FactRevision> =
    rows(
            """SELECT id FROM mc_fact WHERE head=1 AND status IN ('ACTIVE','CONFLICT')
    AND project=?1 AND kind=?2 AND predicate=?3
    AND (subject=?4 OR (subject IN (SELECT alias FROM mc_alias WHERE project=?1)
    AND ?4 IN (SELECT alias FROM mc_alias WHERE project=?1)))
    AND (start IS NULL OR ?5='' OR start<CAST(?5 AS INTEGER))
    AND (until IS NULL OR ?6='' OR until>CAST(?6 AS INTEGER))""",
            f.projectId,
            f.kind.name,
            f.predicate.trim(),
            f.subject.trim(),
            f.validUntilMs.sql(),
            f.validFromMs.sql(),
        ) {
            it.getText(0)
        }
        .map { factRow(it)!!.fact }

internal data class StoredReceipt(
    val payload: String,
    val id: String,
    val revision: Long?,
    val result: String?,
    val error: MemoryError?,
)

internal fun Library.receipt(principal: String, request: String) =
    rows(
            "SELECT payload,id,revision,result,error FROM mc_receipt WHERE principal=? AND request=?",
            principal,
            request,
        ) {
            StoredReceipt(
                it.getText(0),
                it.getText(1),
                it.number(2),
                it.string(3),
                it.string(4)?.let(MemoryError::valueOf),
            )
        }
        .singleOrNull()

internal fun Library.record(principal: String, request: String, r: StoredReceipt) =
    exec(
        "INSERT INTO mc_receipt VALUES(?,?,?,?,NULLIF(?,''),NULLIF(?,''),NULLIF(?,''))",
        principal,
        request,
        r.payload,
        r.id,
        r.revision.sql(),
        r.result.orEmpty(),
        r.error?.name.orEmpty(),
    )
