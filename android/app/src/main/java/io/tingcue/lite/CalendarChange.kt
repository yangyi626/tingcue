// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

/** A single explicit month/day replacement. Never infer the event date from a file timestamp. */
internal class CalendarChange private constructor(val sourceIndex: Int, private val current: Day) {
    private data class Day(val month: Int, val day: Int)

    fun answer(lang: String) =
        if (lang == "en") "The new date is " + months[current.month - 1] + " " + current.day + "."
        else "最新日期是" + current.month + "月" + current.day + "日。"

    fun contradicts(text: String): Boolean {
        val hits = dates(text)
        return hits.any { it != current }
    }

    companion object {
        private val months =
            listOf(
                "January",
                "February",
                "March",
                "April",
                "May",
                "June",
                "July",
                "August",
                "September",
                "October",
                "November",
                "December",
            )
        private val days = listOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        private const val number = """(?:[0-9]{1,2}|[一二三四五六七八九十]{1,3})"""
        private const val zhDate = """$number\s*月\s*$number\s*[日号]"""
        private val enDate = "(?:" + months.joinToString("|") + ") +[0-9]{1,2}"
        private val calendar =
            Regex(
                """(?<![0-9一二三四五六七八九十])($number)\s*月\s*($number)\s*[日号]|\b(${months.joinToString("|")}) +([0-9]{1,2})\b""",
                RegexOption.IGNORE_CASE,
            )
        private val zhAsk =
            Regex(
                """^([\p{IsHan}a-zA-Z0-9]{2,24}?)(?:现在|目前|最新|最终)?(?:的日期|日期|时间)?(?:定在|改到|是|安排在)?(?:哪天|哪一天|几号|什么时候)[？?。]?$"""
            )
        private val enAsk =
            Regex(
                """^(?:when is|what is the date of) (?:the )?([a-z0-9 -]{2,45}?)(?: now)?[?]?$""",
                RegexOption.IGNORE_CASE,
            )
        private val historic =
            Regex(
                """原来|之前|原定|原计划|曾经|分别|历史|如果|假设|打算|有人说|建议|取消|是否|可能|待定|暂定|未确认|改期前|\b(?:previous|original|originally|proposed|pending|cancelled|tentative|if|maybe|before)\b""",
                RegexOption.IGNORE_CASE,
            )

        private fun value(s: String): Int {
            s.toIntOrNull()?.let {
                return it
            }
            val digit = "零一二三四五六七八九"
            if (s.length == 1 && s != "十") return digit.indexOf(s)
            if (!Regex("[一二三]?十[一二三四五六七八九]?").matches(s)) return -1
            val a = if (s.startsWith("十")) 1 else digit.indexOf(s.first())
            val b = if (s.endsWith("十")) 0 else digit.indexOf(s.last())
            return 10 * a + b
        }

        private fun dates(text: String) =
            calendar
                .findAll(text)
                .map {
                    val (m, d, name, day) = it.destructured
                    if (m.isNotEmpty()) Day(value(m), value(d))
                    else Day(1 + months.indexOfFirst { it.equals(name, true) }, day.toInt())
                }
                .toList()

        // "1日" alone does not support "5月1日". Keep month and day together,
        // even when the source and reply use different languages.
        fun withoutDates(text: String) = calendar.replace(text, " ")

        fun datesSupported(sentence: String, source: String): Boolean {
            val claimed = dates(sentence)
            if (claimed.isEmpty()) return true
            val known = dates(source)
            return claimed.all {
                it in known && it.month in 1..12 && it.day in 1..days[it.month - 1]
            }
        }

        fun sources(input: JSONObject, refs: List<Source>): List<Source> {
            val amendment = find(input) ?: return refs
            val source = refs.getOrNull(amendment.sourceIndex) ?: return refs
            input.put("references", jsonList(listOf(source.json())))
            input.put("priorCue", "")
            return listOf(source)
        }

        fun find(input: JSONObject): CalendarChange? {
            if (
                input.optBoolean("projectUncertain") ||
                    input.optString("previous").isNotBlank() ||
                    input.optString("leadIn").isNotBlank()
            )
                return null
            val refs = input.optJSONArray("references") ?: return null
            if (refs.length() !in 1..3) return null
            val q = input.optString("question").trim()
            if (q.length !in 4..96 || historic.containsMatchIn(q)) return null
            if (
                !q.contains("哪") &&
                    !q.contains("几号") &&
                    !q.contains("什么时候") &&
                    !q.startsWith("when ", true) &&
                    !q.startsWith("what ", true)
            )
                return null
            val zh = zhAsk.matchEntire(q)
            val subject = (zh ?: enAsk.matchEntire(q))?.groupValues?.get(1) ?: return null
            val item = Regex.escape(subject)
            val change =
                if (zh != null)
                    Regex(
                        """^$item(?:的日期|日期|时间)?(?:已|已经|正式|确定)?(?:由|从)$zhDate(?:改到|改为|提前到|推迟到|调整至|延期至)$zhDate[。.]?$"""
                    )
                else
                    Regex(
                        """^(?:the )?$item (?:was|has been) (?:moved|rescheduled) from $enDate to $enDate[.]?$""",
                        RegexOption.IGNORE_CASE,
                    )
            val schedule =
                if (zh != null) Regex("""^$item(?:的日期|日期|时间)?(?:安排在|定在|是|为)$zhDate[。.]?$""")
                else
                    Regex(
                        """^(?:the )?$item (?:is|was) (?:scheduled )?(?:on |for )?$enDate[.]?$""",
                        RegexOption.IGNORE_CASE,
                    )
            val rows = (0 until refs.length()).map { refs.optJSONObject(it) ?: return null }
            val scope =
                rows.map { it.optString("project") }.distinct().singleOrNull() ?: return null
            val topic = input.optString("topic").trim()
            if (scope.isBlank() || (topic.isNotEmpty() && !topic.equals(scope, true))) return null
            val index =
                rows.indices.singleOrNull { change.matches(rows[it].optString("text").trim()) }
                    ?: return null
            val row = rows[index]
            val pair = dates(row.optString("text"))
            if (
                pair.size != 2 ||
                    pair[0] == pair[1] ||
                    pair.any { it.month !in 1..12 || it.day !in 1..days[it.month - 1] }
            )
                return null
            for (other in rows) {
                if (other === row) continue
                val text = other.optString("text").trim()
                // Require agreement about the original schedule AND an explicit
                // correction. Editing a note later is not itself a correction.
                if (
                    !schedule.matches(text) ||
                        dates(text).singleOrNull() != pair[0] ||
                        other.optLong("updated") >= row.optLong("updated")
                )
                    return null
            }
            return CalendarChange(index, pair[1])
        }
    }
}
