// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Called inside the original Library migration. No historical source is enrolled. */
internal fun Library.createExperienceTables(version: Long) {
    if (version == 0L) {
        exec(
            """CREATE TABLE learning_job(
            id TEXT PRIMARY KEY,doc TEXT NOT NULL REFERENCES docs(id) ON DELETE CASCADE,
            version INTEGER NOT NULL,n INTEGER NOT NULL REFERENCES turns(n) ON DELETE CASCADE,
            revision INTEGER NOT NULL,prior INTEGER NOT NULL REFERENCES turns(n) ON DELETE CASCADE,
            prior_revision INTEGER NOT NULL,consent INTEGER NOT NULL,extractor INTEGER NOT NULL,
            stage TEXT NOT NULL,attempts INTEGER NOT NULL DEFAULT 0,wake INTEGER NOT NULL DEFAULT 0,
            fingerprint TEXT NOT NULL,goal TEXT NOT NULL,role TEXT NOT NULL,
            UNIQUE(doc,version,n,revision,consent,extractor))"""
        )
        exec("CREATE INDEX learning_queue ON learning_job(stage,wake)")
        exec("CREATE INDEX learning_dedup ON learning_job(fingerprint)")
        exec(
            """CREATE TABLE experience(
            id TEXT NOT NULL,revision INTEGER NOT NULL,current INTEGER NOT NULL,
            project TEXT NOT NULL,scene TEXT NOT NULL,lang TEXT NOT NULL,goal TEXT NOT NULL,
            status TEXT NOT NULL,consent INTEGER NOT NULL,expires INTEGER NOT NULL,
            judgment TEXT NOT NULL,action TEXT NOT NULL,reasoning TEXT NOT NULL,boundary TEXT NOT NULL,
            stamp INTEGER NOT NULL,PRIMARY KEY(id,revision))"""
        )
        exec("CREATE UNIQUE INDEX experience_current ON experience(id) WHERE current=1")
        exec(
            "CREATE UNIQUE INDEX experience_scope ON experience(project,scene,lang,goal) WHERE current=1"
        )
        // Signal and provenance resolve from the exact pair of turns. No transcript copies.
        exec(
            """CREATE TABLE experience_evidence(
            item TEXT NOT NULL,revision INTEGER NOT NULL,job TEXT NOT NULL REFERENCES learning_job(id) ON DELETE CASCADE,
            PRIMARY KEY(item,revision,job),FOREIGN KEY(item,revision) REFERENCES experience(id,revision) ON DELETE CASCADE)"""
        )
        exec("CREATE INDEX evidence_job ON experience_evidence(job)")
        exec(
            """CREATE TABLE experience_event(
            item TEXT NOT NULL,revision INTEGER NOT NULL,round TEXT NOT NULL,kind TEXT NOT NULL,
            stamp INTEGER NOT NULL,source INTEGER REFERENCES turns(n) ON DELETE CASCADE,
            PRIMARY KEY(item,revision,round,kind),
            FOREIGN KEY(item,revision) REFERENCES experience(id,revision) ON DELETE CASCADE)"""
        )
        exec("CREATE INDEX event_source ON experience_event(source)")
        // Remove every derived revision before a cascade loses the link. A partial method must
        // never silently survive deletion of a counterexample or the user's own correction.
        exec(
            """CREATE TRIGGER retire_experience BEFORE DELETE ON learning_job BEGIN
            DELETE FROM experience WHERE id IN (SELECT item FROM experience_evidence WHERE job=OLD.id);
            END"""
        )
        exec(
            """CREATE VIEW current_observation AS SELECT j.*,d.project,c.scene,m.lang,d.title,
            t.body,s.body AS signal,t.start_sample,t.end_sample,m.started
            FROM learning_job j JOIN docs d ON d.id=j.doc AND d.updated=j.version AND d.enabled=1
            JOIN meetings m ON m.id=d.id AND m.state='archived'
            JOIN meeting_context c ON c.meeting=d.id
            JOIN turns t ON t.meeting=d.id AND t.n=j.n AND t.role='room'
            JOIN turns s ON s.meeting=d.id AND s.n=j.prior AND s.role='room'
            JOIN turn_attribution a ON a.n=t.n AND a.revision=j.revision AND a.identity='SELF'
                AND a.origin='manual' AND a.quality='clear'
            JOIN turn_attribution b ON b.n=s.n AND b.revision=j.prior_revision AND b.identity='OTHER'
                AND b.origin='manual' AND b.quality='clear'"""
        )
        exec("PRAGMA user_version=1")
    }
    // A crash after transport authorization is indistinguishable from a paid request.
    exec("UPDATE learning_job SET stage='unknown' WHERE stage='sending'")
}

internal fun Library.retireExperiences(doc: String) {
    experienceEpoch.incrementAndGet()
    // Invalidate both the SQLite mapping and the queued disk projection on a correction.
    exec("DELETE FROM learning_job WHERE doc=? AND extractor=2",doc)
    exec("DELETE FROM experience_event WHERE source IN (SELECT n FROM turns WHERE meeting=?)", doc)
    // A correction or move keeps the user's edits paused for inspection. Old links remain
    // solely for cascading erasure if the source is later deleted. Never reactivate on enable.
    val affected =
        cards(
            """current=1 AND id IN (SELECT e.item FROM experience_evidence e
        JOIN learning_job j ON j.id=e.job WHERE j.doc=? AND e.revision=experience.revision)""",
            doc,
        )
    for (card in affected) {
        val approved =
            rows("SELECT 1 FROM experience WHERE id=? AND status='active' LIMIT 1", card.id) {
                    true
                }
                .isNotEmpty()
        if (approved) {
            publish(card.copy(status = "invalid", revision = card.revision + 1), emptyList())
            exec(
                """UPDATE learning_job SET stage='invalid' WHERE id IN
                (SELECT job FROM experience_evidence WHERE item=?)""",
                card.id,
            )
        } else exec("DELETE FROM experience WHERE id=?", card.id)
    }
    exec(
        """DELETE FROM learning_job WHERE doc=? AND NOT EXISTS(
        SELECT 1 FROM experience_evidence WHERE job=learning_job.id)""",
        doc,
    )
}

internal fun Library.eraseExperiences() {
    experienceEpoch.incrementAndGet()
    exec("DELETE FROM experience")
    exec("DELETE FROM learning_job")
}

internal fun Library.revokeExperiments(before: Long) {
    experienceEpoch.incrementAndGet()
    exec(
        """DELETE FROM experience WHERE id IN (SELECT id FROM experience WHERE realm='' AND consent<?
        AND status IN ('pending','conflict') AND current=1 AND id NOT IN
        (SELECT id FROM experience WHERE status='active'))""",
        before.toString(),
    )
    exec(
        """DELETE FROM learning_job WHERE extractor=1 AND consent<? AND NOT EXISTS(
        SELECT 1 FROM experience_evidence e WHERE e.job=learning_job.id)""",
        before.toString(),
    )
}
