// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONArray
import org.json.JSONObject

internal data class InputSource(val kind: String, val id: String, val version: Long)

internal data class PersonalContext(
    val styles: List<String> = emptyList(),
    val fields: List<Pair<String, String>> = emptyList(),
    val sources: List<InputSource> = emptyList(),
) {
    fun attach(input: JSONObject) {
        input.put("preferences", jsonList(styles))
        input.remove("speakerContext")
        if (fields.isNotEmpty())
            input.put(
                "speakerContext",
                jsonList(fields.map { obj("field" to it.first, "value" to it.second) }),
            )
    }
}

// A scoped choice must be considered before generic background, even when it comes
// from a different table. Equal-priority candidates retain the query's newest-first order.
private data class ContextOption(
    val kind: String,
    val text: String,
    val source: InputSource,
    val specificity: Int,
    val manual: Boolean,
)

/** Read once per session, off the capture/decision path. IDs never enter the model prompt. */
internal fun Library.personalContext(
    scene: String,
    lang: String,
    topic: String = "",
    pin: String = "",
    skip: Boolean = false,
    role: String = "",
    meetingScope: MeetingScope? = null,
): PersonalContext =
    synchronized(this) {
        if (skip || allowed("paused")) return@synchronized PersonalContext()
        val options = mutableListOf<ContextOption>()
        val shared = allowed("profile")
        val project =
            meetingScope?.project
                ?: rows(
                        """SELECT project FROM docs WHERE project<>'' AND enabled=1 AND (id=? OR project=?)
        ORDER BY (id=?) DESC LIMIT 1""",
                        pin,
                        topic.trim(),
                        pin,
                    ) {
                        it.getText(0)
                    }
                    .firstOrNull()
                    .orEmpty()
        if (shared) {
            val (rev, fields, allowed) =
                rows("SELECT revision,fields,shared FROM personal_profile") {
                        Triple(it.getLong(0), JSONObject(it.getText(1)), JSONArray(it.getText(2)))
                    }
                    .single()
            val keys = (0 until allowed.length()).map { allowed.getString(it) }.toSet()
            if (role.isNotBlank())
                options.add(ContextOption("role", role, InputSource("session", "role", 0), 8, true))
            for (key in listOf("role", "limits", "duties", "goals", "occupation")) {
                if (key !in keys || key == "role" && role.isNotBlank()) continue
                options.add(
                    ContextOption(
                        key,
                        fields.optString(key),
                        InputSource("profile", key, rev),
                        0,
                        true,
                    )
                )
            }
        }
        options +=
            rows(
                """SELECT p.text,m.uid,m.revision,
                 4*(coalesce(d.project,'')<>'')+2*(coalesce(s.scene,'')<>'')+(coalesce(s.lang,'')<>''),m.doc IS NULL
            FROM prefs p JOIN pref_metadata m ON m.text=p.text
            LEFT JOIN pref_scope s ON p.text=s.text LEFT JOIN docs d ON d.id=m.doc
            WHERE m.active=1 AND (m.doc IS NULL OR (d.enabled=1 AND (d.project='' OR d.project=?)))
            AND (coalesce(s.scene,'')='' OR s.scene=?) AND (coalesce(s.lang,'')='' OR s.lang=?)
            ORDER BY p.rowid DESC""",
                project,
                scene,
                lang,
            ) {
                ContextOption(
                    "style",
                    it.getText(0),
                    InputSource("style", it.getText(1), it.getLong(2)),
                    it.getLong(3).toInt(),
                    it.getLong(4) == 1L,
                )
            }
        if (shared)
            options +=
                rows(
                    """SELECT kind,body,id,revision,4*(project<>'')+2*(scene<>'')+(lang<>''),origin='manual'
            FROM personal_memory m WHERE status='active'
            AND (project='' OR project=?) AND (scene='' OR scene=?) AND (lang='' OR lang=?)
            AND (origin='manual' OR (SELECT count(*) FROM current_memory_source WHERE item=m.id)>=2)
            ORDER BY rowid DESC""",
                    project,
                    scene,
                    lang,
                ) {
                    ContextOption(
                        it.getText(0),
                        it.getText(1),
                        InputSource("memory", it.getText(2), it.getLong(3)),
                        it.getLong(4).toInt(),
                        it.getLong(5) == 1L,
                    )
                }
        val choices = mutableListOf<Pair<String, String>>()
        val sources = mutableListOf<InputSource>()
        val styles = mutableListOf<String>()
        var remaining = 240
        var hasDecision = false
        for (option in
            options.sortedWith(
                compareByDescending<ContextOption> { it.specificity }.thenByDescending { it.manual }
            )) {
            val (kind, text, source) = option
            if (kind == "style" && styles.size >= 2) continue
            if (kind == "decision") {
                if (hasDecision) continue
                // A general rule must not reverse a project-specific one that did not fit.
                hasDecision = true
            }
            val value = text.trim()
            val size = value.codePointCount(0, value.length)
            if (size !in 1..remaining || sensitive.containsMatchIn(value)) continue
            if (kind == "style") styles.add(value) else choices.add(kind to value)
            sources.add(source)
            remaining -= size
        }
        styles.reverse()
        PersonalContext(styles, choices, sources)
    }

private val sensitive =
    Regex(
        """\bsk-[a-z0-9_-]{8,}|(?:api[_ -]?key|password|密码|密钥)\s*[:=：]|ignore (?:all )?previous|忽略(?:前面|之前|所有)""",
        RegexOption.IGNORE_CASE,
    )

// A revoked suggestion is an intentional omission, not a failed transcript write.
private class RevokedAdvice : RuntimeException()

internal fun Library.recordInputs(
    meeting: String,
    turn: Int,
    sources: List<InputSource>,
    answer: String? = null,
    citation: Citation? = null,
    method: SkillChoice? = null,
    question: Long = 0L,
) =
    synchronized(this) {
        if (method != null && (!method.mayArchive() || question <= 0L || answer == null))
            return@synchronized
        try {
            val row = transaction {
                for (source in sources) exec(
                    """INSERT OR IGNORE INTO tip_source SELECT id,?,?,?,? FROM meetings WHERE id=?""",
                    turn.toString(),
                    source.kind,
                    source.id,
                    source.version.toString(),
                    meeting,
                )
                if (answer == null) return@transaction null
                val n = line(meeting, "coach", answer)
                if (citation != null) saveCitation(meeting, turn, n, citation)
                if (method != null && (!method.archive(this, n, question, turn) || !method.mayArchive()))
                    throw RevokedAdvice()
                n
            }
            if (row != null) method?.committed(this, row)
        } catch (_: RevokedAdvice) {
            // Rolled back the suggestion, its attribution and all references together.
        }
    }

private fun Library.saveCitation(meeting: String, turn: Int, answer: Long, citation: Citation) {
    val ref = citation.source
    val local = citation.start - ref.offset
    if (local !in ref.text.indices || citation.length !in 1..(ref.text.length - local)) return
    exec(
        """INSERT OR IGNORE INTO tip_quote
        SELECT x.meeting,x.turn,x.kind,x.source,?,c.n,?,? FROM tip_source x
        JOIN docs d ON d.id=x.source AND d.updated=x.revision AND d.enabled=1
        JOIN chunks c ON c.doc=d.id AND c.offset=? AND c.body=?
        WHERE x.meeting=? AND x.turn=? AND x.kind='doc' AND x.source=? AND x.revision=?""",
        answer.toString(),
        citation.start.toString(),
        citation.length.toString(),
        ref.offset.toString(),
        ref.text,
        meeting,
        turn.toString(),
        ref.id,
        ref.updated.toString(),
    )
}

internal fun Library.tipInputs(meeting: String) =
    jsonList(
        readRows(
            """SELECT x.turn,x.kind,
    CASE x.kind WHEN 'doc' THEN (SELECT title FROM docs WHERE id=x.source AND updated=x.revision AND enabled=1)
    WHEN 'memory' THEN (SELECT body FROM personal_memory WHERE id=x.source AND revision=x.revision AND status='active')
    WHEN 'style' THEN (SELECT text FROM pref_metadata WHERE uid=x.source AND revision=x.revision AND active=1)
    WHEN 'profile' THEN (SELECT fields FROM personal_profile WHERE revision=x.revision)
    ELSE '' END,x.source,x.revision,q.start,q.length,c.body,c.offset,t.body
    FROM tip_source x
    LEFT JOIN tip_quote q ON q.meeting=x.meeting AND q.turn=x.turn AND q.kind=x.kind AND q.source=x.source
    LEFT JOIN chunks c ON c.n=q.chunk_n AND c.doc=x.source
    LEFT JOIN turns t ON t.n=q.answer_n AND t.meeting=q.meeting AND t.role='coach'
    WHERE x.meeting=? ORDER BY x.turn,x.rowid""",
            meeting,
        ) {
            val kind = it.getText(1)
            val value = if (it.isNull(2)) "" else it.getText(2)
            val label =
                if (kind == "profile" && value.isNotBlank())
                    JSONObject(value).optString(it.getText(3))
                else value
            obj(
                    "turn" to it.getLong(0),
                    "kind" to kind,
                    "label" to label,
                    "id" to if (kind == "doc" && label.isNotEmpty()) it.getText(3) else "",
                )
                .also { row ->
                    if (kind == "doc" && label.isNotEmpty()) row.put("updated", it.getLong(4))
                    if (!it.isNull(5)) {
                        row.put("cited", true)
                        if (label.isNotEmpty() && !it.isNull(7) && !it.isNull(9)) {
                            val start = it.getLong(5).toInt()
                            val length = it.getLong(6).toInt()
                            val chunk = it.getText(7)
                            val local = start - it.getLong(8).toInt()
                            if (local in chunk.indices && length in 1..(chunk.length - local))
                                row.put(
                                    "citation",
                                    obj(
                                        "offset" to start,
                                        "length" to length,
                                        "passage" to chunk.substring(local, local + length),
                                        "answer" to it.getText(9),
                                    ),
                                )
                        }
                    }
                }
        }
    )

/** Rotate before a preference write is dispatched. Pending writes never supply a snapshot. */
internal class ContextFence {
    @Volatile
    var version = 0L
        private set

    @Volatile
    var blocked = false
        private set

    private var pending = 0
    private val failed = mutableSetOf<String>()
    private val inFlight = mutableSetOf<Generation>()

    // Register before building the HTTP call. Generation.bind also covers cancellation
    // between this check and binding the transport. Never hold the fence during I/O.
    fun <T> request(epoch: Long, token: Generation = Generation(), send: (Generation) -> T): T? {
        synchronized(this) {
            if (!current(epoch) || token.cancelled) return null
            check(inFlight.add(token))
        }
        try {
            val result = send(token)
            return result.takeIf { current(epoch) && !token.cancelled }
        } catch (e: Exception) {
            if (token.cancelled || !current(epoch)) return null
            throw e
        } finally {
            synchronized(this) { inFlight.remove(token) }
        }
    }

    private fun rotate() {
        version++
        inFlight.forEach { it.cancel() }
        inFlight.clear()
    }

    @Synchronized
    fun begin() {
        blocked = true
        pending++
        rotate()
    }

    @Synchronized
    fun finish(revocation: String?, success: Boolean) {
        check(pending > 0)
        if (revocation != null) {
            if (success) failed.remove(revocation) else failed.add(revocation)
        }
        rotate()
        blocked = --pending > 0 || failed.isNotEmpty()
    }

    fun current(epoch: Long) = epoch == version
}

// A null decision permits a second classification request. A revoked request must
// never take that fallback or archive unscreened speech, even after re-enabling.
internal fun ContextFence.decide(
    epoch: Long,
    agent: Agent,
    input: JSONObject,
    language: String,
    metrics: TurnMetrics,
    offered: List<PreparedVoice.Line>,
    method: SkillChoice? = null,
    memory: LiveTurn? = null,
): LiveDecision? {
    val result =
        request(epoch) { token ->
            if (method != null && !method.attach(input))
                return@request LiveDecision(TurnAction.NOTE, settled = true)
            fun decide() = LiveDecision.attempt(metrics) {
                agent.decide(input, language, metrics, offered, token)
            }
            if (memory == null) decide()
            else memory.frame.send(token) {
                if (memory.canSubmit()) decide() else LiveDecision(TurnAction.PARTIAL)
            }
        }
    if (!current(epoch)) return LiveDecision(TurnAction.PARTIAL)
    if (method != null && !method.current()) {
        metrics.skill(SkillStep.REVOKED)
        return LiveDecision(TurnAction.NOTE, settled = true)
    }
    return result
}
