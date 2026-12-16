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
            """谁(?:来|负责|跟进|牵头|接手|主讲|开场|审批|签字|对接|处理|执行|[？?。]|$)|负责人是|由哪位|\bwho\b""",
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

    private fun days(text: String) =
        day.findAll(text)
            .map {
                it.value
                    .lowercase()
                    .replace("星期", "周")
                    .replace("礼拜", "周")
                    .replace("周天", "周日")
                    .replace("这周", "本周")
            }
            .toSet()

    private const val number = """[\d零〇一二两三四五六七八九十百千万亿.]+"""
    private const val value =
        """(?:${number}月$number[日号]|$number(?:万元?|亿元?|元|人|天|周|分钟|小时|台|份|日|号|[%％])|[本这上下]?(?:周|星期|礼拜)[一二三四五六日天])"""
    private val correction =
        Regex("""($value)[，,\s]*(?:已|现|现在|后来)?(?:改为|改成|改到|延至|延期至|推迟到|提前到|调整为|调整至|变更为)($value)""")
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

    fun accepts(answer: String, input: JSONObject, evidence: String): Boolean {
        val question = input.optString("question")
        val previous = input.optString("previous")
        val spoken = previous + "\n" + question
        // Neither a request for a promise nor another person's story authorizes speaking as them.
        if (pledge.containsMatchIn(answer) || anecdote.containsMatchIn(answer)) return false
        if (answer.length > 200 || answer.any { it.isISOControl() || it in "|[]" }) return false
        if (!days(evidence).containsAll(days(answer))) return false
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
            val claims = values(answer)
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
