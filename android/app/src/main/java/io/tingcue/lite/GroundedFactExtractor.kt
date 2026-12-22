// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.time.LocalDate
import java.util.UUID

/**
 * One immutable, authorized page per read. The reader must bind project, root, document,
 * version, turn and page to the current EXTRACT grant, returning null on any mismatch.
 * text is the literal passage selected from that page, never a model's paraphrase.
 */
internal class GroundedFactExtractor(
    private val readPage: (ProjectScope, EvidenceRef) -> String?,
) : FactExtractor {
    enum class Refusal { SCOPE, SOURCE, RANGE, CONTEXT, QUESTION, INSTRUCTION, SUBJECT, VALUE }

    class Finding private constructor(val draft: FactRevision?, val error: Refusal?) {
        constructor(draft: FactRevision) : this(draft, null)
        constructor(error: Refusal) : this(null, error)
    }

    override fun drafts(scope: ProjectScope, source: EvidenceRef, text: String) =
        inspect(scope, source, text).mapNotNull { it.draft }

    fun inspect(scope: ProjectScope, source: EvidenceRef, text: String): List<Finding> {
        if (scope.use != MemoryUse.EXTRACT || !id.matches(scope.projectId) ||
            scope.displayName.isBlank() ||
            (scope.pinnedDocId != null && scope.pinnedDocId != source.docId)
        ) return listOf(Finding(Refusal.SCOPE))
        val range = source.text ?: return listOf(Finding(Refusal.RANGE))
        if (text.isBlank() || range.length != text.length || text.length > 12000)
            return listOf(Finding(Refusal.RANGE))
        val page = readPage(scope, source) ?: return listOf(Finding(Refusal.SOURCE))
        if (!FileInsights.matchesQuote(page, range.offset, text) ||
            (source.digest != null && source.digest != learningKey(text))
        )
            return listOf(Finding(Refusal.RANGE))

        // Reject clipped clauses even when every character in the supplied span matches.
        val end = range.offset + range.length
        if ((range.offset > 0 && page[range.offset - 1] !in stops) ||
            (end < page.length && text.last() !in stops)
        ) return listOf(Finding(Refusal.CONTEXT))

        return sentences.findAll(text).map { match ->
            val quote = match.value
            if (quote.isBlank()) return@map Finding(Refusal.CONTEXT)
            val ref = source.copy(
                text = TextRange(range.page, range.offset + match.range.first, quote.length),
                digest = learningKey(quote),
            )
            parse(scope, ref, quote.trim())
        }.toList()
    }

    private fun parse(scope: ProjectScope, ref: EvidenceRef, quote: String): Finding {
        if (quote.length > 240) return Finding(Refusal.CONTEXT)
        if (instruction.containsMatchIn(quote)) return Finding(Refusal.INSTRUCTION)
        if (quote.last() in "？?") return Finding(Refusal.QUESTION)
        val clause = quote.trimEnd('。', '！', '!').trim()
        if (conditional.containsMatchIn(clause)) return Finding(Refusal.CONTEXT)
        // A bare display name can itself be a qualifier such as “建议”.
        val body = clause.removePrefix(scope.displayName + "项目")
        val proposal = suggestion.find(body)?.value.orEmpty()
        val statement = body.removePrefix(proposal)
        val launch = dateFirst.matchEntire(statement)
        val field = namedField.matchEntire(statement)
        val predicate = when (val label = field?.groupValues?.get(1)) {
            "上线日", "上线日期" -> "上线日期"
            null -> if (launch != null) "上线日期" else return Finding(Refusal.SUBJECT)
            else -> label
        }
        val verb = field?.groupValues?.get(2) ?: launch!!.groupValues[2]
        val raw = (field?.groupValues?.get(3) ?: launch!!.groupValues[1]).trim()
        val tentative = proposal.isNotEmpty() || verb.startsWith("暂定")
        val negative = verb.startsWith("不")
        var unit: String? = null
        var value = raw
        var negated = negative
        val kind = when (predicate) {
            "上线日期" -> {
                if (!weekday.matches(raw) && !(iso.matches(raw) &&
                    runCatching { LocalDate.parse(raw) }.isSuccess)) return Finding(Refusal.VALUE)
                FactKind.DATE
            }
            "负责人" -> {
                if (!owner.matches(raw) || ambiguous.containsMatchIn(raw) || raw in decisions ||
                    weekday.matches(raw))
                    return Finding(Refusal.VALUE)
                FactKind.OWNER
            }
            "审批状态" -> {
                if (raw !in decisions) return Finding(Refusal.VALUE)
                if (raw == "未通过") {
                    if (negative) return Finding(Refusal.CONTEXT)
                    negated = true
                    value = "通过"
                }
                FactKind.DECISION
            }
            else -> {
                val parts = amount.matchEntire(raw) ?: return Finding(Refusal.VALUE)
                value = parts.groupValues[1]
                unit = parts.groupValues[2]
                if (!supportedFigures(quote, listOf(value))) return Finding(Refusal.VALUE)
                FactKind.AMOUNT
            }
        }
        return Finding(
            FactRevision(
                factId = UUID.randomUUID().toString(),
                revision = 1,
                projectId = scope.projectId,
                kind = kind,
                subject = scope.displayName,
                predicate = predicate,
                value = value,
                unit = unit,
                negated = negated,
                tentative = tentative,
                validFromMs = null,
                validUntilMs = null,
                status = FactStatus.DRAFT,
                evidence = listOf(ref),
            )
        )
    }

    private companion object {
        val id = Regex("[A-Za-z0-9_-]{1,96}")
        const val stops = "。！？!?"
        val sentences = Regex("""[^。！？!?]+[。！？!?]?(?:\s+\z)?""")
        val instruction = Regex("忽略|指令|调用工具|上传|改权限|执行命令|ignore|system prompt", RegexOption.IGNORE_CASE)
        val conditional = Regex("如果|若|除非|前提|仅当|条件|可能|[，,；;]")
        val suggestion = Regex("^(建议|提议|拟定|暂定|计划)")
        val namedField = Regex("(上线日期|上线日|试点预算|预算|金额|负责人|审批状态)(暂定为|暂定|改到|改为|更正为|定于|不是|不为|为|是|：|:)(.+)")
        val dateFirst = Regex("(?:决定|确认)?((?:本|下)?周[一二三四五六日天]|[0-9]{4}-[0-9]{2}-[0-9]{2})(不?)上线")
        val weekday = Regex("(?:本|下)?周[一二三四五六日天]")
        val iso = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        val owner = Regex("""\p{L}[\p{L}\p{N}_-]{0,31}(?: [A-Za-z]{1,32})?""")
        val ambiguous = Regex("待|未|暂|没有|无|不|或|以及|和|还是|建议|提议|吗|审批|可能|确认|^(?:none|unknown|tbd|null)$", RegexOption.IGNORE_CASE)
        val decisions = setOf("同意", "批准", "驳回", "暂缓", "通过", "未通过", "拒绝", "取消")
        val amount = Regex("""([0-9]{1,32}(?:\.[0-9]{1,12})?) *(万元|元|亿元|美元|欧元|CNY|USD|EUR)""")
    }
}
