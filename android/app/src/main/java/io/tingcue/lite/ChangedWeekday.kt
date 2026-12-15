// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/**
 * Only direct restatements of one settled change for the same item in this turn. A proposed change,
 * another item's deadline or a question about history is not a correction.
 */
internal class ChangedWeekday private constructor(private val day: Int, private val week: Int) {
    fun answer(lang: String): String {
        val whenZh = listOf("", "本", "下")[week] + "周" + "一二三四五六日"[day]
        val whenEn =
            listOf("", "this ", "next ")[week] + english[day].replaceFirstChar { it.uppercase() }
        return if (lang == "en") "The new date is $whenEn." else "最新日期是" + whenZh + "。"
    }

    companion object {
        private val english =
            listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
        private val zh =
            Regex(
                """^([\p{IsHan}A-Za-z0-9]{2,18}?)(?:的)?(?:截止日期|截止时间|交付时间|提交时间|交期|时间)?(?:已经|已|确定|正式)?(?:改到|改为|改成|提前到|延期到|延期至|推迟到|延至|调整到|调整为|变更为)(本|这|下)?(?:周|星期|礼拜)([一二三四五六日天])(?:提交|交付|交|开会|举行|发布|上线)?了?[，,。；;](?:那|所以)?(?:现在|目前|最新)?(?:我们)?(?:的)?([\p{IsHan}A-Za-z0-9]{2,18}?)(?:的)?(?:最晚|应该|定在|改到|改为|要在|是|到底)?(?:哪天|哪一天|星期几|周几|礼拜几|何时|什么时候)(?:提交|交付|交|开会|举行|发布|上线)?(?:呢|啊|了)?[？?。]?$"""
            )
        private val en =
            Regex(
                """^(?:the )?([a-z0-9 -]{2,40}?)(?: deadline| due date)? (?:was |has been |is )?(?:moved to|rescheduled for|rescheduled to|postponed to) (this |next )?([a-z]+)[,.;] (?:so )?(?:when|what day) is (?:the )?([a-z0-9 -]{2,40}?)(?: due| scheduled)?(?: now)?\??$"""
            )
        private val uncertain =
            Regex(
                """不|没|未|别|如果|假|举例|例如|建议|考虑|可能|预计|计划要|暂|拟|提议|是否|有人说|原来|原定|听说|有望|能否|可以|要不要|还是|或者|待定|取消|据说|据传|据称|打算|想要|准备|并且|以及|(?i:\b(?:if|may|could|might|not|never|example|original|suppose|maybe|proposed|and|or)\b)"""
            )

        fun current(question: String): ChangedWeekday? {
            if (question.length !in 8..160 || uncertain.containsMatchIn(question)) return null
            val q = question.trim()
            val m =
                if (q.any { it.code in 0x4e00..0x9fff }) zh.matchEntire(q.replace(" ", ""))
                else en.matchEntire(q.lowercase())
            if (m == null) return null
            val (subject, relative, value, asked) = m.destructured
            // A shorthand subject may omit the project prefix, but never add a different one.
            val suffix = if (value.length == 1) asked else " " + asked
            if (subject != asked && !subject.endsWith(suffix)) return null
            val week =
                when (relative.trim()) {
                    "本",
                    "这",
                    "this" -> 1
                    "下",
                    "next" -> 2
                    else -> 0
                }
            val day =
                if (value.length == 1) "一二三四五六日".indexOf(value.replace('天', '日'))
                else english.indexOf(value)
            return if (day in 0..6) ChangedWeekday(day, week) else null
        }
    }
}
