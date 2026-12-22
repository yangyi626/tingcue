// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** One private Android app profile. The bridge never supplies a principal, role or grant. */
internal class ProjectMemory(private val db: Library) {
    private val gate
        get() = db.epochs

    val generation = AtomicLong()
    @Volatile
    var enabled = false
        private set

    private var selected: String? = null
    private var store: SqlMemoryStore? = null
    private val issued = mutableMapOf<MemoryVersion, String>()
    private val seen = mutableSetOf<Pair<MemoryVersion, Int>>()

    private fun id() = UUID.randomUUID().toString()

    fun install() =
        with(db) {
            exec(
                """CREATE TABLE mc_profile(singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            principal TEXT NOT NULL,enabled INTEGER NOT NULL,selected TEXT REFERENCES mc_project(id),
            managed INTEGER NOT NULL)"""
            )
            exec("INSERT INTO mc_profile VALUES(1,?,0,NULL,0)", id())
            exec(
                """CREATE TABLE mc_session(meeting TEXT PRIMARY KEY REFERENCES meetings(id) ON DELETE CASCADE,
            project TEXT NOT NULL REFERENCES mc_project(id))"""
            )
            exec(
                """CREATE TABLE mc_layout(doc TEXT PRIMARY KEY REFERENCES docs(id) ON DELETE CASCADE,
            sizes TEXT NOT NULL)"""
            )
            exec(
                """CREATE TABLE mc_grant(doc TEXT PRIMARY KEY REFERENCES docs(id) ON DELETE CASCADE,
            project TEXT NOT NULL REFERENCES mc_project(id),version INTEGER NOT NULL)"""
            )
            exec(
                """CREATE TRIGGER mc_expire_grant AFTER UPDATE OF version,blocked ON mc_source
            WHEN new.version<>old.version OR new.blocked<>0 BEGIN DELETE FROM mc_grant WHERE doc=old.doc; END"""
            )
            exec(
                """CREATE TRIGGER mc_remove_grant AFTER DELETE ON mc_source BEGIN
            DELETE FROM mc_grant WHERE doc=old.doc; END"""
            )
            installNativeStudyCleanup()
            createMemoryAudio()
        }

    fun changed() {
        issued.clear()
        seen.clear()
        generation.incrementAndGet()
    }

    fun start() =
        synchronized(db) {
            check(gate.refresh()) { "DATABASE" }
            configure()
            cleanup()
        }

    fun cleanup() =
        synchronized(db) {
            // No persistent search projection. LiveMemory invalidates on publication, and can
            // rebuild from authorized rows only. Never acknowledge a newer dirty generation.
            if (
                db.rows(
                        """SELECT 1 FROM mc_profile WHERE managed=1 AND
                (EXISTS(SELECT 1 FROM mc_cleanup) OR EXISTS(SELECT 1 FROM mc_dirty))"""
                    ) {
                        true
                    }
                    .isNotEmpty()
            )
                try {
                    gate.cleanMemory { p, e -> gate.currentEpoch(p) == e }
                } catch (_: android.database.SQLException) {
                    // The source transaction is already durable. Tombstones deny all access.
                    // Retry the outstanding SQLite jobs at the next write or startup.
                }
            Unit
        }

    private fun configure() =
        with(db) {
            val config =
                rows("SELECT principal,enabled,selected,managed FROM mc_profile") {
                        listOf(
                            it.getText(0),
                            it.getLong(1).toString(),
                            if (it.isNull(2)) "" else it.getText(2),
                            it.getLong(3).toString(),
                        )
                    }
                    .single()
            enabled = config[1] == "1"
            selected = config[2].takeIf { enabled && it.isNotBlank() }
            store =
                selected?.let {
                    SqlMemoryStore(
                        gate,
                        MemoryAuthority(
                            config[0],
                            ::allows,
                            { p -> if (p == selected) scope(MemoryUse.HISTORY) else null },
                            ::grounded,
                            ::correction,
                        ),
                    )
                }
            if (config[3] == "1") live.configure(store, scope(MemoryUse.LIVE), Long.MAX_VALUE)
            changed()
        }

    private fun scope(use: MemoryUse): ProjectScope? {
        val p = selected ?: return null
        val label = db.rows("SELECT label FROM mc_project WHERE id=?", p) { it.getText(0) }.single()
        return ProjectScope(p, label, MemoryScene.DISCUSSION, MemoryLanguage.ZH, "owner", use)
    }

    private fun allows(s: ProjectScope, ref: EvidenceRef, now: Long): Boolean =
        enabled &&
            s.projectId == selected &&
            s.role == "owner" &&
            now > 0 &&
            s.use in setOf(MemoryUse.EXTRACT, MemoryUse.HISTORY, MemoryUse.LIVE) &&
            db.rows(
                    """SELECT 1 FROM mc_grant g JOIN mc_profile p ON p.selected=g.project
                JOIN mc_source s ON s.doc=g.doc AND s.project=g.project AND s.version=g.version
                WHERE p.enabled=1 AND g.project=? AND g.doc=? AND g.version=? AND s.root=? AND s.blocked=0""",
                    s.projectId,
                    ref.docId,
                    ref.sourceVersion.toString(),
                    ref.rootId,
                ) {
                    true
                }
                .isNotEmpty()

    // Exact UTF-16 lengths, including blank pages, are captured before chunking.
    fun layout(doc: String, pages: List<String>) =
        db.exec(
            "INSERT OR REPLACE INTO mc_layout VALUES(?,?)",
            doc,
            pages.joinToString(",") { it.length.toString() },
        )

    private fun pages(doc: String): List<String> {
        val (body, sizes, kind) =
            db.rows(
                    """SELECT d.body,l.sizes,d.kind FROM docs d
            LEFT JOIN mc_layout l ON d.id=l.doc WHERE d.id=? AND d.enabled=1""",
                    doc,
                ) {
                    Triple(it.getText(0), if (it.isNull(1)) null else it.getText(1), it.getText(2))
                }
                .single()
        if (sizes == null) {
            check(
                kind in setOf("note", "meeting") ||
                    db.rows("SELECT max(page) FROM chunks WHERE doc=?", doc) { it.getLong(0) }
                        .single() == 1L
            ) {
                "STALE"
            }
            return listOf(body)
        }
        var pos = 0
        return sizes
            .split(',')
            .map {
                val end = pos + it.toInt()
                body.substring(pos, end).also { pos = end + 2 }
            }
            .also { check(it.joinToString("\n\n") == body) }
    }

    fun capture(meeting: String, pin: String): String? {
        val p = selected ?: return null
        if (
            pin.isNotBlank() &&
                db.rows(
                        """SELECT 1 FROM mc_source s JOIN docs d ON d.id=s.doc
            WHERE s.project=? AND s.doc=? AND s.version=d.updated AND s.blocked=0 AND d.enabled=1""",
                        p,
                        pin,
                    ) {
                        true
                    }
                    .isEmpty()
        )
            return null
        db.exec("INSERT INTO mc_session VALUES(?,?)", meeting, p)
        return p
    }

    fun captured(meeting: String) =
        db.rows("SELECT project FROM mc_session WHERE meeting=?", meeting) { it.getText(0) }
            .singleOrNull()

    private fun bind(p: String, doc: String, pages: List<String>, meeting: String?) {
        val event =
            meeting?.let {
                db.rows(
                        """SELECT m.started,c.zone FROM meetings m JOIN meeting_context c ON m.id=c.meeting
                WHERE m.id=? AND m.started>0 AND c.zone<>''""",
                        it,
                    ) { r ->
                        r.getLong(0) to r.getText(1)
                    }
                    .singleOrNull()
            }
        db.bindMemorySource(
            doc,
            p,
            pages,
            meeting?.let { "meeting:$it" },
            event?.first,
            if (event == null) TimePrecision.UNKNOWN else TimePrecision.MILLISECOND,
            event?.second,
        )
    }

    fun archive(meeting: String, doc: String, pages: List<String>) {
        val p = captured(meeting) ?: return
        if (enabled) bind(p, doc, pages, meeting)
    }

    private fun grounded(f: FactRevision, quotes: List<String>): Boolean {
        val ref = f.evidence.singleOrNull() ?: return false
        val s = scope(MemoryUse.EXTRACT) ?: return false
        if (
            s.displayName != f.subject &&
                db.rows(
                        "SELECT 1 FROM mc_alias WHERE project=? AND alias=?",
                        f.projectId,
                        f.subject,
                    ) {
                        true
                    }
                    .isEmpty()
        )
            return false
        val page = pages(ref.docId).getOrNull((ref.text ?: return false).page - 1) ?: return false
        val draft =
            GroundedFactExtractor { _, _ -> page }
                .drafts(s.copy(displayName = f.subject), ref, quotes.single())
                .singleOrNull() ?: return false
        return draft.copy(
            factId = f.factId,
            revision = f.revision,
            status = f.status,
            predecessor = f.predecessor,
        ) == f
    }

    private fun correction(f: FactRevision, quotes: List<String>) =
        quotes
            .single()
            .trim()
            .removePrefix(f.subject + "项目")
            .matches(Regex("(上线日期?|试点预算|预算|金额|负责人|审批状态)(改到|改为|更正为).+"))

    private fun meetingFor(doc: String) =
        db.rows(
                """SELECT m.id FROM meetings m LEFT JOIN recording_notes n ON n.meeting=m.id
            WHERE m.id=?1 OR n.doc=?1 LIMIT 1""",
                doc,
            ) {
                it.getText(0)
            }
            .singleOrNull()

    private fun extract(p: String, doc: String, version: Long) {
        val s = checkNotNull(scope(MemoryUse.EXTRACT))
        check(s.displayName.isNotBlank()) { "DENIED" }
        val access = checkNotNull(store)
        val pages = pages(doc)
        gate.write {
            bind(p, doc, pages, meetingFor(doc))
            check(
                db.rows("SELECT 1 FROM mc_source WHERE doc=? AND blocked=0", doc) { true }
                    .isNotEmpty()
            ) {
                "DENIED"
            }
            db.exec("INSERT OR REPLACE INTO mc_grant VALUES(?,?,?)", doc, p, version.toString())
            db.exec("UPDATE mc_project SET epoch=epoch+1 WHERE id=?", p)
        }
        val epoch = gate.currentEpoch(p)
        pages.forEachIndexed { index, page ->
            if (page.isBlank()) return@forEachIndexed
            val extractor = GroundedFactExtractor { scope, e ->
                page.takeIf {
                    access.check(scope, e, epoch, System.currentTimeMillis()) ==
                        MemoryDecision.Allow
                }
            }
            for (match in sentence.findAll(page)) {
                val literal = match.value
                if (literal.isBlank() || literal.length > 12000) continue
                val ref =
                    db.memoryEvidence(
                        p,
                        doc,
                        TextRange(index + 1, match.range.first, literal.length),
                    ) ?: continue
                for (draft in extractor.drafts(s, ref, literal)) {
                    if (draft.tentative) continue
                    val key =
                        learningKey(
                            p,
                            doc,
                            version.toString(),
                            index.toString(),
                            match.range.first.toString(),
                            literal,
                        )
                    if (db.factRow(key) != null) continue
                    val result =
                        access.propose(
                            s,
                            draft.copy(factId = key),
                            learningKey("extract", key),
                            epoch,
                        )
                    if (
                        result is DraftResult.Failed &&
                            result.error !in
                                setOf(
                                    MemoryError.UNCERTAIN,
                                    MemoryError.CONFLICT,
                                    MemoryError.REVOKED,
                                )
                    )
                        error(result.error.name)
                }
            }
        }
    }

    private val sentence = Regex("""[^。！？!?]+[。！？!?]?""")

    fun command(method: String, args: JSONObject): Any =
        synchronized(db) {
            if (method == "memory.enable") {
                val on = args.opt("enabled") as? Boolean ?: error("invalid")
                gate.write {
                    db.exec(
                        "UPDATE mc_profile SET enabled=?,managed=1,selected=coalesce(selected,?)",
                        if (on) "1" else "0",
                        db.ungroupedMemoryProject(),
                    )
                    db.exec("UPDATE mc_project SET epoch=epoch+1")
                }
            } else {
                val p = selected ?: error("DENIED")
                if (method !in setOf("memory.create", "memory.select"))
                    check(args.opt("projectId") == p) { "STALE" }
                when (method) {
                    "memory.select" -> gate.write { select(args.getString("projectId")) }
                    "memory.create" ->
                        gate.write {
                            val project = db.newMemoryProject((args.opt("name") as String).trim())
                            select(project)
                        }
                    "memory.rename" ->
                        gate.write {
                            db.renameMemoryProject(p, (args.opt("name") as String).trim())
                        }
                    "memory.review" -> return@synchronized review(args).json()
                    "memory.extract",
                    "memory.revoke",
                    "memory.move" -> {
                        val doc = args.getString("docId")
                        val version = args.getLong("version")
                        check(
                            db.rows(
                                    "SELECT 1 FROM docs WHERE id=? AND updated=? AND enabled=1",
                                    doc,
                                    version.toString(),
                                ) {
                                    true
                                }
                                .isNotEmpty()
                        ) {
                            "STALE"
                        }
                        val source =
                            db.rows("SELECT project,blocked FROM mc_source WHERE doc=?", doc) {
                                    (if (it.isNull(0)) null else it.getText(0)) to it.getLong(1)
                                }
                                .singleOrNull()
                        check(source?.second == null || source.second == 0L) { "DENIED" }
                        if (method == "memory.extract") {
                            check(source?.first == null || source.first == p) { "DENIED" }
                            extract(p, doc, version)
                        } else
                            gate.write {
                                check(source?.first == p) { "STALE" }
                                if (method == "memory.revoke") db.blockMemorySource(p, doc, true)
                                else {
                                    val target = args.getString("targetProjectId")
                                    require(target != p)
                                    // Detaching retires grants, proofs and queued output in the old
                                    // project.
                                    // The destination still requires a fresh grant for this exact
                                    // source.
                                    bind(target, doc, pages(doc), meetingFor(doc))
                                }
                            }
                    }
                    else -> error("invalid")
                }
            }
            configure()
            cleanup()
            true
        }

    private fun select(p: String) {
        check(db.rows("SELECT 1 FROM mc_project WHERE id=?", p) { true }.isNotEmpty())
        db.exec(
            "UPDATE mc_project SET epoch=epoch+1 WHERE id=? OR id=(SELECT selected FROM mc_profile)",
            p,
        )
        db.exec("UPDATE mc_profile SET selected=?", p)
    }

    fun board(): JSONObject =
        synchronized(db) {
            val s = scope(MemoryUse.HISTORY) ?: return obj("enabled" to false)
            val p = s.projectId
            val epoch = gate.currentEpoch(p)
            check(epoch > 0 && epoch == db.memoryEpoch(p)) { "STALE" }
            val projects =
                db.rows("SELECT id,label FROM mc_project ORDER BY rowid") {
                    obj("id" to it.getText(0), "name" to it.getText(1))
                }
            val sources =
                db.rows(
                    """SELECT d.id,d.title,d.updated,g.doc,s.project FROM docs d
            LEFT JOIN mc_source s ON s.doc=d.id
            LEFT JOIN mc_grant g ON g.doc=d.id AND g.project=?1 AND g.version=d.updated
            WHERE d.enabled=1 AND coalesce(s.blocked,0)=0 AND (s.project IS NULL OR s.project=?1)
            ORDER BY d.updated DESC""",
                    p,
                ) {
                    obj(
                        "docId" to it.getText(0),
                        "title" to it.getText(1),
                        "version" to it.getLong(2),
                        "bound" to !it.isNull(3),
                        "assigned" to !it.isNull(4),
                    )
                }
            val heads =
                db.rows(
                    "SELECT id,revision FROM mc_fact WHERE project=? AND head=1 ORDER BY rowid DESC",
                    p,
                ) {
                    MemoryVersion(it.getText(0), it.getLong(1))
                }
            val now = System.currentTimeMillis()
            val reviews =
                heads.mapNotNull { v ->
                    val sides = store!!.reviewSides(s, v, epoch, now)
                    val f = sides.firstOrNull() ?: return@mapNotNull null
                    val prior =
                        sides.getOrNull(1)?.takeIf {
                            f.status in setOf(FactStatus.CONFLICT, FactStatus.DRAFT)
                        }
                    val standalone = f.predecessor == null && db.overlap(f).isEmpty()
                    val alias =
                        prior != null &&
                            prior.projectId == f.projectId &&
                            prior.kind == f.kind &&
                            prior.predicate == f.predicate &&
                            db.holdKey(prior) == db.holdKey(f)
                    val request = issued.getOrPut(v) { id() }
                    obj(
                        "card" to f.reviewCard(),
                        "counterpart" to prior?.reviewCard(),
                        "standalone" to standalone,
                        "verifiedAlias" to alias,
                        "requestId" to request,
                    )
                }
            obj(
                "enabled" to true,
                "projectId" to p,
                "projects" to jsonList(projects),
                "sources" to jsonList(sources),
                "reviews" to jsonList(reviews),
            )
        }

    private fun review(args: JSONObject): ReviewResult {
        val r = MemoryReview.parse(args) ?: return ReviewResult.Failed(MemoryError.INVALID)
        val v = MemoryVersion(r.factId, r.expectedRevision)
        val access = checkNotNull(store)
        val principal = db.rows("SELECT principal FROM mc_profile") { it.getText(0) }.single()
        if (db.receipt(principal, r.requestId) != null) return access.apply(r)
        if (issued[v] != r.requestId) return ReviewResult.Failed(MemoryError.STALE)
        val sides =
            access.reviewSides(
                scope(MemoryUse.HISTORY)!!,
                v,
                gate.currentEpoch(r.projectId),
                System.currentTimeMillis(),
            )
        if (sides.isEmpty()) return ReviewResult.Failed(MemoryError.DENIED)
        if (
            sides.size > 1 &&
                r.action in setOf(ReviewAction.CONFIRM, ReviewAction.REJECT) &&
                sides.any { f -> f.evidence.indices.any { (f.version to it) !in seen } }
        )
            return ReviewResult.Failed(MemoryError.DENIED)
        return access.apply(r).also { issued.remove(v) }
    }

    data class Citation(
        val version: MemoryVersion,
        val index: Int,
        val generation: Long,
        val quote: String,
        val ref: EvidenceRef,
        val audio: AudioRange?,
    )

    fun citation(args: JSONObject): Citation? =
        synchronized(db) {
            val s = scope(MemoryUse.HISTORY) ?: return null
            if (args.opt("projectId") != s.projectId) return null
            val version = MemoryVersion(args.getString("factId"), args.getLong("revision"))
            val epoch = gate.currentEpoch(s.projectId)
            val f = store?.resolve(s, version, epoch, System.currentTimeMillis()) ?: return null
            val index = args.getInt("index")
            val ref = f.evidence.getOrNull(index) ?: return null
            val q =
                db.memoryQuote(s.projectId, ref.docId, ref.text ?: return null, true)
                    ?.takeIf { it.first == ref }
                    ?.second ?: return null
            val gen = generation.get()
            val head = db.factRow(version.id)?.fact
            val audio =
                if (
                    head?.version != version ||
                        f.status !in setOf(FactStatus.ACTIVE, FactStatus.DRAFT, FactStatus.CONFLICT)
                )
                    null
                else
                    runCatching {
                            db.locateQuote(ref, q) {
                                generation.get() != gen || gate.currentEpoch(s.projectId) != epoch
                            }
                        }
                        .getOrNull()
            Citation(version, index, gen, q, ref, audio)
        }

    fun shown(c: Citation) =
        synchronized(db) {
            if (generation.get() != c.generation) false
            else {
                seen.add(c.version to c.index)
                true
            }
        }

    fun erase() =
        synchronized(db) {
            gate.write {
                db.exec("UPDATE mc_profile SET enabled=0,principal=?,selected=NULL", id())
                db.exec("DELETE FROM mc_grant")
                db.exec("DELETE FROM mc_audio")
                db.exec("DELETE FROM mc_session")
                db.exec("DELETE FROM mc_study_capture")
                db.exec("DELETE FROM mc_source")
                db.exec("DELETE FROM mc_fact")
                db.exec("DELETE FROM mc_receipt")
                db.exec("DELETE FROM mc_cleanup")
                db.exec("DELETE FROM mc_forgotten")
                db.exec("DELETE FROM mc_hold")
                db.exec("DELETE FROM mc_alias")
                db.exec("DELETE FROM mc_block")
                db.exec("DELETE FROM mc_root")
                db.exec("DELETE FROM mc_dirty")
                db.exec("DELETE FROM mc_project WHERE ungrouped=0")
            }
            configure()
        }
}
