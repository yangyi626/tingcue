// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** A constraint can disqualify a draft. Only the separate turn decision authorizes speech. */
internal object DiscussionLimits {
    private const val ballot =
        """(?:投票|举手表决|举手决定|票决|票选|表决|多数票|得票|按票数|少数服从多数|多数决|\b(?:vot(?:e|es|ing)|ballots?|show of hands|majority rule)\b)"""
    private val forbidden =
        Regex(
            """(?:不(?:能|许|可|准|要|用|允许|可以|再)|不得|禁止|严禁|别|避免|取消|无需|排除|不靠|不)(?:再|用|进行|通过|采用|靠|大家|任何形式的|匿名|公开|直接|小组){0,3}\s*$ballot|$ballot(?:被|已经被|已被|是)?(?:禁止|否决|排除|取消|不允许|行不通)|\b(?:no|without|cannot|can['’]t|must not|do not|don['’]t|should not|avoid|ban|banned|not allowed to|not permitted to|instead of)\s+(?:(?:a|the|another|use|take|taking|secret|majority|to|by|on|rely|relying)\s+){0,4}$ballot|$ballot\s+(?:(?:is|are|was|has been)\s+)?(?:banned|forbidden|prohibited|not allowed|ruled out|off the table|not permitted)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val allowed =
        Regex(
            """(?:现在|这次|本轮|改为|已|重新)(?:已经|重新)?(?:可以|允许|恢复|准许)(?:进行)?(?:投票|表决)|(?:投票|表决)限制已取消|\b(?:voting is now allowed|we can now vote|we may now vote|the voting ban has been lifted)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val vote = Regex(ballot, RegexOption.IGNORE_CASE)
    private val doubleNegative = Regex("""(?:不是不(?:能|可以)|不得不|并非不能|不禁止|并不禁止)$ballot""")
    private val question =
        Regex(
            """(?:吗|能否|是否|要不要)(?:投票|表决)?[?？]?$|^(?:can|could|may|should) we\b""",
            RegexOption.IGNORE_CASE,
        )

    // A question about permission is not a change of procedure.
    private fun decision(text: String): Boolean? {
        if (!vote.containsMatchIn(text)) return null
        var ban: Boolean? = null
        for (part in text.split('。', '，', ',', ';', '；', '\n', '!', '！', '.')) {
            val words = part.trim()
            if (question.containsMatchIn(words) || doubleNegative.containsMatchIn(words)) continue
            if (forbidden.containsMatchIn(words)) ban = true
            else if (allowed.containsMatchIn(words) && !words.endsWith("?") && !words.endsWith("？"))
                ban = false
        }
        return ban
    }

    fun voteBanned(input: JSONObject): Boolean {
        decision(input.optString("question"))?.let {
            return it
        }
        decision(input.optString("previous"))?.let {
            return it
        }
        val refs = input.optJSONArray("references") ?: return false
        for (i in 0 until refs.length()) {
            val text = refs.optJSONObject(i)?.optString("text") ?: continue
            if (decision(text) == true) return true
        }
        return false
    }

    fun suggestsVote(sentence: String): Boolean =
        vote.containsMatchIn(sentence) &&
            (doubleNegative.containsMatchIn(sentence) ||
                vote.containsMatchIn(forbidden.replace(sentence, " ")))

    private const val zhMeasure =
        """([1-9]\d{0,5}|[一二两三四五六七八九]?十[一二三四五六七八九]?|[一二两三四五六七八九])(天|周|小时|分钟|万元|元)"""
    private const val zhOption = """方案([甲乙丙丁ABCD])(?:需要|需|要|用时|耗时|花费|报价|耗资)$zhMeasure"""
    private val zh =
        Regex(
            """^$zhOption[，,。；;]$zhOption[，,。；;](?:我们|本次|项目)?(?:的)?(预算|时间|工期)?(?:只有|只剩|仅有|最多|不超过|上限为|上限是)$zhMeasure[，,。；;]?(?:我们|大家)?(?:应该|该|要|能|可以)?选(?:择)?(?:哪个|哪一个|哪种)(?:方案)?[？?。]?$"""
        )
    private const val enMeasure = """([1-9]\d{0,5}) (days?|weeks?|hours?|minutes?|dollars?|yuan)"""
    private const val enOption = """(?:plan|option) ([a-d]) (takes|needs|costs) $enMeasure"""
    private val en =
        Regex(
            """^$enOption[,.;] $enOption[,.;] (?:we have only|we only have|our limit is|we have at most) $enMeasure[,.;] (?:which|what) (?:option|plan|one) (?:should|can|do) we (?:choose|pick|select)\??$""",
            RegexOption.IGNORE_CASE,
        )

    private fun amount(raw: String): Int {
        raw.toIntOrNull()?.let {
            return it
        }
        val s = raw.replace('两', '二')
        fun digit(c: Char) = "零一二三四五六七八九".indexOf(c)
        if ('十' !in s) return digit(s.first())
        val tens = if (s.startsWith('十')) 1 else digit(s.first())
        return tens * 10 + if (s.endsWith('十')) 0 else digit(s.last())
    }

    private data class Measure(val count: Int, val unit: String) {
        val value
            get() =
                when (unit) {
                    "周",
                    "week" -> count * 7L
                    "万元" -> count * 10000L
                    else -> count.toLong()
                }

        val family
            get() =
                when (unit) {
                    "周",
                    "week",
                    "天" -> "day"
                    "元",
                    "万元" -> "yuan"
                    else -> unit
                }

        val money
            get() = family in setOf("yuan", "dollar")

        fun display(en: Boolean) =
            if (en) "$count $unit" + (if (count == 1 || unit == "yuan") "" else "s")
            else "$count$unit"
    }

    internal data class Choice(
        val selected: String,
        val rejected: String,
        val answer: String,
        val language: String,
        private val quantity: Long,
        private val unitFamily: String,
    ) {
        fun contradicts(text: String): Boolean {
            val label = Regex.escape(rejected)
            val choice =
                Regex(
                    """(?<![不别])(?:选(?:择)?|采用|推荐|建议|优先|保留|支持|用)(?:方案)?\s*$label(?![A-Za-z])|^(?:方案)?$label(?:方案)?(?:更合适|可行|能完成|能赶上|符合|[，,。！]|$)|\b(?:choose|recommend|pick|use|select|go with|prefer) (?:plan |option )?$label\b|^(?:plan |option )?$label(?: fits| works| is feasible|[.,!]|$)""",
                    RegexOption.IGNORE_CASE,
                )
            val affirmative =
                Regex(
                        """(?:别|不|不要|不该|不应|不能|不用|无需|排除)(?:再)?(?:选(?:择)?|采用|推荐|建议|优先|保留|支持|用)(?:方案)?\s*$label|\b(?:do not|don't|shouldn't|should not|cannot|can't|never) (?:choose|recommend|pick|use|select|go with|prefer) (?:plan |option )?$label\b""",
                        RegexOption.IGNORE_CASE,
                    )
                    .replace(text.trim(), " ")
            if (choice.containsMatchIn(affirmative)) return true
            // Only compare a quantity attached directly to the chosen label.
            // "B fits the four-day limit" does not claim B takes four days.
            val winner = Regex.escape(selected)
            val attached =
                if (language == "zh")
                    Regex(
                        """(?:方案)?$winner(?:方案)?[，,。]?(?:因为)?(?:它)?(?:只)?(?:需(?:要)?|要|用时|耗时|花费|报价|耗资)$zhMeasure""",
                        RegexOption.IGNORE_CASE,
                    )
                else
                    Regex(
                        """\b$winner[,.;]? (?:because |as |since )?(?:it |which )?(?:only )?(?:takes|needs|costs) $enMeasure\b""",
                        RegexOption.IGNORE_CASE,
                    )
            return attached.findAll(text).any { match ->
                val stated =
                    Measure(
                        amount(match.groupValues[1]),
                        match.groupValues[2].lowercase().removeSuffix("s"),
                    )
                stated.family != unitFamily || stated.value != quantity
            }
        }
    }

    // Only a self-contained, two-option question with one stated upper bound.
    // No conversion across currencies, workdays, calendar months or hours.
    fun choice(input: JSONObject): Choice? {
        if (
            input.optString("scene") != "discussion" ||
                input.optBoolean("projectUncertain") ||
                input.has("leadIn")
        )
            return null
        val words = input.optString("question").trim()
        if (words.length !in 10..200) return null
        val english = !words.contains("方案")
        val parts =
            (if (english) en.matchEntire(words) else zh.matchEntire(words.replace(" ", "")))
                ?.groupValues ?: return null
        fun value(i: Int) = Measure(amount(parts[i]), parts[i + 1].lowercase().removeSuffix("s"))
        val a = parts[1].uppercase()
        val b = parts[if (english) 5 else 4].uppercase()
        if (a == b) return null
        val x = value(if (english) 3 else 2)
        val y = value(if (english) 7 else 5)
        val limit = value(if (english) 9 else 8)
        if (x.family != y.family || y.family != limit.family) return null
        if (english) {
            if (listOf(parts[2], parts[6]).any { it.equals("costs", true) != limit.money })
                return null
        } else if (parts[7].isNotEmpty() && (parts[7] == "预算") != limit.money) return null
        val first = x.value <= limit.value
        if (first == (y.value <= limit.value)) return null
        val key = if (first) a else b
        val chosen = if (first) x else y
        val cost = chosen.display(english)
        val cap = limit.display(english)
        val sentence =
            when {
                english && limit.money ->
                    "Choose option $key because it costs $cost, within our budget of $cap."
                english -> "Choose option $key because it takes $cost, within our limit of $cap."
                limit.money -> "选方案$key，花费$cost，不超${cap}的预算。"
                else -> "选方案$key，需要$cost，能在${cap}内完成。"
            }
        return Choice(
            key,
            if (first) b else a,
            sentence,
            if (english) "en" else "zh",
            chosen.value,
            chosen.family,
        )
    }
}
