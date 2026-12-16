// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** Narrow backstop for unsourced figures and invented contacts. Not a fact verifier. */
internal object CueEvidence {
    // A nearly identical project name can be either a switch or an ASR error.
    // Do not send that project's answers, current notes or old cues as evidence.
    private val nameSlot =
        Regex(
            """(?:^|[，,。！？!？?\s]|关于|换到|换成|改为|说到)([\p{IsHan}]{2,6}?)(?=项目|这边|试点|先保留|要保留|的预算|的试点|预算|应该|怎么|何时|什么时候|呢[？?]?$)"""
        )
    private val englishProject =
        Regex("""\bproject\s+([a-z][a-z0-9_-]+)\b""", RegexOption.IGNORE_CASE)
    private val hanName = Regex("""[\p{IsHan}]{2,6}""")

    fun isolateProject(input: JSONObject): Boolean {
        val question = input.optString("question")
        val names = mutableSetOf(input.optString("topic").trim())
        val refs = input.optJSONArray("references")
        if (refs != null)
            for (i in 0 until refs.length()) {
                val ref = refs.getJSONObject(i)
                names.add(ref.optString("project").trim())
                names.add(ref.optString("title").trim())
            }
        names.remove("")
        val conflict =
            nameSlot.findAll(question).any { m ->
                val actual = m.groupValues[1]
                actual !in names &&
                    names.any { name ->
                        hanName.matches(name) &&
                            name.length == actual.length &&
                            name.indices.count { actual[it] != name[it] } == 1
                    }
            } ||
                englishProject.findAll(question).any { m ->
                    val actual = m.groupValues[1]
                    val known = names.map { it.removePrefix("Project ").removePrefix("project ") }
                    known.none { it.equals(actual, true) } &&
                        known.any {
                            it.length >= 3 &&
                                it.length == actual.length &&
                                it.indices.count { i -> !actual[i].equals(it[i], true) } == 1
                        }
                }
        if (conflict) {
            input
                .put("references", org.json.JSONArray())
                .put("previous", "")
                .put("priorCue", "")
                .put("topic", "")
                .put("projectUncertain", true)
            input.remove("prepared")
        }
        return conflict
    }

    private val figure =
        Regex(
            """(?<![0-9.])(?:[+-]?\d+(?:\.\d+)?|[零〇一二两三四五六七八九十百千万亿]+(?:点[零一二三四五六七八九]+)?)\s*(?:[万亿]?(?:美元|欧元|英镑|日元|港元)|[万亿](?:人|件|台|份|笔|次|张|吨|公里)|亿元|万元|元|万|亿|分钟|秒钟?|公里|千克|公斤|吨|件|张|%|％|天|个月|周|小时|套|人|名|位|家|台|份|笔|次|日|号|年|[Uu][Ss][Dd]\b|minutes?\b|seconds?\b|people\b|users?\b|days?\b|months?\b|weeks?\b|years?\b|units?\b|dollars?\b)"""
        )
    private val contacts =
        Regex(
            """主持人|组长|裁判|评委|\b(?:moderator|facilitator|chairperson|judge|group leader)\b|项目负责人|项目经理|产品经理|部门负责人|project (?:manager|lead|owner)|product (?:manager|owner)|直属主管|部门经理|人事经理|微信群|工作群|钉钉群|HR部门|会议通知|正式通知|邮件通知|meeting notice|official notice|direct manager|supervisor|team lead|HR department""",
            RegexOption.IGNORE_CASE,
        )
    private val digits = "零一二三四五六七八九"
    private val space = Regex("""(?<=\d)\s+(?=[\p{L}%])""")
    private val tens = Regex("[一二三四五六七八九]?十[一二三四五六七八九]?")
    private val numerals = Regex("""[零〇一二两三四五六七八九十]+""")

    internal fun normalized(raw: String): String {
        val plain =
            raw.lowercase()
                .replace("万元", "万")
                .replace("亿元", "亿")
                .replace('〇', '零')
                .replace('两', '二')
                .replace('％', '%')
                .replace('点', '.')
                .replace(space, "")
        return numerals.replace(plain) { hit ->
            val n = hit.value
            if ('十' !in n) n.map { digits.indexOf(it) }.joinToString("")
            else if (n.matches(tens)) {
                val high = if (n.first() == '十') 1 else digits.indexOf(n.first())
                val low = if (n.last() == '十') 0 else digits.indexOf(n.last())
                (high * 10 + low).toString()
            } else n
        }
    }

    private fun facts(s: String) = figure.findAll(s).map { normalized(it.value) }.toSet()

    private val whenAsked =
        Regex(
            """哪天|哪一天|什么时候|何时|几号|日期|周几|星期几|礼拜几|\b(?:when|what date|what is the date|which day)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val comparison =
        Regex(
            """原定|原来|之前|原计划|历史|分别|各自|\b(?:previous|original|originally|both|before)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val rescheduled =
        Regex(
            """改到|改为|改成|推迟到|提前到|延期至|\b(?:moved (?:to|from)|rescheduled (?:for|to|from))\b""",
            RegexOption.IGNORE_CASE,
        )
    private val duty = Regex("""谁|哪位|负责人呢|\bwho\b""", RegexOption.IGNORE_CASE)
    private val allocation =
        Regex(
            """分工|分配任务|怎么排班|\b(?:split|divide|assign) (?:tasks|the work|duties)\b""",
            RegexOption.IGNORE_CASE,
        )

    // A preference for brevity must never weaken a known exclusive choice.
    // Require evidence on both sides. "Only ten minutes" is not a choice.
    private val exclusiveQuestion =
        Regex(
            """(?:只|仅)(?:能|可|允许|会|需|要)?(?:保留|开通|启用|采用|选|支持|提供)|\b(?:only (?:keep|retain|allow|support|choose|select|enable)|(?:keep|retain|allow|support|choose|select|enable) only|(?:the |one )?only (?:option|feature|choice))\b""",
            RegexOption.IGNORE_CASE,
        )
    private val exclusive =
        Regex(
            """(?<![不非])(?:仅|只(?!有可能)|唯一)|(?<!not )\b(?:only|sole|solely|exclusively)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val revisedChoice =
        Regex(
            """取消|不再|不只|不仅|现在改|撤销|no longer|not only|cancelled|instead""",
            RegexOption.IGNORE_CASE,
        )
    private val clarification =
        Regex(
            """待核实|尚未|未确认|无法确认|待确认|未确定|[?？]|\b(?:unknown|unconfirmed|undecided|unspecified)\b""",
            RegexOption.IGNORE_CASE,
        )

    private fun exclusiveRequired(input: JSONObject): Boolean {
        val question = input.optString("question")
        if (!exclusiveQuestion.containsMatchIn(question) || revisedChoice.containsMatchIn(question))
            return false
        val prior = input.optString("previous")
        if (revisedChoice.containsMatchIn(prior)) return false
        if (exclusiveQuestion.containsMatchIn(prior)) return true
        val refs = input.optJSONArray("references") ?: return false
        if (refs.length() != 1) return false
        val statement = refs.optJSONObject(0)?.optString("text").orEmpty()
        return exclusiveQuestion.containsMatchIn(statement) &&
            !revisedChoice.containsMatchIn(statement)
    }

    // Headings qualify the bullets below them. A clean-looking calendar
    // sentence under a pending heading is not a confirmed appointment.
    private val provisionalHeading =
        Regex(
            """(?im)^\s*(?:#+\s*)?(?:\*\*)?(?:待确认|尚未确认|未确认|待审批|待核实|待定|草案|pending(?: approval)?|unconfirmed|proposed|draft)(?:\*\*)?\s*(?:[：:]|$)"""
        )
    private val confirmationQuestion =
        Regex(
            """确认|确定|定下来|敲定|\b(?:confirmed|approved|finalized|decided)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val uncertainty =
        Regex(
            """待确认|待审批|待核实|未|待定|不确定|没(?:有)?(?:确认|确定|定)|暂定|尚|无法|[?？]|\b(?:unconfirmed|pending|tentative|not|unknown|unsure)\b|n['’]t\b""",
            RegexOption.IGNORE_CASE,
        )

    private fun pendingSource(input: JSONObject): Boolean {
        val refs = input.optJSONArray("references") ?: return false
        if (refs.length() != 1 || input.optString("previous").isNotBlank()) return false
        val source = refs.optJSONObject(0)?.optString("text") ?: return false
        return provisionalHeading.containsMatchIn(source)
    }

    private val reason = Regex("""为什么|为啥|原因|理由|\bwhy\b""", RegexOption.IGNORE_CASE)
    private val amount =
        Regex("""几万|多少[钱元]|预算|金额|经费|额度|报价|\b(?:how much|budget)\b""", RegexOption.IGNORE_CASE)
    private val excluded =
        Regex("""排除|不保留|去掉|砍掉|取消哪|暂缓哪|\b(?:excluded|dropped|defer)\b""", RegexOption.IGNORE_CASE)

    // Shared by live and cue. Only fixed instructions go in the system role.
    // Never duplicate raw context there or change reference order ([Rn] is positional).
    private fun focus(input: JSONObject, q: String) = buildString {
        if (input.optString("scene").isBlank() || input.optBoolean("projectUncertain"))
            return@buildString
        append(
            "\nFor an authorized answer, match topic, task and scope. Use current corrections first, then matching previous turns (newest last), then original references[].text. A question, proposal, priorCue or draft is not confirmation."
        )
        if (input.optString("previous").isNotBlank() && q.length <= 32)
            append(
                " Resolve omitted subjects from the nearest relevant turn. Keep its constraints, answer only the new request. Short requests like 归谁 or 为啥 need no question mark."
            )
        if (input.has("speakerContext"))
            append(
                " Use approved priorities only to break ties between feasible suggestions. Never turn them into a project decision."
            )
        if (reason.containsMatchIn(q))
            append(" Give the actual cause or trade-off, not the previous conclusion.")
        if (excluded.containsMatchIn(q))
            append(" Name what is excluded. Do not swap it with what stays.")
        if (amount.containsMatchIn(q))
            append(
                " Keep each amount with its currency, scale, owner and purpose. Never turn a cap into actual spend."
            )
    }

    fun guidance(input: JSONObject): String {
        val q = input.optString("question")
        val limits = buildString {
            if (DiscussionLimits.voteBanned(input))
                append(
                    " A no-vote constraint applies. Do not suggest voting, ballots, a show of hands or majority rule. Compare options by the stated requirements instead."
                )
            DiscussionLimits.choice(input)?.let {
                append(" On the stated cap alone, option ")
                    .append(it.selected)
                    .append(" fits and option ")
                    .append(it.rejected)
                    .append(
                        " exceeds it. Check all other conditions and preserve each option's own cost or duration. This calculation does not authorize a reply."
                    )
            }
        }
        return focus(input, q) +
            limits +
            when {
                pendingSource(input) ->
                    " A pending or draft heading applies to all bullets in that section. A date or assignment under it is unconfirmed. Say it is pending, even if the bullet reads like a decision. Respect later confirmed corrections."
                exclusiveRequired(input) ->
                    " The decision is exclusive. Include 只 or 仅 in Chinese or only in English even in a very short answer. Never weaken it for style."
                whenAsked.containsMatchIn(q) &&
                    !comparison.containsMatchIn(q) &&
                    (rescheduled.containsMatchIn(input.optString("previous") + " " + q) ||
                        input.optJSONArray("references")?.let { refs ->
                            (0 until refs.length()).any {
                                rescheduled.containsMatchIn(
                                    refs.optJSONObject(it)?.optString("text").orEmpty()
                                )
                            }
                        } == true) ->
                    " For an explicitly rescheduled event, check the current speaker’s correction first. The target after 改到, 推迟到 or moved to replaces a conflicting date in an older reference about that event. Give only the new date, never the superseded one."
                duty.containsMatchIn(q) ->
                    " Use a real named owner from the evidence. If none is established, state which assignment remains unconfirmed. Do not name a hypothetical project lead."
                allocation.containsMatchIn(q) ->
                    " Keep the exact stations and headcount from previous speech. Pair each station with a concrete task, in one short line."
                else -> ""
            }
    }

    // A REPLY verdict is still required by Meeting. This function can only
    // check a nonempty draft, never turn a wait, note or silence into speech.
    fun review(
        sentence: String,
        input: JSONObject,
        lang: String,
        metrics: TurnMetrics?,
        checkOnly: Boolean = false,
    ): String? {
        if (sentence.isBlank() || sentence.trim().startsWith("[")) return null
        // Keep the joint reply when a stale weekday would otherwise discard the draft.
        // Use the same narrow, single-subject correction as the final delivery step.
        if (
            !checkOnly &&
                !input.optBoolean("projectUncertain") &&
                input.optString("voiceHint") != "similar_to_recent_background_voice" &&
                !clarification.containsMatchIn(sentence)
        ) {
            val current = ChangedWeekday.current(input.optString("question"))
            if (current != null && AnswerGuard.days(sentence).isNotEmpty()) {
                val corrected = current.answer(lang)
                if (hasEvidence(corrected, input)) return corrected
            }
        }
        if (whenAsked.containsMatchIn(input.optString("question"))) {
            val change = CalendarChange.find(input)
            if (change != null && change.contradicts(sentence)) {
                if (
                    checkOnly ||
                        clarification.containsMatchIn(sentence) ||
                        input.optString("voiceHint") == "similar_to_recent_background_voice"
                )
                    return null
                val corrected = change.answer(lang)
                if (!hasEvidence(corrected, input)) return null
                metrics?.mark(TurnStep.CALENDAR_REPAIR)
                return corrected
            }
        }
        val choice = DiscussionLimits.choice(input)
        if (
            choice != null &&
                choice.language == lang &&
                input.optString("previous").isBlank() &&
                input.optString("priorCue").isBlank() &&
                (input.optJSONArray("references")?.length() ?: 0) == 0 &&
                (input.optJSONArray("preferences")?.length() ?: 0) == 0 &&
                !input.has("prepared") &&
                !checkOnly &&
                input.optString("voiceHint") != "similar_to_recent_background_voice" &&
                !clarification.containsMatchIn(sentence) &&
                hasEvidence(choice.answer, input)
        ) {
            metrics?.mark(TurnStep.LIMIT_CHECKED)
            return choice.answer
        }
        if (DiscussionLimits.suggestsVote(sentence) && DiscussionLimits.voteBanned(input)) {
            metrics?.mark(TurnStep.VOTE_BLOCKED)
            return null
        }
        if (choice?.contradicts(sentence) == true) {
            metrics?.mark(TurnStep.OPTION_BLOCKED)
            return null
        }
        return sentence.takeIf { hasEvidence(it, input) }
    }

    fun supported(sentence: String, input: JSONObject): Boolean =
        review(sentence, input, "", null, checkOnly = true) != null

    private fun hasEvidence(sentence: String, input: JSONObject): Boolean {
        if (
            exclusiveRequired(input) &&
                !exclusive.containsMatchIn(sentence) &&
                !clarification.containsMatchIn(sentence)
        )
            return false
        if (
            pendingSource(input) &&
                confirmationQuestion.containsMatchIn(input.optString("question")) &&
                !uncertainty.containsMatchIn(sentence)
        )
            return false
        val dateQuestion = whenAsked.containsMatchIn(input.optString("question"))
        val quantities =
            facts(if (dateQuestion) CalendarChange.withoutDates(sentence) else sentence)
        val people = contacts.findAll(sentence).map { it.value }.toList()
        val source = buildString {
            appendLine(AnswerGuard.premise(input.optString("question")))
            appendLine(input.optString("previous"))
            val refs = input.optJSONArray("references")
            if (refs != null)
                for (i in 0 until refs.length()) appendLine(refs.getJSONObject(i).optString("text"))
        }
        if (!CalendarChange.datesSupported(sentence, source)) return false
        if (!AnswerGuard.accepts(sentence, input, source)) return false
        val known = facts(if (dateQuestion) CalendarChange.withoutDates(source) else source)
        // “一人负责入口，一人负责服务台” can distribute an explicitly stated pair.
        return quantities.all { it in known || (it == "1人" && "2人" in known) } &&
            people.all { source.contains(it, true) }
    }
}
