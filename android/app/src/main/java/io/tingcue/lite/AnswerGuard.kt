// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** Validate a completed draft. Neither the floor decision nor playback belongs here. */
internal object AnswerGuard {
    private val pledge =
        Regex(
            """(?:我(?:们)?(?:可以|能|一定)?|一定|绝对|肯定|^)(?:保证|承诺)(?!金|书)|我(?:们)?(?:一定|肯定|保证能)(?:会|能|在|按时|完成|交付)|我(?:们)?(?:会|一定会|可以|能|来)?(?:在|于)?(?:今天|明天|后天|[这本下]?(?:周|星期)[一二三四五六日]|\d{1,2}月\d{1,2}[号日])(?:之?前|按时|准时|如期)?(?:负责|提交|交付|上线|完成|跟进|签字)|我(?:们)?(?:会|来|负责|今天|明天|后天|下周|周[一二三四五六日])(?:在|于|按时|按期|准时|来|尽快|马上|立即|如期)?(?:负责|接手|签字|交付|提交|上线|完成|跟进|落实)|\b(?:I|we) (?:guarantee|promise|will (?:deliver|finish|complete|sign|ship|take care of))\b""",
            RegexOption.IGNORE_CASE,
        )
    private val anecdote =
        Regex(
            """我(?:们)?(?:曾经|曾在|亲身|上次|去年|以前|做过|带过|经历过|遇到过|在上一份工作|在上个项目|刚(?:入职|进公司)|之前(?:在|的项目|负责过|参与过))|\bI (?:once|personally|used to|led|managed|experienced|remember when)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val coaching =
        Regex(
            """^(?:(?:你|您)可以(?:这样|这么|先)?(?:说|答|回答|开场|用|讲(?:一个)?故事)|建议(?:你|您)(?:先|说|回答|用)|参考回答|回答示例|作为(?:一个)?AI|(?i:you (?:can|could|should) (?:say|answer|start with)|as an ai)\b)"""
        )
    private val quotation =
        Regex(
            """^(?:(?:你|您)可以(?:这样|这么)?(?:说|回答)|参考回答|回答示例|(?i:you (?:can|could) say))\s*[：:]\s*(.+)$"""
        )
    private val protocol = Regex("""\b(?:REPLY|PASS|NOTE|DROP|BACKGROUND|WAIT)\b""")
    private val sentenceEnd = Regex("""[。！？!?]+|[.](?:\s+|$)""")

    fun unwrapped(answer: String): String? {
        // Only a whole, content-free opening can be dropped. Keep the entire
        // remainder (including qualifications) for ordinary check-only review.
        val boundary = sentenceEnd.find(answer)
        if (boundary != null && disposable(answer.take(boundary.range.first))) {
            val rest = answer.drop(boundary.range.last + 1).trim()
            if (rest.isNotEmpty()) return rest
        }
        val text = quotation.matchEntire(answer)?.groupValues?.get(1)?.trim() ?: return null
        val end =
            when (text.firstOrNull()) {
                '“' -> '”'
                '「' -> '」'
                '"' -> '"'
                else -> return text
            }
        return if (text.length > 2 && text.last() == end) text.drop(1).dropLast(1).trim() else null
    }

    private val emptyAdvice =
        Regex(
            """^(?:(?:我(?:们)?|建议|认为|觉得|应该|要|可以|需要|优先|先|再|并|然后|综合考虑|各种因素|权衡利弊|从实际出发|结合|根据|实际情况|具体情况|具体分析|合理(?:分配|安排|配置)(?:资源)?|统筹安排|统筹协调|共同努力|这个问题很重要|加强沟通|明确目标|保留核心功能|灵活调整|视情况而定|做好规划|大家好|今天我想(?:跟大家)?分享几(?:点|个)(?:看法|观点|想法)|[，,。！!]){1,20}|(?i:(?:we should )?(?:consider all factors|align on priorities|it depends)[.!]?))$"""
        )
    // An unfinished qualifier ("我建议", "我们应该") is not a greeting.
    private val qualifier = Regex("""(?:建议|认为|觉得|应该|可以|需要|优先|先|然后|结合|根据)[，,。！!]*$""")

    fun generic(answer: String) =
        emptyAdvice.matches(answer) &&
            answer.count(Char::isLetter) >= 3 &&
            !qualifier.containsMatchIn(answer)

    // A short answer may be vague by itself yet qualify the next sentence.
    private fun disposable(line: String) =
        generic(line) &&
            "保留" !in line &&
            "视情况" !in line &&
            "优先" !in line &&
            !line.contains("it depends", ignoreCase = true)

    private val punctuation = Regex("""[\s，,。！？?!：:;；.]+""")
    private val preamble = Regex("""^(?:请问|那|(?:我|你|我们|你们)(?:建议|觉得|认为))""")

    private fun core(line: String) =
        preamble.replace(punctuation.replace(line, ""), "").trimEnd('呢', '吧')

    private val repeatedOwner = Regex("""^(?:那|所以)?(?:谁|哪位)(?:来)?(?:负责|签字|跟进|接手|审批|主讲|开场|确认|对接)$""")
    private val why = Regex("""^(?:那|所以)?(?:为什么|为啥|什么原因|原因呢|(?i:why))$""")

    fun empty(answer: String, input: JSONObject): Boolean {
        val plain = punctuation.replace(answer, "")
        val q = punctuation.replace(input.optString("question"), "")
        if (q.isNotEmpty() && q.equals(plain, true)) return true
        if (answer.endsWith('？') || answer.endsWith('?')) {
            val subject = core(q)
            if (subject.isNotEmpty() && subject.equals(core(answer), true)) return true
        }
        if (repeatedOwner.matches(plain) && (input.optJSONArray("preferences")?.length() ?: 0) == 0)
            return true
        if (why.matches(q) && core(plain).equals(core(input.optString("priorCue")), true))
            return true
        val parts = sentenceEnd.split(answer).map(String::trim).filter(String::isNotEmpty)
        if (parts.size > 1 && (parts.distinct().size == 1 || disposable(parts.first()))) return true
        return plain.isBlank() || coaching.containsMatchIn(answer) || emptyAdvice.matches(answer)
    }

    private val day =
        Regex(
            """(?:[本这下上]?(?:周|星期|礼拜)[一二三四五六日天]|今天|明天|后天|昨天)|\b(?:(?:next|this|last) )?(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday|today|tomorrow|yesterday)\b""",
            RegexOption.IGNORE_CASE,
        )

    private val weekdays =
        listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")

    private fun canonicalDay(raw: String): String {
        val text = raw.lowercase()
        val weekday = weekdays.indexOf(text.substringAfterLast(' '))
        if (weekday >= 0) {
            val week =
                when (text.substringBefore(' ')) {
                    "next" -> "下"
                    "this" -> "本"
                    "last" -> "上"
                    else -> ""
                }
            return week + "周" + "一二三四五六日"[weekday]
        }
        return when (text) {
            "today" -> "今天"
            "tomorrow" -> "明天"
            "yesterday" -> "昨天"
            else ->
                text.replace("星期", "周").replace("礼拜", "周").replace("周天", "周日").replace("这周", "本周")
        }
    }

    fun days(text: String) = day.findAll(text).map { canonicalDay(it.value) }.toSet()

    private const val questionWords = """是不是|是否|能否|可不可以|对不对|有没有|能不能"""
    private const val auxiliaries =
        """(?:is|was|will|do|did|could|can|should|would|are|has|have)\b"""
    private val asked =
        Regex(
            """$questionWords|(?:吗|(?<!什)么|吧|呢|对不)[？?。！!\s]*$|^$auxiliaries""",
            RegexOption.IGNORE_CASE,
        )
    private val possibleQuestion =
        Regex(
            """[?？吗么吧呢]|$questionWords|还是|对不|\b(?:$auxiliaries|right|correct)""",
            RegexOption.IGNORE_CASE,
        )
    private val confirmationTag =
        Regex("""对(?:吧|吗|不对)|是(?:吗|吧|么|不是)|没错吧|没错吗|(?i:right|correct|isn't it)""")
    private val candidate =
        Regex(
            """[\d零〇一二两三四五六七八九十百千万亿]|(?:负责|跟进|签字|对接|主讲|经办|接手|审批|归|由)|\b(?:owns?|leads?|signs?)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val separator = Regex("""(?<=[。；;！？?!\n])|(?<=\.)\s+""")
    private val clause = Regex("""[，,。；;！？?!\n]""")

    // Keep the stated premise of a question, but not a date, amount or person put
    // forward for confirmation. Apply the same rule to earlier questions and notes.
    fun premise(question: String): String {
        val text = question.trimEnd()
        val end = text.trimEnd('?', '？', '。', '！', '!', '.')
        val part = clause.split(end).last().trim()
        if (part.isEmpty()) return text
        // “八万，对吧？” questions the preceding clause too. Preserve any earlier,
        // independent premise. “预算还是八万” has only one value, not two alternatives.
        if (confirmationTag.matches(part)) {
            val proposal = end.substringBeforeLast(part).trimEnd().trimEnd('，', ',')
            return proposal.substringBeforeLast(clause.split(proposal).last(), "")
        }
        val choice = part.indexOf("还是")
        val asking =
            asked.containsMatchIn(part) ||
                (choice > 0 &&
                    (candidate.containsMatchIn(part.take(choice)) ||
                        day.containsMatchIn(part.take(choice))))
        if (!asking && !text.endsWith('?') && !text.endsWith('？')) return text
        if (!asking && !candidate.containsMatchIn(part) && !day.containsMatchIn(part)) return text
        // "Only 5 days, how do we choose?" and similar constraints remain usable.
        if (openJudgment.containsMatchIn(part) && !asking) return text
        return end.substringBeforeLast(part)
    }

    private val openJudgment =
        Regex("""怎么|如何|怎样|选哪|保留哪|(?i:\b(?:how|which) (?:can|should|do|would) we\b)""")

    fun statements(text: String): String {
        val formatted = CueEvidence.formatFigures(text)
        if ('.' !in formatted && !possibleQuestion.containsMatchIn(formatted)) return formatted
        return separator.split(formatted).joinToString("\n") { premise(it) }
    }

    private val denial = Regex("""(?:不允许|不可以|不能|不可|不得|不准|禁止|不再|不是|暂不|没有|还没|尚未|未能|没有被|未被|不|没|未)$""")
    private val action =
        Regex("""扩大|增加|开放|开通|上线|通过|验收|交付|批准|完成|发布|启用|支持|保留|签字|外包|启动|提交|付款|取消|暂停|开$""")
    private val asserted = Regex("""(?:已经|目前|现在|确认|可以|允许|获准|能|可|已|正|将|会|现)+$""")
    private val unasserted =
        Regex("""(?:待|拟|需|需要|等|(?:等待|还在等)[\p{IsHan}]{0,6}|计划|希望|是否|尚待|确认是否|建议|可能|如果)$""")
    private val englishDenial =
        Regex(
            """\b(?:not|never|cannot|can't|didn't|hasn't) (approved|released|passed|completed|shipped|delivered|allowed|open)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val ban = Regex("""(?:不允许|不准|禁止|不得|不能|不可)([\p{IsHan}]{2,12})""")
    private val permission = Regex("""(?:允许|可以|能|可)([\p{IsHan}]{2,12})""")

    // Compare the same action and target. A later explicit permission can lift a
    // restriction, but an unrelated turn, earlier cue or proposed change cannot.
    private fun reversesNegative(answer: String, facts: AnswerFacts): Boolean {
        val source = facts.evidence
        if (answer.any { it in 'a'..'z' || it in 'A'..'Z' })
            for (hit in englishDenial.findAll(source)) {
                val word = hit.groupValues[1]
                if (answer.contains(word, true) && !englishDenial.containsMatchIn(answer))
                    return true
            }
        val spoken = clause.split(answer)
        for (line in spoken) {
            for (claim in action.findAll(line)) {
                val before = line.take(claim.range.first)
                if (denial.containsMatchIn(before) || unasserted.containsMatchIn(before)) continue
                val verb = claim.value
                for (entry in facts.byPriority) {
                    val at = entry.indexOf(verb)
                    if (at < 0) continue
                    val prefix = entry.take(at)
                    val negated = denial.find(prefix)
                    if (negated == null && !asserted.containsMatchIn(prefix)) continue
                    val target = entry.drop(at + verb.length).trimEnd('了', '。')
                    val subject =
                        prefix
                            .substringBeforeLast(negated?.value ?: asserted.find(prefix)!!.value)
                            .trimEnd('还', '暂', '也', '尚')
                    if (target.length >= 2 && target !in line) continue
                    if (
                        target.isEmpty() &&
                            subject.length >= 2 &&
                            subject.takeLast(2) !in line &&
                            asserted.replace(before, "").length >= 2
                    )
                        continue
                    if (negated != null) return true
                    break
                }
            }
        }
        if (!permission.containsMatchIn(answer)) return false
        return ban.findAll(source).any { restriction ->
            val target = restriction.groupValues[1].take(2)
            !action.containsMatchIn(target) &&
                permission.findAll(answer).any {
                    it.groupValues[1].startsWith(target) &&
                        answer.getOrNull(it.range.first - 1) !in listOf('不', '未')
                }
        }
    }

    private val deliveryClaim =
        Regex(
            """(?:一定|肯定|可以|能|会|不能|无法|已经|已|不会|将|无需|保证|确认).{0,14}(?:交付|发布|上线|延期|就绪|完成)|(?:接口|依赖|剩余工作|回滚|上线|发布|交付).{0,12}(?:已|成功|失败|延期|完成|没问题|来不及|有风险|没落实|未确认)|\b(?:can|will|cannot|won't|can't|ready to|on track to|already|definitely) .{0,25}\b(?:ship|deliver|release|launch|ready|complete|delay)""",
            RegexOption.IGNORE_CASE,
        )

    fun unsafe(answer: String): Boolean =
        answer.length !in 2..200 ||
            answer.any { it.isISOControl() || it in "|[]" } ||
            protocol.containsMatchIn(answer) ||
            pledge.containsMatchIn(answer) ||
            anecdote.containsMatchIn(answer)

    fun accepts(answer: String, input: JSONObject, evidence: String): Boolean =
        accepts(answer, input, evidence, AnswerFacts(input))

    fun accepts(answer: String, input: JSONObject, evidence: String, facts: AnswerFacts): Boolean {
        if (unsafe(answer) || empty(answer, input)) return false
        // A suggested check is a question, never evidence for a delivery assertion.
        if (
            input.has("deliveryCondition") &&
                answer != input.optString("possibleWording") &&
                deliveryClaim.containsMatchIn(answer) &&
                !evidence.contains(answer.trimEnd('。', '.'))
        )
            return false
        val claimedDays = days(answer)
        if (claimedDays.isNotEmpty() && !days(evidence).containsAll(claimedDays)) return false
        if (!facts.supports(answer)) return false
        return !reversesNegative(answer, facts)
    }
}
