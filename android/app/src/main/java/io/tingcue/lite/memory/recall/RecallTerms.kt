// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/**
 * Bilingual topic expansion over approved sentences only. A DATE can be a birthday, and an
 * AMOUNT can be an invoice: require a topic anchor in the source as well as its reviewed kind.
 * Query-only patterns express requests, never proof of what the source says.
 */
private enum class RecallTopic(val kind: FactKind, anchor: String, request: String) {
    RELEASE(
        FactKind.DATE,
        """上线|发布|发版|交付|交期|交货|投产|上市|排期|""" +
            """\b(?:go[ -]?live|launch|roll[ -]?out|release|delivery|shipping|ship date|deployment)\b""",
        """(?:哪天|何时|什么时候|几号|几时|周几|几点).{0,10}(?:发货|交付|开服)|交付期限|""" +
            """\b(?:when|what (?:day|date|time)).{0,35}\b(?:ship|deliver|deploy|launch|roll out|go live)\b""",
    ),
    BUDGET(
        FactKind.AMOUNT,
        """预算|经费|资金(?:限额|额度|上限)|(?:开支|支出|费用|成本)(?:上限|额度|限额)|""" +
            """\b(?:budget|funding|(?:spending|cost|expense) (?:cap|limit|ceiling)|allocated funds)\b""",
        """(?:能|可|允许|最多|上限).{0,5}(?:花|支出|投入|开销|动用)\s*(?:多少(?!\s*(?:时间|天|周|个月|小时|分钟|精力|人力))|几万|几元)|""" +
            """(?:多少|多少笔)(?:资金|经费)(?:可用|可支配)|""" +
            """\bhow much (?:money )?(?:can|may|could|are).{0,24}\b(?:spend|allocate|invest)\b|""" +
            """\b(?:available funds|funds available|spending allowance)\b""",
    ),
    OWNER(
        FactKind.OWNER,
        """负责人|责任人|牵头|主导|接手|跟进人|对接人|由.{1,12}负责|""" +
            """\b(?:owner|in charge|responsible|accountable|project lead|point of contact|assignee)\b""",
        """(?:谁|哪位).{0,8}(?:负责|跟进|带队|接手|对接|统筹|推进|管理)|归谁管|""" +
            """\bwho(?:'s| is)? (?:owns?|leads?|leading|handling|taking (?:over|the lead)|runs?)\b""",
    ),
    APPROVAL(
        FactKind.DECISION,
        """审批|审核|获批|批复|批准|核准|审议|过审|签批|""" +
            """\b(?:approval|approved|rejected|signed off|sign[ -]?off|authori[sz]ed)\b""",
        """批(?:了|下来|完)|(?:^|方案|申请|提案|流程|立项)(?:已经|是否|有没有)?通过(?:了|没|吗)|""" +
            """\b(?:green[ -]?light|cleared for release)\b""",
    );

    private val evidence = Regex(anchor)
    private val question = Regex(request)

    fun grounded(text: String) = evidence.containsMatchIn(text)

    fun requested(text: String) = grounded(text) || question.containsMatchIn(text)

    // Keep an explicit subject next to the topic. A topic match on its own cannot
    // turn the travel budget into a source for the marketing budget.
    fun subject(text: String, project: String): String? {
        val match = evidence.find(text) ?: return null
        val prefix = text.take(match.range.first).trimEnd()
        val han = hanPrefix.find(prefix)?.value
        if (han != null) {
            val name = han.replace(leading, "").removePrefix(project)
                .replace(leading, "").replace(trailing, "")
            return name.takeIf { it.length >= 2 && intent(it) == null }
        }
        val before = englishPrefix.find(prefix)?.value
        val after = englishSuffix.find(text.substring(match.range.last + 1))?.groupValues?.get(1)
        return listOfNotNull(after, before).firstOrNull {
            it != project && it !in stopWords && it !in generic && intent(it) == null
        }
    }

    companion object {
        private val hanPrefix = Regex("""\p{IsHan}+$""")
        private val leading = Regex("""^(?:请问|请确认|告诉我|本次|我们|这个|最新|目前|当前|预计|项目|的)+""")
        private val trailing = Regex("""(?:项目|的|预计|什么时候|何时|几时|几点|哪天|谁来|谁|哪位(?:同事)?|是否|已经|要|会|能|由)+$""")
        private val englishPrefix = Regex("""[a-z]+$""")
        private val englishSuffix = Regex("""^\s+(?:for|of)\s+(?:the\s+)?([a-z]+)\b""")
        private val generic = setOf("available", "total", "current", "planned", "expected", "please",
            "new", "any", "an", "scheduled", "update", "team", "get", "been")

        fun intent(text: String): RecallTopic? {
            // Role questions often name another topic as their object ("who owns the budget?").
            if (OWNER.requested(text)) return OWNER
            if (APPROVAL.requested(text)) return APPROVAL
            if (BUDGET.requested(text)) return BUDGET
            if (RELEASE.requested(text)) return RELEASE
            return null
        }
    }
}

private val stopWords = setOf(
    "a", "an", "the", "of", "for", "to", "by", "on", "in", "at", "and", "or", "with", "from",
    "i", "you", "it", "we", "this", "that", "our", "my", "your", "what", "who", "when", "where",
    "why", "which", "how", "much", "is", "are", "was", "were", "will", "would", "can", "could",
    "has", "have", "been", "be", "do", "does", "did", "s", "project", "status", "date", "latest",
    "什么", "多少", "怎么", "时候", "是谁", "的是", "是什", "项目", "本次", "我们", "最新", "状态", "日期",
)

internal class RecallTerms private constructor(
    private val words: Set<String>,
    private val topic: RecallTopic?,
    private val text: String,
    private val subject: String? = null,
) {
    fun score(query: RecallTerms): Int {
        if (query.topic != null && topic != query.topic) return 0
        val subject = query.subject
        if (subject != null && (if (subject.first() in 'a'..'z') subject !in words else subject !in text))
            return 0
        val literal = query.words.count(words::contains)
        return literal + if (query.topic != null) 1 else 0
    }

    companion object {
        private fun keywords(text: String) = terms(text).toSet() - stopWords

        fun evidence(sentence: String, kind: FactKind): RecallTerms {
            val text = sentence.lowercase()
            val topic = RecallTopic.entries.firstOrNull { it.kind == kind && it.grounded(text) }
            return RecallTerms(keywords(text), topic, text)
        }

        fun factQuery(query: String) = RecallTopic.intent(query.lowercase()) != null

        fun query(query: String, project: String): RecallTerms {
            val text = query.lowercase().replace('’', '\'')
            val topic = RecallTopic.intent(text)
            val name = project.lowercase()
            val words = keywords(if (name.isEmpty()) text else text.replace(name, " "))
            return RecallTerms(words, topic, text, topic?.subject(text, name))
        }
    }
}
