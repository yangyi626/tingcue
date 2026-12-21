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

    // A definite switch can be far from the current project's spelling. Require
    // explicit framing so ordinary "这个项目" and "project budget" remain in scope.
    private val projectSwitch =
        Regex(
            """(?:改问|换到|切到|切换到|换成|只看|只谈|回到|转到|说的是|改说)[“「"]?([\p{IsHan}A-Za-z0-9_-]{2,18}?)[”」"]?项目|\bProject\s+([A-Z][A-Za-z0-9_-]{1,24})\b"""
        )
    private val genericProject =
        setOf(
            "这个",
            "那个",
            "当前",
            "之前的",
            "上一个",
            "这个新",
            "本次",
            "Budget",
            "Manager",
            "Lead",
            "Owner",
            "Schedule",
        )

    private val namedTopic =
        Regex("""(?:[\p{IsHan}A-Za-z0-9_-]{2,18}项目|Project [A-Z][A-Za-z0-9_-]{1,24})""")
    private val acknowledgement = Regex("""(?:好的?|嗯|收到|明白|了解|(?i:ok(?:ay)?|got it))[。.!！]?""")

    private fun switched(input: JSONObject, projects: Set<String>): Boolean {
        // A scoped profile can still be present when retrieval yields no quotes.
        val bound =
            (projects.singleOrNull()
                    ?: input.optString("topic").takeIf {
                        projects.isEmpty() && namedTopic.matches(it)
                    }
                    ?: return false)
                .removePrefix("Project ")
                .removeSuffix("项目")
        if (bound in genericProject) return false
        val q = input.optString("question")
        val previous = input.optString("previous").trimEnd()
        val tail = previous.substringAfterLast('\n')
        val last =
            if (acknowledgement.matches(tail))
                previous.substringBeforeLast('\n').substringAfterLast('\n')
            else tail
        val switch =
            projectSwitch.findAll(q).lastOrNull()
                ?: if (q.length <= 24 && !q.contains(bound, true))
                    projectSwitch.findAll(last).lastOrNull()
                else null
        val intended = switch?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: return false
        return intended !in genericProject && !intended.equals(bound, true)
    }

    fun isolateProject(input: JSONObject): Boolean {
        val question = input.optString("question")
        val names = mutableSetOf(input.optString("topic").trim())
        val projects = mutableSetOf<String>()
        val refs = input.optJSONArray("references")
        if (refs != null)
            for (i in 0 until refs.length()) {
                val ref = refs.getJSONObject(i)
                ref.optString("project").trim().takeIf { it.isNotBlank() }?.let(projects::add)
                names.add(ref.optString("title").trim())
            }
        names.addAll(projects)
        names.remove("")
        val conflict =
            switched(input, projects) ||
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
            input.remove("possibleWording")
            input.remove("speakerContext")
            input.remove("preferences")
        }
        return conflict
    }

    private val figure =
        Regex(
            """(?<![0-9.])(?:[+-]?\d+(?:\.\d+)?|[零〇一二两三四五六七八九十百千万亿]+(?:点[零一二三四五六七八九]+)?)\s*(?:[万亿]?(?:美元|欧元|英镑|日元|港元)|[万亿](?:人|件|台|份|笔|次|张|吨|公里)|亿元|万元|元|万|亿|分钟|秒钟?|公里|千克|公斤|吨|件|张|%|％|天|个月|周|小时|套|(?:个)?人|名|位|家|台|份|笔|次|日|号|年|[Uu][Ss][Dd]\b|minutes?\b|seconds?\b|people\b|users?\b|days?\b|months?\b|weeks?\b|years?\b|units?\b|dollars?\b)"""
        )
    private val contacts =
        Regex(
            """主持人|组长|裁判|评委|\b(?:moderator|facilitator|chairperson|judge|group leader)\b|项目负责人|项目经理|产品经理|部门负责人|project (?:manager|lead|owner)|product (?:manager|owner)|直属主管|部门经理|人事经理|微信群|工作群|钉钉群|HR部门|会议通知|正式通知|邮件通知|meeting notice|official notice|direct manager|supervisor|team lead|HR department""",
            RegexOption.IGNORE_CASE,
        )
    private val digits = "零一二三四五六七八九"
    private val space = Regex("""(?<=\d)\s+(?=[\p{L}%])""")
    private val numerals = Regex("""[零一二三四五六七八九十百千]+""")
    private val thousands = Regex("""(?<=\d),(?=\d{3}(?:\D|$|,\d{3}))""")
    private val percent = Regex("""百分之([\d零〇一二两三四五六七八九十百点.]+)""")

    // Preserve the unit and scale. In particular, 8万人 and 8万元 cannot match.
    // Do not interpret abbreviated or malformed speech such as 一千二 as an exact price.
    private fun decimal(n: String): String {
        if (n.none { it in "十百千" }) return n.map { digits.indexOf(it) }.joinToString("")
        var total = 0
        var previous = 10000
        var digit = 0
        var zero = false
        for (c in n) {
            val unit =
                when (c) {
                    '十' -> 10
                    '百' -> 100
                    '千' -> 1000
                    else -> 0
                }
            if (unit == 0) {
                if (digit != 0) return n
                digit = digits.indexOf(c)
                if (digit == 0) zero = true
            } else {
                if (unit >= previous || (digit == 0 && !(total == 0 && unit == 10))) return n
                total += maxOf(1, digit) * unit
                digit = 0
                zero = false
                previous = unit
            }
        }
        if (digit != 0 && previous > 10 && !zero) return n
        return (total + digit).toString()
    }

    fun formatFigures(raw: String): String =
        percent.replace(thousands.replace(raw, "")) { it.groupValues[1] + "%" }

    internal fun normalized(raw: String): String {
        val plain =
            formatFigures(raw)
                .lowercase()
                .replace("万元", "万")
                .replace("亿元", "亿")
                .replace("个人", "人")
                .replace('〇', '零')
                .replace('两', '二')
                .replace('％', '%')
                .replace('点', '.')
                .replace(space, "")
        return numerals.replace(plain) { decimal(it.value) }
    }

    private fun facts(s: String): Set<String> {
        val text = formatFigures(s)
        return figure
            .findAll(text)
            .filterNot {
                // 同一笔订单 / 同一件事 identify the same object, not a measured quantity.
                it.value in setOf("一笔", "一件", "一个人", "一人") &&
                    text.getOrNull(it.range.first - 1) == '同'
            }
            .map { normalized(it.value) }
            .toSet()
    }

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
            """待核实|尚未|未确认|无法确认|待确认|未确定|未定|还没定|待定|[?？]|\b(?:unknown|unconfirmed|undecided|unspecified)\b""",
            RegexOption.IGNORE_CASE,
        )

    private val choiceQuestion =
        Regex(
            """保留|开通|启用|采用|支持哪|提供哪|\b(?:keep|retain|allow|support|choose|select|enable)\b""",
            RegexOption.IGNORE_CASE,
        )

    private val keptItem =
        Regex("""(?<![不非])(?:仅|只)保留([\p{IsHan}A-Za-z0-9]{2,16})(?=[，,。；;\n]|$)""")

    private fun exclusiveSources(input: JSONObject): List<String> {
        val q = input.optString("question")
        if (
            (!exclusiveQuestion.containsMatchIn(q) && !choiceQuestion.containsMatchIn(q)) ||
                revisedChoice.containsMatchIn(q)
        )
            return emptyList()
        val prior = input.optString("previous")
        if (revisedChoice.containsMatchIn(prior)) return emptyList()
        if (exclusiveQuestion.containsMatchIn(prior)) return listOf(prior)
        val refs = input.optJSONArray("references") ?: return emptyList()
        return List(refs.length()) { refs.optJSONObject(it)?.optString("text").orEmpty() }
            .filter { exclusiveQuestion.containsMatchIn(it) && !revisedChoice.containsMatchIn(it) }
    }

    private val tentativeChoice =
        Regex("""(?:暂定|拟定|建议|提议|考虑|可能)[^。；\n]{0,18}(?:只|仅)保留|(?:只|仅)保留[^。；\n]{1,20}(?:吗|[？?])""")
    private val condition =
        Regex("""(?:如果|假如|若|一旦|只有|仅在)([\p{IsHan}A-Za-z0-9%]{2,16}?)(?:时|的话|，|,|才|就|只保留|仅保留)""")

    private fun wrongExclusiveItem(
        sources: List<String>,
        answer: String,
        question: String,
    ): Boolean {
        for (source in sources) {
            if (
                (tentativeChoice.containsMatchIn(source) ||
                    (provisionalHeading.containsMatchIn(source) &&
                        !confirmedHeading.containsMatchIn(source))) &&
                    !tentativeChoice.containsMatchIn(answer)
            )
                return true
            val premise = condition.find(source)?.groupValues?.get(1)
            if (premise != null && premise !in question && premise !in answer) return true
        }
        val claim = keptItem.find(answer)?.groupValues?.get(1) ?: return false
        return sources.any { line ->
            keptItem.findAll(line).any { !it.groupValues[1].endsWith(claim) }
        }
    }

    // Only restore a dropped qualifier when the entire source is a single decision
    // and the draft repeats the exact object. Do not complete a conditional sentence.
    private val bareKeep = Regex("""保留([\p{IsHan}A-Za-z0-9]{2,16})[。.]?""")
    private val settledKeep =
        Regex("""(?:本轮|这轮|本次|试点|本期)?(?:决定)?((?:仅|只)保留[\p{IsHan}A-Za-z0-9]{2,16})[。.]?""")
    private val whichKept =
        Regex("""^(?:本轮|这轮|本次|试点|本期)?(?:只|仅)?保留(?:什么|哪[个项些种]?)(?:功能|服务|项目|选项)?[?？。]?$""")

    private fun restoreExclusive(sentence: String, input: JSONObject): String? {
        val item = bareKeep.matchEntire(sentence)?.groupValues?.get(1) ?: return null
        if (!whichKept.matches(input.optString("question"))) return null
        if ((input.optJSONArray("references")?.length() ?: 0) > 1) return null
        val source = exclusiveSources(input).singleOrNull() ?: return null
        if (input.optString("previous").isNotBlank() && source != input.optString("previous"))
            return null
        val decision = settledKeep.matchEntire(source.trim())?.groupValues?.get(1) ?: return null
        return if (decision.substringAfter("保留") == item) "$decision。" else null
    }

    // Headings qualify the bullets below them. A clean-looking calendar
    // sentence under a pending heading is not a confirmed appointment.
    internal val provisionalHeading =
        Regex(
            """(?im)^\s*(?:#+\s*)?(?:\*\*)?(?:待确认|尚未确认|未确认|待审批|待核实|待定|草案|pending(?: approval)?|unconfirmed|proposed|draft)(?:\*\*)?\s*(?:[：:]|$)"""
        )
    internal val confirmedHeading =
        Regex(
            """(?im)^\s*(?:#+\s*)?(?:\*\*)?(?:已确认|正式决议|已批准|已决定|confirmed|approved)(?:\*\*)?\s*(?:[：:]|$)"""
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
        return provisionalHeading.containsMatchIn(source) &&
            !confirmedHeading.containsMatchIn(source)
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
                exclusiveSources(input).isNotEmpty() ->
                    " Check whether an exclusive choice was actually settled for the current conditions. Keep any conditions and 只, 仅 or only even in a short answer. A proposal or question alone leaves the choice open."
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

    // Only for an unconstrained, open product cut. With named alternatives,
    // notes, or a prior decision the actual trade-off belongs to the generator.
    private val reducedBudget =
        Regex(
            """^(?:项目|产品|研发|开发)(?:的)?预算(?:减半|砍半|缩减一半|减少一半)(?:了|后)?[，,]?(?:你|大家|我们)?(?:觉得|建议|认为)?(?:怎么办|怎么取舍|如何取舍|该怎么做|先保留什么功能)[。？?]?$"""
        )

    private fun canReword(input: JSONObject) =
        !input.has("leadIn") &&
            !input.has("prepared") &&
            !input.optBoolean("projectUncertain") &&
            input.optString("voiceHint") != "similar_to_recent_background_voice" &&
            (input.optJSONArray("preferences")?.length() ?: 0) == 0 &&
            !ReplyReview.hasVeto(input.optString("question"))

    private fun repair(sentence: String, input: JSONObject, facts: AnswerFacts): String? {
        if (
            input.optString("scene") == "discussion" &&
                input.optString("previous").isBlank() &&
                input.optString("priorCue").isBlank() &&
                (input.optJSONArray("references")?.length() ?: 0) == 0 &&
                !input.has("speakerContext") &&
                reducedBudget.matches(input.optString("question").trim()) &&
                AnswerGuard.empty(sentence, input)
        ) {
            val q = input.optString("question")
            return if ("产品" in q || "功能" in q) "先保留用户完成任务必需的功能，其他功能暂缓。"
            else "先保留交付必需的环节，其他工作暂缓，再按风险排期。"
        }
        return restoreExclusive(sentence, input)
            ?: facts.correction(sentence)
            ?: facts.directAnswer(sentence)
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
        if (sentence.isBlank() || AnswerGuard.unsafe(sentence)) return null
        if (
            input.optBoolean("projectUncertain") &&
                (!sentence.trimEnd().endsWith('?') && !sentence.trimEnd().endsWith('？') ||
                    ("项目" !in sentence && !sentence.contains("project", true)))
        )
            return null
        // Only one local edit. Validate its entire content with further edits disabled.
        if (!checkOnly)
            AnswerGuard.unwrapped(sentence)?.let {
                if (!canReword(input)) return null
                return review(it, input, lang, metrics, checkOnly = true)
            }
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
        val scoped = AnswerFacts(input)
        if (hasEvidence(sentence, input, scoped)) return sentence
        if (
            checkOnly ||
                lang != "zh" ||
                !canReword(input) ||
                clarification.containsMatchIn(sentence)
        )
            return null
        val repaired = repair(sentence, input, scoped) ?: return null
        return repaired.takeIf { hasEvidence(it, input, scoped) }
    }

    fun supported(sentence: String, input: JSONObject): Boolean =
        review(sentence, input, "", null, checkOnly = true) != null

    private fun hasEvidence(
        sentence: String,
        input: JSONObject,
        scoped: AnswerFacts = AnswerFacts(input),
    ): Boolean {
        val choices = exclusiveSources(input)
        if (
            choices.isNotEmpty() &&
                !clarification.containsMatchIn(sentence) &&
                (!exclusive.containsMatchIn(sentence) ||
                    wrongExclusiveItem(choices, sentence, input.optString("question")))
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
        val source = scoped.evidence
        if (!CalendarChange.datesSupported(sentence, source)) return false
        if (!AnswerGuard.accepts(sentence, input, source, scoped)) return false
        if (people.any { !source.contains(it, true) }) return false
        if (quantities.isEmpty()) return true
        val known = facts(if (dateQuestion) CalendarChange.withoutDates(source) else source)
        // “一人负责入口，一人负责服务台” can distribute an explicitly stated pair.
        return quantities.all { it in known || (it == "1人" && "2人" in known) }
    }
}
