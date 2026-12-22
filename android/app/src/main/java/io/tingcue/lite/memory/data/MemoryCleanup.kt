// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** All invalidation SQL runs on the legacy writer, including cascades from docs. */
internal fun Library.createMemoryCleanup() {
    exec(
        """CREATE TABLE IF NOT EXISTS mc_block(project TEXT REFERENCES mc_project(id),
        root TEXT REFERENCES mc_root(id),level INTEGER NOT NULL,PRIMARY KEY(project,root))"""
    )
    exec("CREATE TABLE IF NOT EXISTS mc_cleanup(id TEXT PRIMARY KEY)")
    exec("CREATE TABLE IF NOT EXISTS mc_forgotten(id TEXT PRIMARY KEY)")
    exec(
        "CREATE TABLE IF NOT EXISTS mc_dirty(project TEXT PRIMARY KEY REFERENCES mc_project(id),epoch INTEGER NOT NULL)"
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_dirty_epoch AFTER UPDATE OF epoch ON mc_project BEGIN
        INSERT INTO mc_dirty VALUES(new.id,new.epoch) ON CONFLICT(project) DO UPDATE SET epoch=excluded.epoch;
        END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS mc_check_root AFTER INSERT ON mc_source
        WHEN EXISTS(SELECT 1 FROM mc_block WHERE project=new.project AND root=new.root) BEGIN
        UPDATE mc_source SET blocked=max(blocked,(SELECT level FROM mc_block WHERE project=new.project AND root=new.root))
        WHERE doc=new.doc; END"""
    )

    // Freeze the affected IDs now. A later revision or reimport must not be swept into an old job.
    for ((name, event) in
        listOf("gone" to "DELETE", "edit" to "UPDATE OF version", "block" to "UPDATE OF blocked")) {
        val disabled = if (name == "block") "new.blocked=1" else "0"
        val affected = "SELECT id FROM mc_proof WHERE doc=old.doc AND version=old.version"
        exec(
            """CREATE TRIGGER IF NOT EXISTS mc_retire_$name BEFORE $event ON mc_source
            WHEN old.project IS NOT NULL BEGIN
            INSERT INTO mc_hold(project,item,through)
                SELECT project,item,through FROM mc_fact
                WHERE head=1 AND status IN ('ACTIVE','CONFLICT') AND id IN ($affected)
                ON CONFLICT(project,item) DO UPDATE SET through=max(through,excluded.through);
            UPDATE mc_fact SET status=CASE WHEN $disabled THEN 'DISABLED' ELSE 'REVOKED' END
                WHERE head=1 AND id IN ($affected);
            INSERT OR IGNORE INTO mc_cleanup SELECT id FROM mc_fact WHERE head=1 AND NOT ($disabled)
                AND id IN ($affected);
            END"""
        )
    }
}

/** Inside gate.write, after checking the native authorization to manage this project. */
internal fun Library.blockMemorySource(project: String, doc: String, revoke: Boolean) {
    val root =
        rows("SELECT root FROM mc_source WHERE doc=? AND project=?", doc, project) { it.getText(0) }
            .single()
    val level = if (revoke) "2" else "1"
    exec(
        """INSERT INTO mc_block VALUES(?,?,?) ON CONFLICT(project,root)
        DO UPDATE SET level=max(level,excluded.level)""",
        project,
        root,
        level,
    )
    exec(
        "UPDATE mc_source SET blocked=? WHERE project=? AND root=? AND blocked<CAST(? AS INTEGER)",
        level,
        project,
        root,
        level,
    )
}

internal fun Library.forgotten(id: String) =
    rows(
            "SELECT 1 FROM mc_forgotten WHERE id=?1 UNION ALL SELECT 1 FROM mc_cleanup WHERE id=?1",
            id,
        ) {
            true
        }
        .isNotEmpty()

/** One atomic batch. Keep only opaque tombstones and request hashes, never stale proof text. */
internal fun Library.purgeMemoryBatch(): Int {
    val ids = rows("SELECT id FROM mc_cleanup ORDER BY rowid LIMIT 64") { it.getText(0) }
    for (id in ids) {
        exec("INSERT OR IGNORE INTO mc_forgotten VALUES(?)", id)
        exec("UPDATE mc_fact SET parent=NULL,parent_revision=NULL WHERE parent=?", id)
        exec("DELETE FROM mc_fact WHERE id=?", id)
        exec("DELETE FROM mc_cleanup WHERE id=?", id)
    }
    return ids.size
}

/** Worker only. A rebuild must be idempotent and publish only if the epoch still matches. */
internal fun MemoryEpochs.cleanMemory(rebuild: (String, Long) -> Boolean): Boolean {
    while (write { db.purgeMemoryBatch() } == 64) {
        /* release writer between batches */
    }
    val jobs = db.rows("SELECT project,epoch FROM mc_dirty") { it.getText(0) to it.getLong(1) }
    for ((project, epoch) in jobs) {
        if (currentEpoch(project) != epoch || !rebuild(project, epoch)) return false
        val cleared = write {
            db.exec("DELETE FROM mc_dirty WHERE project=? AND epoch=?", project, epoch.toString())
            db.rows("SELECT changes()") { it.getLong(0) }.single() == 1L
        }
        if (!cleared) return false
    }
    return db.rows("SELECT 1 FROM mc_dirty UNION ALL SELECT 1 FROM mc_cleanup LIMIT 1") { true }
        .isEmpty()
}
