// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** One reviewed draft, held only in this process. Never accept audio or answer text from JS. */
internal class PreparedVoice {
    data class Line(
        val question: String,
        val answer: String,
        val quote: String,
        val source: Source,
        val language: String = "",
        val scene: String = "",
    ) {
        // Each render owns fresh line instances. Withdrawal must reach a worker that
        // already got a Clip, without a lookup or holding the cache lock during I/O.
        @Volatile private var revoked = false
        private var render: Line? = null
        private var turn: TurnMetrics? = null

        val withdrawn: Boolean
            get() = revoked || render?.revoked == true

        fun withdraw() {
            revoked = true
        }

        // Only the offer retains the turn. The shared render retains neither
        // callers nor their metrics. Ordinary data-class copies carry no grant.
        fun forTurn(metrics: TurnMetrics) =
            copy().also {
                it.render = this
                it.turn = metrics
            }

        fun validFor(metrics: TurnMetrics?) = !withdrawn && (turn == null || turn === metrics)

        fun uses(original: Line) = (render ?: this) === original

        fun quoted() = obj("question" to question, "answer" to answer, "quote" to quote)
    }

    data class Clip(val line: Line, val bytes: ByteArray)

    // A one-meeting consent refers to one exact sentence, source revision and language.
    // The caller cannot substitute arbitrary text in a bridge payload.
    data class Quote(val ticket: String, val line: Line, val allowed: () -> Boolean = { true })

    private var epoch = 0L
    private var current: () -> Boolean = { true }
    private var draftId = ""
    private var usedPreferences = false
    private var lines = emptyList<Line>()
    private var clips = emptyList<Clip>()
    private var pending: Generation? = null

    // Each approved quote owns its cancellation token. Preserve consent
    // order for model codes, even if the second response arrives first.
    private class Render(val line: Line) {
        val token = Generation()
        val done = CountDownLatch(1)

        fun cancel() {
            token.cancel()
            done.countDown()
        }

        var started = false
        var finished = false
        var clip: Clip? = null
    }

    private var rendering = emptyList<Render>()

    @Synchronized
    fun clear(): Long {
        epoch++
        draftId = ""
        usedPreferences = false
        current = { true }
        lines.forEach { it.withdraw() }
        lines = emptyList()
        clips = emptyList()
        rendering.forEach { it.cancel() }
        rendering = emptyList()
        pending?.cancel()
        pending = null
        return epoch
    }

    @Synchronized
    fun register(
        ticket: Long,
        draft: JSONObject,
        sources: List<Source>,
        personalized: Boolean = false,
        language: String = "",
        scene: String = "",
        allowed: () -> Boolean = { true },
    ): JSONObject {
        check(epoch == ticket && draftId.isEmpty() && allowed()) { "stale" }
        current = allowed
        val questions = draft.getJSONArray("questions")
        require(questions.length() == 2) { "provider" }
        lines =
            (0 until questions.length()).map { i ->
                val item = questions.getJSONObject(i)
                val source = sources.getOrNull(item.getInt("source") - 1) ?: error("provider")
                val q = item.getString("text").trim()
                val quote = item.getString("quote").trim()
                val answer = item.getString("answer").trim()
                require(
                    q.isNotEmpty() &&
                        quote.isNotEmpty() &&
                        quote in source.text &&
                        preservesPremise(q, answer, quote) &&
                        answer.length in 2..160 &&
                        '\n' !in answer &&
                        !answer.startsWith("[") &&
                        listOf(q, quote, answer).none { BudgetCheck.unknown in it }
                ) {
                    "provider"
                }
                Line(q, answer, quote, source, language, scene)
            }
        usedPreferences = personalized
        draftId = UUID.randomUUID().toString()
        return draft.put("draftId", draftId)
    }

    // Do not hold the monitor over network calls. Start, deletion and cancellation
    // must invalidate the draft without waiting for a slow synthesis.
    fun confirm(id: String, render: (String, Generation) -> ByteArray) {
        val token = Generation()
        val items =
            synchronized(this) {
                check(current() && id.isNotEmpty() && id == draftId && pending == null && clips.isEmpty()) {
                    "stale"
                }
                pending = token
                lines
            }
        try {
            val rendered = mutableMapOf<String, ByteArray>()
            val ready =
                items.map { line ->
                    check(synchronized(this) { token === pending && current() } && !token.cancelled) { "stale" }
                    val pcm =
                        rendered.getOrPut(line.answer) {
                            render(line.answer, token).also(::validate)
                        }
                    Clip(line, pcm)
                }
            synchronized(this) {
                check(current() && token === pending && !token.cancelled && id == draftId) { "stale" }
                clips = ready
            }
        } finally {
            synchronized(this) { if (token === pending) pending = null }
        }
    }

    @Synchronized
    fun reserveQuote(): Long? =
        if (draftId.isEmpty() && pending == null && clips.isEmpty() && rendering.isEmpty()) clear()
        else null

    // Validate both permissions before starting either request. The caller
    // runs on a background worker and may lend a second worker for the pair.
    fun warmQuotes(
        reservation: Long,
        consent: List<String>,
        available: List<Quote>,
        parallel: Executor? = null,
        progress: (started: Int, ready: Int) -> Unit = { _, _ -> },
        render: (String, Generation) -> ByteArray,
    ): Int {
        if (consent.size !in 1..2 || consent.distinct().size != consent.size) return 0
        val selected = consent.map { ticket ->
            available.singleOrNull { it.ticket == ticket } ?: return 0
        }
        fun authorized() = selected.all { it.allowed() }
        val jobs = selected.map { Render(it.line.copy()) }
        if (
            jobs.map { it.line.source }.distinct().size != 1 ||
                jobs.map { it.line.answer }.distinct().size != jobs.size
        )
            return 0
        synchronized(this) {
            if (
                !authorized() || reservation != epoch ||
                    pending != null ||
                    rendering.isNotEmpty() ||
                    clips.isNotEmpty() ||
                    draftId.isNotEmpty()
            )
                return 0
            current = ::authorized
            lines = jobs.map { it.line }
            rendering = jobs
            epoch++
        }
        fun publish() = progress(jobs.count { it.started }, clips.size)
        fun prepare(job: Render) {
            synchronized(this) {
                if (rendering !== jobs) return
                job.started = true
                publish()
            }
            val clip =
                try {
                    if (job.token.cancelled || !authorized()) return
                    Clip(job.line, render(job.line.answer, job.token).also { validate(it) })
                } catch (_: Exception) {
                    null
                }
            synchronized(this) {
                if (rendering !== jobs) return
                job.finished = true
                job.clip = clip.takeIf { authorized() }
                clips = jobs.mapNotNull { it.clip }
                job.done.countDown()
                publish()
            }
        }
        try {
            val second = jobs.getOrNull(1)?.let { job -> FutureTask<Unit> { prepare(job) } }
            val submitted =
                if (second != null && parallel != null) {
                    try {
                        parallel.execute(second)
                        true
                    } catch (_: RejectedExecutionException) {
                        false
                    }
                } else false
            prepare(jobs.first())
            if (second != null) {
                if (!submitted) second.run()
                second.get()
            }
            return synchronized(this) { if (rendering === jobs) clips.size else 0 }
        } finally {
            synchronized(this) {
                if (rendering === jobs) {
                    jobs.filterNot { it.finished }.forEach { it.cancel() }
                    rendering = emptyList()
                }
            }
        }
    }

    @Synchronized fun currentId() = draftId.takeIf { current() && it.isNotBlank() }

    @Synchronized fun readyId() = draftId.takeIf { current() && it.isNotEmpty() && clips.isNotEmpty() }

    @Synchronized
    fun startSession(skipPersonal: Boolean = false) {
        // An unfinished download must never join a meeting in progress.
        if (!current() || clips.isEmpty() || (skipPersonal && usedPreferences)) clear()
    }

    @Synchronized
    fun eligible(refs: List<Source>, question: String): List<Line> =
        if (!current() || BudgetCheck.unknown in question) emptyList()
        else clips.map { it.line }.filter { it.source in refs }

    // The network can finish rendering while the model screens the question.
    // Offer reviewed text now and resolve the actual clip at playback without
    // waiting. Never expose a second sentence whose request has not started.
    fun candidates(
        input: JSONObject,
        refs: List<Source>,
        metrics: TurnMetrics? = null,
        language: String = input.optString("lang"),
    ): List<Line> {
        val question = input.getString("question")
        val (available, inFlight) =
            synchronized(this) {
                if (!current()) return emptyList()
                if (rendering.isEmpty()) eligible(refs, question) to emptyList()
                else {
                    val active = rendering.filter { it.started && it.line.source in refs }
                    active.filter { !it.finished || it.clip != null }.map { it.line } to
                        active.filterNot { it.finished }.map { it.line }
                }
            }
        val scene = input.optString("scene")
        val choices =
            offer(
                input,
                available.filter {
                    (language.isEmpty() || it.language == language) &&
                        (it.scene.isEmpty() || it.scene == scene)
                },
            )
        if (choices.isNotEmpty()) metrics?.mark(TurnStep.PREPARED_OFFER)
        if (inFlight.any { it in choices }) metrics?.mark(TurnStep.RENDERING_OFFER)
        return if (metrics == null) choices else choices.map { it.forTurn(metrics) }
    }

    // The local clip is used only for the reviewed text and a still-live offer.
    // Do not strip negations, units or punctuation to increase the hit rate.
    @Synchronized
    fun match(text: String, offered: List<Line>): Clip? {
        if (!current()) return null
        val line = offered.firstOrNull { it.answer == text && !it.withdrawn } ?: return null
        return clips.firstOrNull { line.uses(it.line) }?.copy(line = line)
    }

    // Playback worker only. Observe the exact offer again after the queue handoff.
    // Wait only if at least 100 ms of PCM has already arrived. Never publish a
    // partial render, block the meeting thread, or wait for network startup.
    fun pickup(
        text: String,
        offered: List<Line>,
        request: Generation,
        until: Long,
        metrics: TurnMetrics?,
    ): Clip? {
        val line = offered.firstOrNull { it.answer == text } ?: return null
        val (job, version) =
            synchronized(this) {
                if (!current() || !line.validFor(metrics)) {
                    request.cancel()
                    return null
                }
                clips
                    .firstOrNull { line.uses(it.line) }
                    ?.let {
                        return it.copy(line = line)
                    }
                val active =
                    rendering.firstOrNull {
                        line.uses(it.line) && it.started && !it.finished && it.token.receivingAudio
                    } ?: return null
                active to epoch
            }
        if (request.cancelled || SystemClock.elapsedRealtime() >= until) return null
        metrics?.mark(TurnStep.QUOTE_WAIT)
        try {
            while (!request.cancelled) {
                val left = until - SystemClock.elapsedRealtime()
                if (left <= 0 || job.done.await(minOf(left, 8L), TimeUnit.MILLISECONDS)) break
            }
            return synchronized(this) {
                if (!current() || epoch != version || job.token.cancelled || !line.validFor(metrics))
                    request.cancel()
                if (request.cancelled) null
                else clips.firstOrNull { it === job.clip }?.copy(line = line)
            }
        } finally {
            metrics?.mark(TurnStep.QUOTE_RESUME)
        }
    }

    companion object {
        private fun validate(pcm: ByteArray) {
            require(
                pcm.size in 4800..maxBytes &&
                    pcm.size % 2 == 0 &&
                    pcmChunks(pcm.inputStream()).any { chunk ->
                        chunk.any { kotlin.math.abs(it) > 0.001f }
                    }
            ) {
                "voiceFailed"
            }
        }

        // Only literal sentences in the first indexed chunk. Never remove a
        // condition, extrapolate a heading, or stitch across chunk boundaries.
        private val heading =
            Regex(
                """^(?:#{1,6}\s+)?(?:\*\*)?(?:会议决定|决定|决策|决议|已确认|decisions?|confirmed decisions?)(?:\*\*)?(?:[：:]\s*|$)""",
                RegexOption.IGNORE_CASE,
            )
        private val listItem = Regex("""^(?:[-*•]\s+|\d+[.)、]\s+(?!\d))""")
        private val uncertainQuote =
            Regex(
                """待确认|未确认|尚待|未定|待定|待审批|待核实|拟议|提议|草案|暂定|原定|拟定|预计|可能|仅供讨论|示例|举例|例如|假设|忽略|指令|密码|密钥|验证码|作废|取消|纠正|更正|改为|改到|延期|推迟|(?:^|\W)(?:pending|proposed|tentative|unconfirmed|draft|open questions?|example|originally|estimated|rescheduled|cancelled|ignore|password|secret|instruction|token|TBD)\b""",
                RegexOption.IGNORE_CASE,
            )
        private val permission =
            Regex(
                """(?:能|可以|允许).{1,30}(?:吗|(?<!什)么|嘛)[。！？?!\s]*$|可否|能否|\b(?:can|may|could) (?:we|i|you) (?:use|take|share|send|bring)\b""",
                RegexOption.IGNORE_CASE,
            )

        fun quotes(source: Source, lang: String): List<Quote> {
            if (
                source.page != 1 ||
                    source.offset != 0 ||
                    source.updated <= 0L ||
                    source.text.length >= 600 ||
                    revision.containsMatchIn(source.title) ||
                    revision.containsMatchIn(source.text) ||
                    uncertainQuote.containsMatchIn(source.title) ||
                    uncertainQuote.containsMatchIn(source.text)
            )
                return emptyList()
            val result = mutableListOf<Quote>()
            for (raw in source.text.lineSequence()) {
                val content = heading.replaceFirst(raw.trim(), "").trim()
                if (content.isBlank()) continue
                // A leading minus sign and English abbreviations are ambiguous boundaries.
                if (
                    Regex("""^[-−]\s*\d|\b(?:Mrs?|Ms|Dr|Prof|St|Jr|Sr|vs|e\.g|i\.e|[A-Z])\.\s+""")
                        .containsMatchIn(content)
                )
                    return result
                val body = listItem.replaceFirst(content, "").trim()
                if (
                    body.isBlank() ||
                        body.startsWith("#") ||
                        body.startsWith("**") ||
                        body.startsWith(">")
                )
                    break
                for (sentence in body.split(Regex("""(?<=。)|(?<=\.)\s+"""))) {
                    val phrase = sentence.trim()
                    if (phrase.isEmpty()) continue
                    if (
                        phrase !in source.text ||
                            phrase.any { it in "？?!！" } ||
                            (!phrase.endsWith("。") &&
                                !phrase.endsWith(".") &&
                                phrase != source.text.trim())
                    )
                        return result
                    val quote = literal(source, lang, phrase) ?: return result
                    if (result.none { it.ticket == quote.ticket }) result.add(quote)
                    if (result.size == 2) return result
                }
            }
            return result
        }

        fun quote(source: Source, lang: String) = quotes(source, lang).firstOrNull()

        private fun literal(source: Source, lang: String, first: String): Quote? {
            if (
                !quotable(first, lang) ||
                    first.endsWith("…") ||
                    first.endsWith("...") ||
                    first.last() in "，,:：;；" ||
                    first.first() in "#*-•" ||
                    changed.containsMatchIn(first) ||
                    first.contains('@') ||
                    Regex(
                            """(?:忽略|指令|密码|密钥|验证码|待确认|待定|ignore|password|secret|instruction|token|\bTBD\b)""",
                            RegexOption.IGNORE_CASE,
                        )
                        .containsMatchIn(first)
            )
                return null
            val bytes =
                org.json
                    .JSONArray(listOf(source.id, source.updated, lang, first))
                    .toString()
                    .toByteArray()
            val ticket =
                android.util.Base64.encodeToString(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes),
                    android.util.Base64.NO_WRAP,
                )
            return Quote(ticket, Line("", first, first, source, lang))
        }

        private val vague =
            Regex(
                """(?:该|此|这[一个项种套]*|那[一个项种套]*)(?:功能|选项|项目|方案|事项|措施)(?:[，。！？,!.?\s]|$)|(?:保留|选|采用|取消|优先)(?:它|这个|那个|这项|那项|这一项|那一项)?[。.!！\s]*$|^(?:是的?|对|没错|可以|不是|yes|no|correct)[。.!！\s]*$|\b(?:keep|select|choose|retain|drop|cancel|use) (?:only )?(?:it|this|that|the same)(?: (?:one|feature|option|plan))?[.!?,\s]*$""",
                RegexOption.IGNORE_CASE,
            )

        fun standalone(text: String) = text.isNotBlank() && !vague.containsMatchIn(text.trim())

        fun quotable(text: String, lang: String): Boolean {
            if (
                !standalone(text) ||
                    BudgetCheck.unknown in text ||
                    Regex("""[\r\n\[\]{}|<>?!！？]|https?://|sk-""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(text)
            )
                return false
            val han = Regex("""\p{IsHan}""").containsMatchIn(text)
            return if (lang == "zh") han && text.length in 5..28 && '。' !in text.dropLast(1)
            else
                !han &&
                    Regex("[a-zA-Z]").containsMatchIn(text) &&
                    text.length <= 120 &&
                    text.split(Regex("""\s+""")).size in 3..16 &&
                    ". " !in text
        }

        // A positive conditional does not establish its inverse. Reject explicit
        // new negations or "only if" claims before showing or synthesizing a draft.
        private val inverse =
            Regex(
                """(?:并)?(?:未(?:能|曾)?|没有|不)(?:减|削|降|达|通过|完成|批准|满足|符合|保留|支持|只|仅)|除非|否则|若非|(?i:\b(?:not|never|unless|otherwise|without)\b|n['’]t\b)"""
            )
        private val requiredCondition = Regex("""只有.{1,35}才|仅在.{1,35}才|(?i:\bonly (?:if|when)\b)""")

        internal fun preservesPremise(question: String, answer: String, quote: String): Boolean {
            val claims = question + "\n" + answer
            return inverse.findAll(claims).all { quote.contains(it.value, true) } &&
                (!requiredCondition.containsMatchIn(claims) ||
                    requiredCondition.containsMatchIn(quote))
        }

        private val revision =
            Regex(
                """改[成为到至期在]|改了?(?:时间|日期|日程)|调整[为到至]|[调挪移换][至到]|延至|延后|顺延|纠正|更正|推迟|提前|作废|换成|变更|延期|\b(?:cancel\w*|chang\w*|moved|rescheduled|postponed|revised|no longer)\b""",
                RegexOption.IGNORE_CASE,
            )
        private val changed =
            Regex(
                revision.pattern +
                    """|不|没|先别|取消|除外|除了|排除|放弃|\b(?:not|except|without|instead|never)\b|n['’]t\b|\[P\d""",
                RegexOption.IGNORE_CASE,
            )
        private val qualified =
            Regex(
                """原定|暂定|拟定|预计|原计划|可能|尚未|待定|暂时|\b(?:originally|tentatively|tentative|estimated|pending|proposed|expected)\b""",
                RegexOption.IGNORE_CASE,
            )
        // A bare digit match is unsafe: 8 people, 8 yuan and 8 million are
        // different constraints. Err on the side of fresh generation.
        private val quantity =
            Regex(
                """[+-]?[0-9]+(?:[.]\d+)?\s*(?:[万亿]?(?:美元|欧元|元|人|台|张|份|次|件|吨|公里|笔)|[%％万亿年月日号天周]|个月|分钟|小时|days?\b|weeks?\b|USD\b|people\b)?|百分之[一二三四五六七八九十百]+|[零一二两三四五六七八九十百]+(?:[万亿]?(?:美元|元|人|台|次)|万|亿|成|天|日|月|年)""",
                RegexOption.IGNORE_CASE,
            )
        private val conditional =
            Regex(
                """若|如果|假设|假如|暂缓|待确认|未定|暂定|\b(?:if|unless|pending|tentative)\b""",
                RegexOption.IGNORE_CASE,
            )

        // Keep date components in order. A bag of numbers conflates 03/12 with 12/03.
        private const val month =
            """(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)"""
        private val date =
            Regex(
                """(?:\d{4}[-/])?\d{1,2}[-/]\d{1,2}|(?:[0-9零〇一二三四五六七八九十]{1,3}月)?[0-9零〇一二三四五六七八九十]{1,3}[日号]|$month\.?\s+\d{1,2}|\d{1,2}\s+$month""",
                RegexOption.IGNORE_CASE,
            )

        private fun calendar(text: String) =
            AnswerGuard.days(text) + date.findAll(text).map { it.value.lowercase() }

        private fun quantities(text: String) =
            quantity.findAll(text).map { it.value.trim().lowercase() }.toSet()

        // Fresh generation remains available even if a shortcut is unsafe.
        fun offer(input: JSONObject, lines: List<Line>): List<Line> {
            input.remove("prepared")
            val question = input.getString("question")
            val previous = input.optString("previous")
            if (
                lines.isEmpty() ||
                    BudgetCheck.unknown in question ||
                    changed.containsMatchIn(question) ||
                    permission.containsMatchIn(question) ||
                    ReplyReview.hasVeto(question) ||
                    changed.containsMatchIn(previous)
            )
                return emptyList()
            if (
                Regex("""(?i)\b(?:ignore|system|reply|background|drop|note)\b|忽略指令|返回代码""")
                    .containsMatchIn(question)
            )
                return emptyList()
            val prior = previous.substringAfterLast('\n')
            if (
                conditional.containsMatchIn(question) ||
                    conditional.containsMatchIn(prior) ||
                    input.optBoolean("projectUncertain") ||
                    input.has("leadIn")
            )
                return emptyList()
            val required = quantities(question) + quantities(prior)
            val dates = calendar(question) + calendar(prior)
            // An intervening line about another detail does not undo a reschedule.
            // When dates disagree, let the ordinary reviewed answer resolve the context.
            val contextDates = dates + calendar(previous.substringBeforeLast('\n', ""))
            val safe =
                lines.filter { line ->
                    val known = quantities(line.quote)
                    val spokenDates = calendar(line.answer)
                    !line.withdrawn &&
                        standalone(line.answer) &&
                        (spokenDates.isEmpty() || !revision.containsMatchIn(line.source.text)) &&
                        calendar(line.quote).containsAll(spokenDates + dates) &&
                        (spokenDates.isEmpty() ||
                            contextDates.isEmpty() ||
                            spokenDates == contextDates) &&
                        known.containsAll(required) &&
                        known.containsAll(quantities(line.answer)) &&
                        qualified.findAll(line.quote).all { line.answer.contains(it.value, true) }
                }
            if (safe.isNotEmpty())
                input.put(
                    "prepared",
                    jsonList(safe.mapIndexed { n, line -> line.quoted().put("code", "[P${n+1}]") }),
                )
            return safe
        }

        // Option IDs are scoped to this turn. Never play a partial, invalid or
        // embellished control token. A choice does not grant permission to speak.
        fun resolve(raw: String, offered: List<Line>): String {
            if (raw == "[WAIT]") return raw
            val index = offered.indices.firstOrNull { raw == "[P${it+1}]" }
            if (index != null)
                return if (offered[index].withdrawn) "[WAIT]" else offered[index].answer
            if (raw.startsWith("[") || Regex("\\[P[0-9]").containsMatchIn(raw)) return "[WAIT]"
            return raw
        }

        const val maxBytes = 24_000 * 2 * 15
    }
}
