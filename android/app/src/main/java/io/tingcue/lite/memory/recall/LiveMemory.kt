// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.concurrent.atomic.AtomicBoolean

/**
 * A frame is replaced before *every* managed write, including rollbacks. A monotonically
 * increasing DB epoch alone cannot distinguish rolled-back writes or a switch back to the same
 * account. A null scope in managed mode is a denial, never a request for legacy search.
 */
internal class LiveMemory(private val db: Library) {
    internal class Frame(
        val managed: Boolean,
        val store: SqlMemoryStore?,
        val scope: ProjectScope?,
        val expiry: Long,
    ) {
        private val requests = ContextFence()
        private val alive = AtomicBoolean(true)
        fun bind(index: RecallIndex) = index.within(alive)
        fun owns(index: RecallIndex) = index.belongsTo(alive)
        val window = RecallWindow()

        fun current() = alive.get()
        fun revoke() {
            alive.set(false)
            requests.begin()
            window.stop()
        }

        fun <T> send(token: Generation, block: () -> T) = requests.request(0, token) { block() }
    }

    @Volatile var frame = Frame(false, null, null, 0L)
        private set
    val managed get() = frame.managed

    // Callback may enqueue UI cleanup but must never block on UI or re-enter the database.
    @Volatile var onChange: () -> Unit = {}

    fun configure(store: SqlMemoryStore?, scope: ProjectScope?, expiresAtMs: Long) =
        synchronized(db) {
            require(scope == null || scope.use == MemoryUse.LIVE)
            replace(Frame(true, store, scope, expiresAtMs))
        }

    private fun replace(next: Frame) {
        frame.revoke()
        frame = next
        onChange()
    }

    fun pause() {
        val previous = frame
        if (previous.managed) replace(Frame(true, previous.store, previous.scope, previous.expiry))
    }

    fun invalidate(projectId: String) {
        if (frame.scope?.projectId == projectId) pause()
    }

    // Worker only. No unresolved or retired history is omitted from the overlap checks.
    private fun read(f: Frame, scope: ProjectScope): RecallIndex? {
        val store = f.store ?: return null
        val now = System.currentTimeMillis()
        val project = scope.projectId
        val epoch = store.currentEpoch(project)
        if (epoch < 1 || now >= f.expiry || !f.current()) return null
        val facts =
            db.rows("SELECT id,revision FROM mc_fact WHERE project=? ORDER BY rowid DESC", project) {
                MemoryVersion(it.getText(0), it.getLong(1))
            }.map { requireNotNull(db.factRow(it.id, it.revision)).fact }

        fun sentence(ref: EvidenceRef): String? {
            if (store.check(scope, ref, epoch, now) != MemoryDecision.Allow) return null
            return db.memoryQuote(project, ref.docId, ref.text ?: return null, false)
                ?.takeIf { it.first == ref }?.second
        }

        val candidates = facts.filter { it.status == FactStatus.ACTIVE }
            .filter { store.resolve(scope, it.version, epoch, now) == it }
            .flatMap { fact ->
                fact.evidence.mapNotNull { ref ->
                    sentence(ref)?.let { MemoryExcerpt(fact.version, ref, it) }
                }
            }.sortedByDescending { it.source.eventTimeMs }
        return f.bind(RecallIndex.prepare(scope, epoch, now, f.expiry, facts, candidates, store, ::sentence))
    }

    fun prepare(
        f: Frame,
        pin: String,
        scene: String? = null,
        language: String? = null,
        role: String = "",
    ): RecallIndex? {
        val scope = f.scope ?: return null
        if (!f.current() || f !== frame || (scope.pinnedDocId != null && scope.pinnedDocId != pin) ||
            (role.isNotBlank() && role != scope.role)) return null
        val selected = scope.copy(
            pinnedDocId = pin.ifBlank { null },
            language = when (language) {
                null -> scope.language
                "zh" -> MemoryLanguage.ZH
                "en" -> MemoryLanguage.EN
                else -> return null
            },
            scene = when (scene) {
                null -> scope.scene
                "discussion" -> MemoryScene.DISCUSSION
                "briefing" -> MemoryScene.BRIEFING
                "speech" -> MemoryScene.SPEECH
                else -> return null
            },
        )
        return runCatching {
            db.transaction { read(f, selected) }
        }.getOrNull()?.takeIf { f.current() && it.valid(System.currentTimeMillis()) }
    }

    // A meeting owns a fresh ticket even when its predecessor had the same scene and epoch.
    fun publish(f: Frame, index: RecallIndex): Boolean {
        if (!f.current() || f !== frame || !f.owns(index)) return false
        val scope = index.snapshot.scope
        val ticket = f.window.reset(scope, index.snapshot.epoch)
        return f.current() && f.window.publish(ticket, index, System.currentTimeMillis())
    }

    fun quotes(pin: String, lang: String): List<PreparedVoice.Quote> {
        if (pin.isBlank()) return emptyList()
        val f = frame
        val index = prepare(f, pin, language = lang) ?: return emptyList()
        return index.sources(index.pinned(System.currentTimeMillis()))
            .flatMap { PreparedVoice.quotes(it, lang) }
            .map { quote ->
                // A fresh confirmation is required even if another revision has identical text.
                quote.copy(
                    ticket = learningKey("${index.snapshot.scope.projectId}:${index.snapshot.epoch}:${quote.ticket}"),
                    allowed = { index.valid(System.currentTimeMillis()) },
                )
            }
            .takeIf { f.current() && index.valid(System.currentTimeMillis()) }.orEmpty()
    }

    fun search(question: String, pin: String): List<Source> {
        val f = frame
        val index = prepare(f, pin) ?: return emptyList()
        return index.lookup(question).takeIf { f.current() }.orEmpty()
    }

    fun recent(): List<Source> {
        val f = frame
        val index = prepare(f, "") ?: return emptyList()
        return index.sources(index.recent(System.currentTimeMillis())).takeIf { f.current() }.orEmpty()
    }
}

internal fun RecallIndex.sources(items: List<MemoryExcerpt>): List<Source> =
    items.mapNotNull { item ->
        val ref = item.source
        val span = ref.text ?: return@mapNotNull null
        if (!quote(item, System.currentTimeMillis())) return@mapNotNull null
        val label = snapshot.scope.displayName
        Source(ref.docId, label, item.sentence, span.page, span.offset, label, ref.sourceVersion)
    }

internal fun RecallIndex.lookup(text: String): List<Source> {
    if (RecallIndex.suppressPrior(text)) return emptyList()
    val now = System.currentTimeMillis()
    val hits = select(snapshot, text, snapshot.epoch, now)
    return sources(hits)
}

/** Capture on the control thread once, including for speculative and retried responses. */
internal class LiveTurn(
    val frame: LiveMemory.Frame,
    private val end: Long,
    prepared: RecallIndex? = null,
) {
    private val index = prepared?.takeIf { frame.owns(it) && it.valid(System.currentTimeMillis()) }
    private val ticket = frame.window.begin(end, System.currentTimeMillis())
    val managed get() = frame.managed
    fun current() = frame.current() && ticket?.current(System.currentTimeMillis()) != false &&
        index?.valid(System.currentTimeMillis()) != false

    fun clarification(
        question: String,
        lang: String,
        citation: Citation? = null,
        references: List<Source> = emptyList(),
        answer: String = "",
    ): String? {
        if (!managed || frame.scope == null || !current() || RecallIndex.suppressPrior(question) ||
            !RecallTerms.factQuery(question)) return null
        // Only use the exact references sent for this turn. Never re-query SQLite on delivery.
        val source = citation?.source
        // A valid tag alone cannot prove a paraphrased name or a changed decision.
        // Keep full reviewed statements, including qualifiers and negations.
        fun statement(line: String) = line.trim().trimEnd('。', '.', '！', '!')
        if (source != null && source in references && ticket != null &&
            statement(answer) == statement(source.text) &&
            ticket.index.snapshot.evidence.any { item ->
                val ref = item.source
                ref.docId == source.id && ref.sourceVersion == source.updated &&
                    ref.text?.page == source.page && ref.text.offset == source.offset &&
                    item.sentence == source.text
            }) return null
        return if (lang == "en") "I'll check the project records before confirming."
        else "我先核对项目记录，再确认。"
    }
    fun canSubmit(): Boolean {
        if (!current()) return false
        if (!managed) return true
        val now = android.os.SystemClock.elapsedRealtime()
        return ticket?.canSubmit(System.currentTimeMillis(), now) ?: (now - end in 0L..2000L)
    }

    fun claim() = canSubmit() &&
        ticket?.claimPlayback(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()) != false

    fun search(text: String) =
        ticket?.index?.lookup(text)?.takeIf { canSubmit() }.orEmpty()
}
