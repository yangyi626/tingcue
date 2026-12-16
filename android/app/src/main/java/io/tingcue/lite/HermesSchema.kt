// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.security.MessageDigest
import java.util.UUID

internal const val LEARNING_SCHEMA = 2L
internal const val NATIVE_REVIEW = 2

/** Length-delimited hashes, never user-controlled path components. */
internal fun learningKey(vararg fields: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    fields.forEach {
        val bytes = it.toByteArray()
        md.update(bytes.size.toString().toByteArray())
        md.update(':'.code.toByte())
        md.update(bytes)
    }
    val hex = "0123456789abcdef"
    return buildString(64) {
        for (byte in md.digest()) {
            append(hex[(byte.toInt() shr 4) and 15])
            append(hex[byte.toInt() and 15])
        }
    }
}

/** Runs in Library's migration transaction, after the v1 experience and attribution tables. */
internal fun Library.createHermesSchema(version: Long) {
    if (version < LEARNING_SCHEMA) {
        exec("ALTER TABLE experience ADD COLUMN realm TEXT NOT NULL DEFAULT ''")
        exec("DROP INDEX experience_scope")
        exec(
            "CREATE UNIQUE INDEX experience_scope ON experience(project,scene,lang,goal,realm) WHERE current=1"
        )
        exec(
            """CREATE TABLE hermes_settings(
            id INTEGER PRIMARY KEY CHECK(id=1), profile TEXT UNIQUE NOT NULL,
            revision INTEGER NOT NULL DEFAULT 0, epoch INTEGER NOT NULL DEFAULT 0,
            keep INTEGER NOT NULL DEFAULT 0, reflect INTEGER NOT NULL DEFAULT 0,
            apply_methods INTEGER NOT NULL DEFAULT 0)"""
        )
        exec("INSERT INTO hermes_settings(id,profile) VALUES(1,?)", UUID.randomUUID().toString())
        // The reference document ID disambiguates projects with identical display names.
        // No row is backfilled. Recording or style permission cannot enroll a meeting.
        exec(
            """CREATE TABLE hermes_session(
            doc TEXT PRIMARY KEY REFERENCES meetings(id) ON DELETE CASCADE,
            anchor TEXT NOT NULL REFERENCES docs(id) ON DELETE CASCADE,
            role_key TEXT NOT NULL, epoch INTEGER NOT NULL)"""
        )
        exec(
            """CREATE TABLE hermes_sync(
            scope TEXT PRIMARY KEY, token TEXT NOT NULL, op TEXT NOT NULL,
            attempts INTEGER NOT NULL DEFAULT 0)"""
        )
        exec(
            """CREATE TABLE hermes_projection(
            profile TEXT NOT NULL,scope TEXT NOT NULL,kind TEXT NOT NULL,object_id TEXT NOT NULL,
            revision INTEGER NOT NULL,locator TEXT NOT NULL,digest TEXT NOT NULL,
            consent INTEGER NOT NULL,PRIMARY KEY(profile,scope,kind,object_id,revision))"""
        )
        exec("CREATE INDEX hermes_scopes ON hermes_projection(scope)")
        exec(
            """CREATE TABLE review_run(
            job TEXT PRIMARY KEY REFERENCES learning_job(id) ON DELETE CASCADE,
            scope TEXT NOT NULL, base_revision INTEGER NOT NULL, stage TEXT NOT NULL,
            request_count INTEGER NOT NULL DEFAULT 0, started INTEGER NOT NULL DEFAULT 0,
            reason TEXT NOT NULL DEFAULT '', digest TEXT NOT NULL DEFAULT '')"""
        )
        exec("CREATE INDEX review_scope ON review_run(scope,stage)")
        exec(
            """CREATE TABLE review_budget(
            day TEXT PRIMARY KEY, tasks INTEGER NOT NULL DEFAULT 0,
            requests INTEGER NOT NULL DEFAULT 0, input_tokens INTEGER NOT NULL DEFAULT 0,
            output_tokens INTEGER NOT NULL DEFAULT 0)"""
        )
        exec(
            """CREATE TABLE skill_draft(
            id TEXT PRIMARY KEY, scope TEXT UNIQUE NOT NULL, job TEXT NOT NULL REFERENCES
            review_run(job) ON DELETE CASCADE, base_revision INTEGER NOT NULL, consent INTEGER NOT NULL,
            content TEXT NOT NULL, digest TEXT NOT NULL, status TEXT NOT NULL, stamp INTEGER NOT NULL)"""
        )
        exec(
            """CREATE TABLE skill_proof(
            draft TEXT NOT NULL REFERENCES skill_draft(id) ON DELETE CASCADE,
            job TEXT NOT NULL REFERENCES review_run(job) ON DELETE CASCADE,
            PRIMARY KEY(draft,job))"""
        )
        exec(
            """CREATE TABLE hermes_feedback(
            turn INTEGER PRIMARY KEY REFERENCES turns(n) ON DELETE CASCADE,
            item TEXT NOT NULL,revision INTEGER NOT NULL,
            FOREIGN KEY(item,revision) REFERENCES experience(id,revision) ON DELETE CASCADE)"""
        )
        // Never depend on higher-level code remembering to invalidate a projection. Enqueue in
        // the same transaction as a cascading erase; queue rows contain only opaque locators.
        exec(
            """CREATE TRIGGER forget_review BEFORE DELETE ON review_run BEGIN
            INSERT OR REPLACE INTO hermes_sync(scope,token,op) VALUES(OLD.scope,lower(hex(randomblob(16))),'erase');
            DELETE FROM hermes_projection WHERE scope=OLD.scope;
            DELETE FROM skill_draft WHERE id IN (SELECT draft FROM skill_proof WHERE job=OLD.job);
            END"""
        )
        exec(
            """CREATE TRIGGER forget_method BEFORE DELETE ON experience WHEN OLD.realm<>'' BEGIN
            INSERT OR REPLACE INTO hermes_sync(scope,token,op) VALUES(OLD.realm,lower(hex(randomblob(16))),'erase');
            DELETE FROM hermes_projection WHERE scope=OLD.realm;
            END"""
        )
        exec(
            """CREATE TRIGGER forget_anchor BEFORE DELETE ON hermes_session BEGIN
            DELETE FROM learning_job WHERE doc=OLD.doc AND extractor=2;
            END"""
        )
        exec(
            """CREATE TRIGGER move_anchor AFTER UPDATE OF project,enabled ON docs
            WHEN (OLD.project<>'' AND NEW.project<>OLD.project) OR NEW.enabled<>OLD.enabled BEGIN
            DELETE FROM hermes_session WHERE anchor=OLD.id OR doc=OLD.id;
            END"""
        )
        exec("PRAGMA user_version=$LEARNING_SCHEMA")
    }
    exec(
        """CREATE TABLE IF NOT EXISTS hermes_preference(
        uid TEXT PRIMARY KEY REFERENCES pref_metadata(uid) ON DELETE CASCADE, revision INTEGER NOT NULL)"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS expire_preference AFTER UPDATE OF active,revision ON pref_metadata
        WHEN NEW.active=0 OR NEW.revision<>OLD.revision BEGIN
        DELETE FROM hermes_preference WHERE uid=OLD.uid;
        END"""
    )
    exec(
        """CREATE TRIGGER IF NOT EXISTS unmirror_pref BEFORE DELETE ON hermes_preference BEGIN
        DELETE FROM hermes_projection WHERE scope='$preferenceRealm';
        INSERT OR REPLACE INTO hermes_sync(scope,token,op) VALUES('$preferenceRealm',lower(hex(randomblob(16))),'refresh');
        END"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS review_input(
        job TEXT PRIMARY KEY REFERENCES review_run(job) ON DELETE CASCADE,
        peer TEXT REFERENCES review_run(job) ON DELETE CASCADE, seal TEXT NOT NULL)"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS skill_revision(
        item TEXT NOT NULL, revision INTEGER NOT NULL, digest TEXT NOT NULL, owner TEXT NOT NULL,
        PRIMARY KEY(item,revision), FOREIGN KEY(item,revision) REFERENCES experience(id,revision)
        ON DELETE CASCADE)"""
    )
    // Daily aggregates intentionally outlive deleted content. An interrupted request
    // must keep its reservation and must never be presented as a confirmed free call.
    val budgetFields = rows("PRAGMA table_info(review_budget)") { it.getText(1) }
    for (field in listOf("acknowledged", "metered")) {
        if (field !in budgetFields)
            exec("ALTER TABLE review_budget ADD COLUMN $field INTEGER NOT NULL DEFAULT 0")
    }
    createHermesFeedback()
    // A process death may leave a temporary reviewer home. Invalidate its whole generation,
    // then erase the directory before rebuilding any still-authorized fragments.
    exec(
        """INSERT OR REPLACE INTO hermes_sync(scope,token,op)
        SELECT scope,lower(hex(randomblob(16))),'refresh' FROM review_run
        WHERE stage IN ('authorized','sending')"""
    )
    exec("DELETE FROM hermes_projection WHERE scope IN (SELECT scope FROM hermes_sync)")
    // A paid request may have left the phone. Recovery never silently resends it.
    exec("UPDATE review_run SET stage='unknown', reason='INTERRUPTED' WHERE stage='sending'")
    exec(
        "UPDATE learning_job SET stage='queued' WHERE extractor=2 AND stage='authorized' AND id IN (SELECT job FROM review_run WHERE request_count=0)"
    )
    exec("UPDATE review_run SET stage='queued' WHERE stage='authorized' AND request_count=0")
}
