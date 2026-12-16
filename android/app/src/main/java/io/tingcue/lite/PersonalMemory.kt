// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject

internal fun Library.createMemoryTables() {
    exec(
        """CREATE TABLE IF NOT EXISTS personal_memory(
        id TEXT PRIMARY KEY, kind TEXT NOT NULL, body TEXT NOT NULL, project TEXT NOT NULL,scene TEXT NOT NULL,lang TEXT NOT NULL,
        status TEXT NOT NULL,revision INTEGER NOT NULL, origin TEXT NOT NULL)"""
    )
    exec("CREATE INDEX IF NOT EXISTS memory_status ON personal_memory(status,project,scene,lang)")
    exec(
        """CREATE TABLE IF NOT EXISTS memory_source(
        item TEXT REFERENCES personal_memory(id) ON DELETE CASCADE, doc TEXT REFERENCES docs(id) ON DELETE CASCADE,
        version INTEGER NOT NULL, n INTEGER REFERENCES turns(n) ON DELETE CASCADE, revision INTEGER NOT NULL,
        PRIMARY KEY(item,doc))"""
    )
    exec("CREATE INDEX IF NOT EXISTS source_doc ON memory_source(doc)")
    exec(
        """CREATE VIEW IF NOT EXISTS current_memory_source AS
          SELECT s.item,s.doc,s.n,s.version,s.revision,d.title,t.body
          FROM memory_source s JOIN docs d ON d.id=s.doc AND d.enabled=1 AND d.updated=s.version
          JOIN turns t ON t.n=s.n AND t.meeting=s.doc AND t.role='room'
          JOIN turn_attribution a ON a.n=s.n AND a.revision=s.revision
          WHERE a.identity='SELF' AND a.quality='clear'"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS decision_signal(
        doc TEXT REFERENCES docs(id) ON DELETE CASCADE, concept TEXT, consent INTEGER, n INTEGER REFERENCES turns(n) ON DELETE CASCADE,
        PRIMARY KEY(doc,concept))"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS tip_source(
        meeting TEXT REFERENCES meetings(id) ON DELETE CASCADE,turn INTEGER,kind TEXT,source TEXT,revision INTEGER,
        PRIMARY KEY(meeting,turn,kind,source))"""
    )
    // A pointer only. Changing or deleting a document must not leave an excerpt behind.
    exec(
        """CREATE TABLE IF NOT EXISTS tip_quote(
        meeting TEXT NOT NULL,turn INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind='doc'),
        source TEXT NOT NULL,answer_n INTEGER NOT NULL REFERENCES turns(n) ON DELETE CASCADE,
        chunk_n INTEGER NOT NULL, start INTEGER NOT NULL, length INTEGER NOT NULL,
        PRIMARY KEY(meeting,turn),
        FOREIGN KEY(meeting,turn,kind,source) REFERENCES tip_source(meeting,turn,kind,source) ON DELETE CASCADE)"""
    )
}

// Preview and mutation must agree even when more than two meetings support one decision.
internal const val losesSupport =
    """(SELECT count(*) FROM current_memory_source other
    WHERE other.item=s.item AND other.doc<>s.doc)<2"""

internal fun Library.invalidateMemories(doc: String) {
    exec("DELETE FROM decision_signal WHERE doc=?", doc)
    val insufficient = "SELECT s.item FROM memory_source s WHERE s.doc=? AND $losesSupport"
    exec("DELETE FROM personal_memory WHERE status='pending' AND id IN ($insufficient)", doc)
    exec(
        """UPDATE personal_memory SET status=CASE WHEN id IN ($insufficient) THEN 'invalid' ELSE status END,
           revision=revision+1 WHERE id IN(SELECT item FROM memory_source WHERE doc=?)""",
        doc,
        doc,
    )
    exec("DELETE FROM memory_source WHERE doc=?", doc)
}

// Once a person declines, forgets or detaches a decision, its old statements cannot seed
// the next suggestion. Keep the original meeting and its analysis marker intact.
private fun Library.retireSignals(id: String) {
    exec("DELETE FROM decision_signal WHERE n IN (SELECT n FROM memory_source WHERE item=?)", id)
}

internal fun Library.memories() =
    synchronized(this) {
        jsonList(
            rows(
                    """SELECT id,kind,body,project,scene,lang,status,revision,origin FROM personal_memory
        ORDER BY (status='pending') DESC,rowid DESC"""
                ) {
                    obj(
                        "id" to it.getText(0),
                        "kind" to it.getText(1),
                        "body" to it.getText(2),
                        "project" to it.getText(3),
                        "scene" to it.getText(4),
                        "lang" to it.getText(5),
                        "status" to it.getText(6),
                        "revision" to it.getLong(7),
                        "origin" to it.getText(8),
                    )
                }
                .map { item ->
                    item.put(
                        "sources",
                        jsonList(
                            rows(
                                """SELECT title,body,n FROM current_memory_source WHERE item=? ORDER BY n DESC""",
                                item.getString("id"),
                            ) {
                                obj(
                                    "title" to it.getText(0),
                                    "sample" to it.getText(1),
                                    "turn" to it.getLong(2),
                                )
                            }
                        ),
                    )
                }
        )
    }

internal fun Library.applyMemory(args: JSONObject, consent: Long? = null) =
    synchronized(this) {
        val op = UUID.fromString(args.getString("opId")).toString()
        val id = args.optString("id").ifBlank { op }
        val action = args.getString("action")
        transaction {
            if (rows("SELECT 1 FROM personal_operation WHERE id=?", op) { true }.isNotEmpty())
                return@transaction
            val expected = args.getLong("expectedRevision")
            val old =
                rows("SELECT revision,status,kind,origin FROM personal_memory WHERE id=?", id) { s
                        ->
                        List(4) { s.getText(it) }
                    }
                    .firstOrNull()
            check(
                (old != null && old[0].toLong() == expected) ||
                    (old == null && action == "save" && expected == 0L)
            ) {
                "STALE"
            }
            val status = old?.get(1)
            val eventName =
                when (action) {
                    "delete",
                    "dismiss" -> {
                        check((action == "dismiss") == (status == "pending")) { "STALE" }
                        retireSignals(id)
                        exec("DELETE FROM personal_memory WHERE id=?", id)
                        if (action == "dismiss") "ignored" else "forgotten"
                    }
                    "pause",
                    "resume" -> {
                        require(status == if (action == "pause") "active" else "paused") { "STALE" }
                        val enabled = action == "resume"
                        if (enabled)
                            check(
                                rows(
                                        """SELECT 1 FROM personal_memory a JOIN personal_memory b
                    ON a.project=b.project AND a.scene=b.scene AND a.lang=b.lang AND a.kind=b.kind
                    WHERE a.id=? AND b.status='active' AND (a.kind='decision' OR a.body=b.body)""",
                                        id,
                                    ) {
                                        true
                                    }
                                    .isEmpty()
                            ) {
                                "CONFLICT"
                            }
                        exec(
                            "UPDATE personal_memory SET status=?,revision=revision+1 WHERE id=?",
                            if (enabled) "active" else "paused",
                            id,
                        )
                        if (enabled) "resumed" else "paused"
                    }
                    "save",
                    "accept",
                    "detach" -> {
                        val body = args.getString("body").trim()
                        val kind = args.getString("kind")
                        val scene = args.optString("scene")
                        val lang = args.optString("lang")
                        val project = args.optString("project").trim()
                        require(
                            kind in listOf("decision", "experience", "constraint") &&
                                (old == null || old[2] == kind)
                        )
                        require(
                            scene in listOf("", "discussion", "briefing", "speech") &&
                                lang in listOf("", "zh", "en")
                        )
                        require(body.length in 1..180 && project.length <= 120) { "LIMIT" }
                        if (action == "accept") {
                            check(
                                status == "pending" &&
                                    rows(
                                            """SELECT count(DISTINCT ms.doc) FROM current_memory_source ms
                                    JOIN decision_signal ds ON ds.doc=ms.doc AND ds.n=ms.n
                                    WHERE ms.item=? AND (?='' OR ds.consent=?)""",
                                            id,
                                            consent?.toString().orEmpty(),
                                            consent?.toString().orEmpty(),
                                        ) {
                                            it.getLong(0)
                                        }
                                        .single() >= 2
                            ) {
                                "STALE"
                            }
                        } else if (action == "detach") {
                            require(
                                old != null &&
                                    old[3] == "derived" &&
                                    args.optBoolean("confirmed") &&
                                    status != "pending"
                            )
                            retireSignals(id)
                            exec("DELETE FROM memory_source WHERE item=?", id)
                        } else check(status != "invalid" && status != "pending") { "STALE" }
                        val origin = if (action == "detach" || old == null) "manual" else old[3]
                        val conflict =
                            rows(
                                    """SELECT id,revision,body FROM personal_memory
                               WHERE id<>? AND project=? AND scene=? AND lang=? AND kind=?
                               AND status IN ('active','paused') AND (body=? OR (kind='decision' AND status='active'))
                               ORDER BY (body=?) DESC LIMIT 1""",
                                    id,
                                    project,
                                    scene,
                                    lang,
                                    kind,
                                    body,
                                    body,
                                ) { row ->
                                    List(3) { row.getText(it) }
                                }
                                .singleOrNull()
                        check(conflict?.get(2) != body) { "DUPLICATE_MEMORY" }
                        val replacement = args.optString("replace")
                        if (conflict != null && (status != "paused" || action == "detach")) {
                            check(replacement.isNotBlank()) { "CONFLICT" }
                            check(
                                replacement == conflict[0] &&
                                    args.optLong("replaceRevision", -1) == conflict[1].toLong()
                            ) {
                                "STALE"
                            }
                            exec(
                                "UPDATE personal_memory SET status='paused',revision=revision+1 WHERE id=?",
                                replacement,
                            )
                            event("paused", item = replacement)
                        } else check(replacement.isBlank()) { "STALE" }
                        val next =
                            if (status == "paused" && action != "detach") "paused" else "active"
                        exec(
                            """INSERT INTO personal_memory VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(id)
                    DO UPDATE SET body=excluded.body,project=excluded.project,scene=excluded.scene,lang=excluded.lang,
                    status=excluded.status,revision=excluded.revision,origin=excluded.origin""",
                            id,
                            kind,
                            body,
                            project,
                            scene,
                            lang,
                            next,
                            (expected + 1).toString(),
                            origin,
                        )
                        if (action == "accept") "accepted" else "saved"
                    }
                    else -> error("invalid")
                }
            event(eventName, item = id)
            exec("INSERT INTO personal_operation VALUES(?,?)", op, (expected + 1).toString())
        }
        memories()
    }

// A closed vocabulary prevents a single conversation or a quoted free-form instruction
// from becoming a long-lived rule. Two different meetings must independently support it.
private val decisionPhrases =
    listOf(
        Triple(
            Regex("""^我(?:做决定时|选择方案时|取舍时)(?:总是|一般|通常)?(?:会)?(?:先看|优先考虑|先考虑)(?:交付风险|交付的风险)[。！]?$"""),
            "delivery",
            "取舍时先比较交付风险",
        ),
        Triple(
            Regex(
                """^我(?:做决定时|选择方案时|取舍时)(?:总是|一般|通常)?(?:会)?(?:先看|优先考虑|先考虑)(?:用户影响|对用户的影响)[。！]?$"""
            ),
            "users",
            "取舍时先比较对用户的影响",
        ),
        Triple(
            Regex(
                """^When (?:making a decision|choosing a plan),? I (?:usually |always )?(?:prioritize delivery risk|consider delivery risk first)[.]?$""",
                RegexOption.IGNORE_CASE,
            ),
            "delivery-en",
            "Compare delivery risks first",
        ),
    )

internal fun Library.considerDecision(
    meeting: String,
    consent: Long,
    selected: Long? = null,
): Boolean {
    val matches = mutableListOf<Pair<Triple<Regex, String, String>, Pair<Long, String>>>()
    val valid =
        eligibleTurns(meeting) { n, text ->
            decisionPhrases
                .firstOrNull { it.first.matches(text) }
                ?.let { matches.add(it to (n to text)) }
        }
    if (!valid) return false
    if (matches.map { it.first.second }.distinct().size != 1) return false
    val (concept, row) =
        matches.firstOrNull { selected == null || it.second.first == selected } ?: return false
    val n = row.first.toString()
    val (project, lang, scene) =
        rows(
                """SELECT d.project,m.lang,c.scene FROM meetings m JOIN docs d ON d.id=m.id
        JOIN meeting_context c ON c.meeting=m.id WHERE d.id=? AND d.enabled=1""",
                meeting,
            ) {
                Triple(it.getText(0), it.getText(1), it.getText(2))
            }
            .singleOrNull() ?: return false
    if ((lang == "en") != concept.second.endsWith("-en")) return false
    exec(
        "INSERT OR IGNORE INTO decision_signal VALUES(?,?,?,?)",
        meeting,
        concept.second,
        consent.toString(),
        n,
    )
    if (rows("SELECT changes()") { it.getLong(0) }.single() == 0L) return true
    val evidence =
        rows(
            """SELECT s.doc,d.updated,s.n,a.revision,t.body FROM decision_signal s JOIN docs d ON d.id=s.doc
            JOIN meetings m ON m.id=s.doc JOIN meeting_context c ON c.meeting=m.id
            JOIN turn_attribution a ON a.n=s.n JOIN turns t ON t.n=s.n AND t.meeting=s.doc
            WHERE s.concept=? AND s.consent=? AND d.project=? AND m.lang=? AND c.scene=? AND d.enabled=1
                AND a.identity='SELF' AND a.quality='clear' AND t.role='room'
            ORDER BY s.rowid""",
            concept.second,
            consent.toString(),
            project,
            lang,
            scene,
        ) { r ->
            List(4) { r.getText(it) } to StyleEvidence.signature(r.getText(4))
        }
    val sources = evidence.distinctBy { it.second }.map { it.first }
    if (sources.size < 2) return true
    // Retain only one signal per independent statement so a replay can't resurrect a dismissal.
    val distinctDocs = sources.mapTo(hashSetOf()) { it[0] }
    for ((source, _) in evidence) if (source[0] !in distinctDocs)
        exec("DELETE FROM decision_signal WHERE doc=? AND n=?", source[0], source[2])
    if (meeting !in distinctDocs) return true
    // Match by the actual evidence even after a user edits the wording or narrows the scope.
    // Never change the approved text, scope or state as a side effect of learning.
    val previous =
        rows(
                """SELECT m.id,m.status FROM personal_memory m JOIN memory_source ms ON ms.item=m.id
           JOIN decision_signal ds ON ds.doc=ms.doc AND ds.n=ms.n
           JOIN docs d ON d.id=ds.doc JOIN meetings mt ON mt.id=d.id JOIN meeting_context c ON c.meeting=d.id
           WHERE m.kind='decision' AND m.origin='derived' AND ds.concept=? AND ds.consent=?
           AND d.project=? AND mt.lang=? AND c.scene=? LIMIT 1""",
                concept.second,
                consent.toString(),
                project,
                lang,
                scene,
            ) {
                it.getText(0) to it.getText(1)
            }
            .singleOrNull()
    if (previous?.second == "invalid") return true
    if (
        previous == null &&
            rows(
                    """SELECT 1 FROM personal_memory WHERE kind='decision' AND project=? AND scene=? AND lang=? AND body=?""",
                    project,
                    scene,
                    lang,
                    concept.third,
                ) {
                    true
                }
                .isNotEmpty()
    )
        return true
    val id = previous?.first ?: UUID.randomUUID().toString()
    if (previous == null)
        exec(
            "INSERT INTO personal_memory VALUES(?,'decision',?,?,?,?,'pending',1,'derived')",
            id,
            concept.third,
            project,
            scene,
            lang,
        )
    else exec("UPDATE personal_memory SET revision=revision+1 WHERE id=?", id)
    for (source in sources) exec(
        "INSERT OR IGNORE INTO memory_source VALUES(?,?,?,?,?)",
        id,
        *source.toTypedArray(),
    )
    event(if (previous == null) "candidate" else "supported", meeting, id)
    return true
}
