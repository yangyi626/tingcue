// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/**
 * Fail closed on identifiable contradictions. Never use a model cue as a source or create an answer
 * here. Leave the floor verdict and any supported rephrasing to the normal pipeline.
 */
internal object AnswerGuard {
    private val pledge =
        Regex(
            """(?:我(?:们)?(?:可以|能|一定)?|一定|绝对|肯定|^)(?:保证|承诺)(?!金|书)|我(?:们)?(?:一定|肯定|保证能)(?:会|能|在|按时|完成|交付)|\b(?:I|we) (?:guarantee|promise)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val anecdote =
        Regex("""我(?:曾经|亲身|上次|去年|以前)|\bI (?:once|personally|used to)\b""", RegexOption.IGNORE_CASE)
    private val uncertain =
        Regex(
            """没(?:有)?定|尚未|待定|待确认|未定|未确认|不确定|未明确|还没|无法确定|待核实|未指定|未安排|未落实|未知|[？?]|\b(?:unknown|unconfirmed|undecided|unspecified)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val who =
        Regex(
            """谁(?:能|来|负责|跟进|牵头|接手|主讲|开场|审批|签字|对接|处理|执行|[？?。]|$)|负责人是|由哪位|\bwho\b""",
            RegexOption.IGNORE_CASE,
        )
    private val owner =
        Regex(
            """(?:^|[，,。]|由|交给|负责人是)([\p{IsHan}]{2,4}?)(?:来)?(?:负责|跟进|牵头|接手|开场|主讲|审批|签字|对接|执行|处理)"""
        )
    private val englishOwner =
        Regex("""^([A-Z][a-z]+(?: [A-Z][a-z]+)?) (?:will|is|owns|handles|leads|takes)\b""")
    private val historical =
        Regex(
            """原来|之前|原定|原计划|改前|最初|分别|历史|对比|原先|\b(?:original|previous|before|both)\b""",
            RegexOption.IGNORE_CASE,
        )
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
                text.replace("星期", "周")
                    .replace("礼拜", "周")
                    .replace("周天", "周日")
                    .replace("这周", "本周")
        }
    }

    fun days(text: String) = day.findAll(text).map { canonicalDay(it.value) }.toSet()

    private const val number = """(?:\d+(?:\.\d+)?|[零〇一二两三四五六七八九十百千万亿]+(?:点[零一二三四五六七八九]+)?)"""
    private const val value =
        """(?:${number}月$number[日号]|$number(?:万元?|亿元?|元|人|天|周|分钟|小时|台|份|日|号|[%％])|[本这上下]?(?:周|星期|礼拜)[一二三四五六日天])"""
    private const val change = """(?:更正为|改为|改成|改到|调至|延至|延期至|推迟到|提前到|调整为|调整至|变更为)"""
    private val newValue = Regex("""$change($value)""")
    private val money = Regex("""$number(?:万元?|亿元?|元|[万亿]?(?:美元|欧元|英镑|日元|港元))""")
    private val dateAsk = Regex("""周几|星期几|何时|哪天|什么时候|几号""")
    private val budgetAsk = Regex("""预算|金额|费用|经费|成本|报价|多少钱|几万""")
    private val tentative = Regex("""如果|假如|建议|可能|暂定|考虑|能否|是否|要不要|[?？]""")
    private val proposal = Regex("""(?:吗|对吗|是吗|行吗|可以吗)[？?。！!\s]*$""")
    private val clause = Regex("""[，,。；;\n]""")
    private val negative =
        Regex(
            """(?<![非不])(?:不再|暂不|不|尚未|未)(扩大|增加|开放|上线|通过|验收|交付|批准|完成|发布|启用|支持|保留)([\p{IsHan}]{0,8})"""
        )

    // A proposed number or date in a confirmation question is not a source.
    // Retain an explicit premise before the question and keep the full prompt for routing.
    fun premise(question: String): String {
        if (!proposal.containsMatchIn(question)) return question
        val part = clause.split(question.trimEnd('。')).last()
        if (
            !money.containsMatchIn(part) &&
                !day.containsMatchIn(part) &&
                !numbers.containsMatchIn(part)
        )
            return question
        return question.substringBeforeLast(part)
    }

    private val correction = Regex("""($value)[，,\s]*(?:已|现|现在|后来)?$change($value)""")
    private val replacement = Regex("""(?:由|从)([\p{IsHan}]{2,4}?)(?:改为|换成|改成)([\p{IsHan}]{2,4})""")
    private val prohibited = Regex("""(?:不允许|不准|禁止|不得|不能|不可)([\p{IsHan}]{2,12})""")
    private val permission = Regex("""(?:允许|可以|能|可)([\p{IsHan}]{2,12})""")
    private val numbers = Regex(value)

    private fun values(text: String) =
        numbers
            .findAll(text)
            .map {
                CueEvidence.normalized(
                    it.value.replace('号', '日').replace("星期", "周").replace("礼拜", "周")
                )
            }
            .toSet()

    // A single matching correction in the last statement outranks an older
    // reference. Do not globally replace the dates of unrelated events.
    private fun superseded(previous: String, ask: String, answer: String): Boolean {
        val last = previous.trim().substringAfterLast('\n')
        if (tentative.containsMatchIn(last)) return false
        val update = newValue.findAll(last).singleOrNull() ?: return false
        val subject = clause.split(last.take(update.range.first)).last().removeSuffix("已")
        val replacement = update.groupValues[1]
        if (budgetAsk.containsMatchIn(ask) && money.matches(replacement)) {
            if (subject.isNotBlank() && !budgetAsk.containsMatchIn(subject)) return false
            return money.findAll(answer).any {
                CueEvidence.normalized(it.value) != CueEvidence.normalized(replacement)
            }
        }
        if (
            dateAsk.containsMatchIn(ask) &&
                day.matches(replacement) &&
                (subject.isBlank() ||
                    ask.contains(subject) ||
                    ask.length <= 4 && clause.split(last).size <= 2)
        ) {
            return !days(replacement).containsAll(days(answer))
        }
        return false
    }

    private fun reversesNegative(source: String, answer: String): Boolean {
        for (hit in negative.findAll(source)) {
            val (verb, target) = hit.destructured
            val assertion = verb + target
            if (assertion !in answer) continue
            val before = answer.substringBefore(assertion)
            if (
                before.endsWith("未") ||
                    before.endsWith("不") ||
                    before.endsWith("不再") ||
                    before.endsWith("待") ||
                    before.endsWith("没有") ||
                    before.endsWith("不能")
            )
                continue
            if (
                before.endsWith("已") ||
                    before.endsWith("已经") ||
                    before.endsWith("可以") ||
                    (target.length >= 2 && !uncertain.containsMatchIn(answer))
            )
                return true
        }
        return false
    }

    fun accepts(answer: String, input: JSONObject, evidence: String): Boolean {
        val question = input.optString("question")
        val previous = input.optString("previous")
        val spoken = previous + "\n" + question
        // Neither a request for a promise nor another person's story authorizes speaking as them.
        if (pledge.containsMatchIn(answer) || anecdote.containsMatchIn(answer)) return false
        if (answer.length > 200 || answer.any { it.isISOControl() || it in "|[]" }) return false
        if (!days(evidence).containsAll(days(answer))) return false
        if (reversesNegative(previous.substringAfterLast('\n'), answer)) return false
        if (previous.isBlank()) {
            val refs = input.optJSONArray("references")
            if (refs != null && refs.length() == 1) {
                val statement = refs.optJSONObject(0)?.optString("text").orEmpty()
                if (reversesNegative(statement, answer)) return false
            }
        }
        val askingOwner = who.containsMatchIn(question)
        if (askingOwner && !uncertain.containsMatchIn(answer)) {
            val facts =
                evidence.substringAfter('\n') +
                    "\n" +
                    question
                        .substringBeforeLast('？')
                        .substringBeforeLast('?')
                        .substringBeforeLast('，', "")
                        .substringBefore("谁")
            val claimed =
                owner.find(answer.removePrefix("由"))?.groupValues?.get(1)?.substringAfterLast("由")
                    ?: englishOwner.find(answer)?.groupValues?.get(1)
                    ?: answer
                        .trimEnd('。', '.')
                        .substringAfterLast("是")
                        .removePrefix("由")
                        .removeSuffix("负责")
            if (claimed.isBlank() || !facts.contains(claimed, true)) return false
            if (
                !historical.containsMatchIn(question) &&
                    replacement.findAll(spoken).any { claimed == it.groupValues[1] }
            )
                return false
        }
        if (!historical.containsMatchIn(question)) {
            if (superseded(previous, question, answer)) return false
            val claims = values(day.replace(answer) { canonicalDay(it.value) })
            if (
                claims.isNotEmpty() &&
                    correction.findAll(spoken).any {
                        val (old, new) = it.destructured
                        values(old) != values(new) && values(old).any(claims::contains)
                    }
            )
                return false
        }
        for (ban in prohibited.findAll(evidence)) {
            val action = ban.groupValues[1].take(2)
            if (
                permission.findAll(answer).any {
                    it.groupValues[1].startsWith(action) &&
                        answer.getOrNull(it.range.first - 1) !in listOf('不', '未')
                }
            )
                return false
        }
        return true
    }
}
