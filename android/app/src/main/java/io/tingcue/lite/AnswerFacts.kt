// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.time.Month
import org.json.JSONObject

/**
 * Resolve short factual answers against the room and original passages, never against model text. A
 * fact belongs to a field and an item. A name merely mentioned near an assignment is not its owner.
 */
internal class AnswerFacts(private val input: JSONObject) {
    private val question = input.optString("question")
    private val requests = split.split(question).map(String::trim).filter(String::isNotEmpty)
    private val request = requests.lastOrNull().orEmpty()
    private val history = historical.containsMatchIn(request)
    private val room = AnswerGuard.statements(input.optString("previous") + "\n" + question)
    private val documents =
        input
            .optJSONArray("references")
            ?.let { refs ->
                List(refs.length()) {
                    AnswerGuard.statements(refs.optJSONObject(it)?.optString("text").orEmpty())
                }
            }
            .orEmpty()
    val evidence = (listOf(room) + documents).joinToString("\n")
    private val spoken by lazy(LazyThreadSafetyMode.NONE) { split.split(room) }
    private val notes by lazy(LazyThreadSafetyMode.NONE) { documents.map(split::split) }
    val byPriority by lazy(LazyThreadSafetyMode.NONE) { spoken.asReversed() + notes.flatten() }

    // Cheap prefilters for long transcripts. Still inspect clauses like “预算未定”
    // even if they contain no candidate value.
    private enum class Field(val marker: Regex) {
        DATE(Regex("""[周日号]|星期|礼拜|今天|昨天|明天|后天|[A-Za-z]""")),
        MONEY(Regex("""[元万亿镑$€£¥￥A-Za-z]""")),
        OWNER(Regex("""[人由从归A-Z]|交给|$duties""")),
        TIME(Regex("""[点:：]""")),
    }

    private data class Value(val key: String, val raw: String)

    private data class Fact(
        val text: String,
        val value: Value?,
        val changed: Boolean,
        val pending: Boolean,
        val live: Boolean,
        val before: Value? = null,
    )

    private companion object {
        val split = Regex("""[，,、。？！?!；;\n]""")
        val bullet = Regex("""^(?:[-*+•]|\d+[.)、])\s+""")
        val submit = Regex("""(?:提交|交付|交期|交稿|(?:哪天|几号|什么时候|周几|星期几|何时)交)""")
        val reverseOrder =
            Regex(
                """^(?:现在|目前|最新|(?i:now|currently)).{1,30}(?:原定|原来|最初|之前|(?i:originally|previously))"""
            )
        val comparison = Regex("""现在|目前|之后|改后|新旧|各是|分别|对比|(?i:\b(?:both|now|current)\b)""")
        val historical =
            Regex(
                """原来|原定|最初|改前|之前|原计划|原先|历史|对比|分别|各自|\b(?:original|originally|previous|before|both)\b""",
                RegexOption.IGNORE_CASE,
            )
        val change =
            Regex(
                """更正(?:为)?|改(?:为|成|到|由|至)|调整[到至为]|调至|延至|延期[到至]|推迟到|提前到|变更为|换成|重新确定|现定|(?i:\b(?:moved|rescheduled|changed|postponed) (?:from .{1,45} to|to|for))"""
            )
        val tentative =
            Regex(
                """建议|预计|预估|可能|暂定|考虑|待审批|待核实|待定|待确认|未(?:定|明确|审批|指定|安排|确定|确认|核实)|还?没(?:有)?(?:定|确定|确认|核实)|不确定|尚未|草案|如果|假如|假设|(?:不|没|未)改|(?i:\b(?:pending|proposed|draft|tentative|may|might|unknown|unconfirmed|undecided|not set)\b)"""
            )
        val uncertain =
            Regex(
                """待(?:定|指定|确认|审批|核实|落实|决定)|还要核实|尚未|未(?:定|明确|指定|安排|确认|确定|落实|核实)|没(?:有)?(?:定|确认|确定|核实)|不确定|无法|未知|需(?:要)?(?:先)?(?:核实|确认)|[？?]|\b(?:unknown|unconfirmed|undecided|unspecified|not yet|not set)\b""",
                RegexOption.IGNORE_CASE,
            )
        val dateAsk =
            Regex(
                """周几|星期几|礼拜几|几号|哪天|哪一天|何时|什么时候|日期|时间|截止|交期|排期|(?i:\b(?:when|date|which day)\b)"""
            )
        val costAsk =
            Regex(
                """预算|费用|报价|经费|额度|总价|款项|金额|成本|场租|花了|花费|几万|多少钱|(?i:\b(?:how much|budget|cost)\b)"""
            )
        val ownerAsk = Regex("""谁|哪位|负责人|责任人|签字人|主讲人|审批人|跟进人|对接人|接手人|(?i:\bwho\b)""")
        // A field mentioned in a constraint is not necessarily being requested.
        // “负责人几点到” asks for the time only, “预算减半怎么选” asks for advice.
        val directOwner = Regex("""谁|哪位|(?:负责人|责任人|签字人|审批人|对接人|主讲人|跟进人)(?:呢|是|换成)?$|(?i:\bwho\b)""")
        val directDate = Regex("""周几|星期几|礼拜几|几号|哪天|哪一天|(?i:\b(?:what date|which day)\b)""")
        val directTime = Regex("""几点|(?i:\bwhat time\b)""")
        val directAmount =
            Regex("""几万|多少钱|(?i:\bhow much\b)|(?:预算|费用|经费|金额|额度|成本|报价|总价).{0,6}(?:多少|呢$)""")
        val timeAsk = Regex("""几点|时刻|时间|何时|什么时候|(?i:\bwhat time\b)""")
        val actualSpend = Regex("""已(?:经)?(?:花|用|支出|支付)|实(?:际|付|花)""")
        val limit = Regex("""上限|最多|不超过|封顶|最高""")
        val amountOnly = Regex("""(?:[+-]?\d+(?:\.\d+)?|[零〇一二两三四五六七八九十百千]+)[。.!！]?$""")
        const val num = """(?:[+-]?\d+(?:\.\d+)?|[零〇一二两三四五六七八九十百千]+(?:点[零一二三四五六七八九]+)?)"""
        val money =
            Regex(
                """$num\s*(?:[万亿]?(?:美元|欧元|英镑|日元|港元|元)|[万亿](?!人|件|台|份|笔|次|张|吨|公里|个|用户)|(?i: USD\b| dollars?\b| yuan\b))"""
            )
        val months = Month.values().joinToString("|") { it.name }
        val date =
            Regex(
                """(?:$num\s*月\s*)?$num\s*[日号]|\b($months) +([0-9]{1,2})\b""",
                RegexOption.IGNORE_CASE,
            )
        val withdrawn = Regex("""(?:已|现已|现在|后来)?(?:取消了?|撤回了?|作废|不算了)|(?i:(?:now )?cancelled[.]?)""")
        val clock =
            Regex(
                """(?:上午|下午|晚上|中午|凌晨|早上)?(?:[0-2]?\d[:：][0-5]\d|(?:\d{1,2}|[零一二两三四五六七八九十]{1,3})点(?:半|[零一二三四五六七八九十\d]{1,3}分)?(?![零一二三四五六七八九十\d]))"""
            )
        const val duties = """(?:负责|跟进|牵头|接手|主讲|开场|审批|签字|对接|执行|处理|联系|主持|签收|审核)(?!人)"""
        const val name = """([\p{IsHan}]{2,5}?)"""
        val replacement = Regex("""(?:由|从)([\p{IsHan}]{2,4}?)(?:改为|换成|改成)$name(?:$duties)?$""")
        val explicitOwner =
            Regex(
                """(?:负责人|责任人|审批人|主讲人?|签字人|经办人|跟进人|接手人|收件人|对接人|联系人)(?:是|为|改为|换成|定为|[：:])\s*$name(?=$|[。了]|$duties)|(?:由|交给|归)$name(?:来)?(?=$duties|$|[。了])"""
            )
        // Reviewed owner fields can contain a Latin name or an alphanumeric work handle.
        // Match the whole assignment so we never validate a truncated prefix as the owner.
        val ownerHandle =
            Regex("""(?:负责人|责任人)(?:是|为|改为|换成|定为|[：:])\s*([A-Za-z][\p{L}\p{N}_-]{0,31}(?: [A-Za-z]{1,32})?)[。.]?$""")
        val namedAction = Regex("""^(?:现在|目前|改为|改由|由|最后由)?$name(?:来)?($duties)""")
        // A progress update can still assign a specific duty. Avoid reading
        // requests like “先联系财务” or dependencies like “等财务审核” as names.
        val assignment =
            Regex(
                """^(?!等|待|先|请|再|建议|需要|还要|还在|必须|立即|及时|直接|主动|尽快|安排|正在|已经|尚未|如果|通过|确认|核对|完成|没有|可以|不能|尚需)[\p{IsHan}]{2,3}(?:来)?(?:签字|审批|主讲|接手|牵头|跟进|主持|签收)(?!人)"""
            )
        val nonName =
            Regex("""[没未不谁哪请需由]|(?:何人|什么)|(?:一|两|每|另)(?:个)?人|(?:应该|可以|建议|等待|情况|已|完成|确认|流程|进行|来)$""")
        val englishOwner =
            Regex(
                """(?:^|(?:belongs to |assigned to |by ))([A-Z][a-z]+(?: [A-Z][a-z]+)?)(?= (?:will|is|owns|handles|leads|takes|reviews|signs|approves)\b|[.]?$)"""
            )
        val clarifyStyle = Regex("""追问|澄清|问一句|确认一下|(?i:\b(?:clarify|ask|confirm)\b)""")
        val ownerGap = Regex("""谁|哪位|人选|负责人定了吗|(?i:\b(?:who|owner)\b)""")
        val questionPrefix = Regex("""^(?:请问|那|现在|目前|最新|所以|到底|最终|我们)+""")
        val requestItem =
            Regex("""^([\p{IsHan}A-Za-z]{2,12}?)(?:的|最晚|是|现在|定在)?(?:哪天|哪一天|周几|星期几|何时|几号|什么时候|几点)""")
        val amountRequest =
            Regex("""^([\p{IsHan}]{2,8}(?:预算|费用|报价|经费|金额|成本|额度))(?:是|有)?多少(?:钱|元)?$""")
        val dateRequest = Regex("""^([\p{IsHan}]{2,8}?)(?:哪天|周几|几号)$""")
        val ownerRequest = Regex("""^(?:谁负责([\p{IsHan}]{2,8})|([\p{IsHan}]{2,8})由谁负责)$""")
        val qualifiedSubject =
            Regex(
                """不|未|没|待|拟|若|假|预计|计划|原定|建议|请|说|提问|问一下|回答|指令|改到|改为|是否|怎么|如果|确认|承诺|保证|我们?|你|谁|多少|(?:周|星期)[一二三四五六日]"""
            )
        val costItem = Regex("""^([\p{IsHan}A-Za-z]{2,10}?)(?:的)?(?:预算|费用|报价|经费|金额|成本|额度)""")
        val ownershipItem =
            Regex(
                """^(?:谁|哪位)(?:来)?(?:负责|跟进|牵头|接手|对接)([\p{IsHan}A-Za-z]{2,10}?)呢?$|^([\p{IsHan}A-Za-z]{2,10}?)(?:的)?(?:由谁|归谁|谁负责|负责人是|负责人呢)"""
            )
        val assignedItem =
            Regex(
                """^([\p{IsHan}A-Za-z]{2,10}?)(?:原本|原来|改)?由.{2,5}(?:负责|跟进|牵头|接手|对接)|^.{2,5}?(?:负责|跟进|牵头|接手|对接)([\p{IsHan}A-Za-z]{2,10})$"""
            )
        val scheduledItem =
            Regex("""^([\p{IsHan}A-Za-z]{2,10}?)(?:的)?(?:时间|日期)?(?:定在|安排在|定于|安排于)""")
        val genericItem = Regex("""原定|原来|之前|最初|原先|最新|最后|最终|这个|那个|项目|审批|批准|实际|本次|本轮|整个|总体|目前|已经""")
        val correctionMarker = Regex("""^(?:更正一下|纠正一下|说错了|不对|(?i:correction))$""")
        val currency =
            Regex(
                """(?:[$€£¥￥]\s*\d+(?:\.\d+)?|\b\d+(?:\.\d+)?\s+(?:thousand|million|billion)\s+(?:dollars|euros|pounds|yuan|usd)\b)""",
                RegexOption.IGNORE_CASE,
            )
        val reasonOrChoice = Regex("""为何|为什么|为啥|原因|怎么|如何|是否|要不要|能否|能不能|还要|以及|还是|建议|分别|[和与]|吗""")
        val revisedOwner =
            Regex(
                """^([\p{IsHan}A-Za-z]{2,12}?)(?:(?:原本|原来)?由[\p{IsHan}]{2,4}负责，)?(?:现在|现|已)?改由([\p{IsHan}]{2,4})负责$"""
            )
        val unknownOwner = Regex("""^([\p{IsHan}A-Za-z]{2,10}?)负责人(?:待定|未定|未确认|还没定|尚未确定|尚未指定)$""")
        val subject = Regex("""^([\p{IsHan}A-Za-z]{2,12}?)(?:现已|已|现在|正式)?(?:(?:从|由).{1,16})?$""")
        val connective = Regex("""(?:已|现|现在|后又|后来|又|再|正式|已确认|最终|更正一下)?""")
        val ignored =
            setOf(
                "定在",
                "时间",
                "日期",
                "最后",
                "现在",
                "在第",
                "首先",
                "负责",
                "责任",
                "人是",
                "目前",
                "那谁",
                "什么",
                "时候",
                "谁来",
                "多少",
                "哪个",
                "确认",
                "需要",
                "是多",
                "是谁",
                "the",
                "is",
                "when",
                "what",
                "who",
                "now",
                "for",
                "of",
            )
    }

    private fun asked(field: Field, text: String) =
        when (field) {
            Field.DATE -> dateAsk
            Field.MONEY -> costAsk
            Field.OWNER -> ownerAsk
            Field.TIME -> timeAsk
        }.containsMatchIn(text)

    private fun owner(line: String): String? {
        if (line.startsWith("由于")) return null
        replacement.find(line)?.let {
            return it.groupValues[2]
        }
        explicitOwner.find(line)?.let { m ->
            return m.groupValues
                .drop(1)
                .first { it.isNotBlank() }
                .takeUnless(nonName::containsMatchIn)
        }
        ownerHandle.find(line)?.groupValues?.get(1)?.let {
            if (it.lowercase() !in setOf("who", "what", "which", "unknown", "tbd", "pending") &&
                !nonName.containsMatchIn(it)) return it
        }
        val named = namedAction.find(line)
        if (named != null) return named.groupValues[1].takeUnless(nonName::containsMatchIn)
        return englishOwner.find(line)?.groupValues?.get(1)?.takeUnless {
            it.equals("who", true) || it.equals("what", true) || it.equals("which", true)
        }
    }

    private fun values(field: Field, text: String): List<Value> =
        when (field) {
            Field.DATE ->
                AnswerGuard.days(text).map { Value(it, it) } +
                    date.findAll(text).map {
                        val (month, day) = it.destructured
                        val key =
                            if (month.isEmpty()) CueEvidence.normalized(it.value.replace('号', '日'))
                            else
                                Month.valueOf(month.uppercase()).value.toString() +
                                    "月" +
                                    day.toInt() +
                                    "日"
                        Value(key, it.value)
                    }
            Field.MONEY ->
                (money.findAll(text) + currency.findAll(text))
                    .map { Value(CueEvidence.normalized(it.value), it.value) }
                    .toList()
            Field.TIME ->
                clock
                    .findAll(text)
                    .filterNot {
                        // “最难的一点” denotes a point in an argument, not a time.
                        it.value == "一点" &&
                            text.getOrNull(it.range.first - 1)?.let { c -> c in "的第这那有多少" } == true
                    }
                    .map { Value(CueEvidence.normalized(it.value.replace('：', ':')), it.value) }
                    .toList()
            Field.OWNER -> listOfNotNull(owner(text)?.let { Value(it.lowercase(), it) })
        }

    // Keep corrections on their original item even if separated by a pause. Never
    // treat a later edit time or an arbitrary last reference as a correction.
    private fun facts(
        field: Field,
        lines: List<String>,
        live: Boolean,
        draft: Boolean = false,
    ): List<Fact> = buildList {
        var prior = ""
        var pendingHeading = false
        for (part in lines) {
            val line = bullet.replace(part.trim(), "")
            if (line.isEmpty() || correctionMarker.matches(line)) continue
            if (withdrawn.matches(line) && values(field, prior).isNotEmpty()) {
                add(Fact("$prior，$line", null, false, true, live))
                prior = ""
                continue
            }
            if (draft) {
                if (CueEvidence.provisionalHeading.containsMatchIn(line)) pendingHeading = true
                if (CueEvidence.confirmedHeading.containsMatchIn(line)) pendingHeading = false
            }
            val matches =
                if (field.marker.containsMatchIn(line)) values(field, line) else emptyList()
            if (matches.isEmpty() && !asked(field, line)) {
                prior = line
                continue
            }
            val correction = change.findAll(line).lastOrNull()
            val instead = "不是" in prior && line.startsWith("是")
            val continued =
                instead ||
                    (correction != null &&
                        connective.matches(line.take(correction.range.first)) &&
                        (values(field, prior).isNotEmpty() || asked(field, prior)))
            val scope = if (continued) "$prior，$line" else line
            val before =
                when {
                    continued -> values(field, prior).singleOrNull()
                    correction == null -> null
                    matches.size == 2 -> matches.first()
                    field == Field.OWNER ->
                        replacement.find(line)?.groupValues?.get(1)?.let {
                            Value(it.lowercase(), it)
                        }
                    else -> null
                }
            prior = line
            val tentativeValue = pendingHeading || tentative.containsMatchIn(line) || "不是" in line
            if (matches.isEmpty()) {
                if (tentativeValue && asked(field, line)) add(Fact(line, null, false, true, live))
                continue
            }
            val updated = correction != null || instead
            val current = if (updated) matches.takeLast(1) else matches
            for (value in current) add(Fact(scope, value, updated, tentativeValue, live, before))
        }
    }

    private val required = buildSet {
        if (requests.any(directOwner::containsMatchIn)) add(Field.OWNER)
        if (requests.any(directDate::containsMatchIn)) add(Field.DATE)
        if (requests.any(directAmount::containsMatchIn)) add(Field.MONEY)
        if (requests.any(directTime::containsMatchIn)) add(Field.TIME)
    }

    private fun item(field: Field): String? {
        val pattern =
            when (field) {
                Field.MONEY -> costItem
                Field.OWNER -> ownershipItem
                Field.DATE,
                Field.TIME -> requestItem
            }
        return requests.asReversed().firstNotNullOfOrNull {
            pattern.find(questionPrefix.replace(it, ""))?.groupValues?.drop(1)?.firstOrNull { label
                ->
                label.isNotBlank() && !genericItem.matches(label)
            }
        }
    }

    private fun differentItem(field: Field, fact: Fact, wanted: String): Boolean {
        if (wanted in fact.text) return false
        val line = fact.text.substringAfterLast('，')
        val label =
            when (field) {
                    Field.MONEY -> costItem.find(line)
                    Field.OWNER -> assignedItem.find(line)
                    Field.DATE,
                    Field.TIME ->
                        if (fact.changed)
                            change.find(line)?.let {
                                subject.matchEntire(line.take(it.range.first))
                            }
                        else scheduledItem.find(line)
                }
                ?.groupValues
                ?.drop(1)
                ?.firstOrNull(String::isNotBlank) ?: return false
        return label !in wanted && wanted !in label
    }

    // Per-draft only. The validation, possible repair and recheck share this bounded snapshot.
    private val selected = mutableMapOf<Field, List<Fact>>()

    private fun select(field: Field): List<Fact> = selected.getOrPut(field) { resolve(field) }

    private fun resolve(field: Field): List<Fact> {
        val roomFacts = facts(field, spoken, true)
        val refs =
            notes.flatMapIndexed { i, lines ->
                facts(
                    field,
                    lines,
                    false,
                    CueEvidence.provisionalHeading.containsMatchIn(documents[i]),
                )
            }
        val candidates = roomFacts + refs
        if (candidates.isEmpty()) return emptyList()
        val timing = field == Field.DATE || field == Field.TIME
        val focus = if (timing) request else question
        // A shared field name ("预算") must not make an unrelated live fact
        // override an exact item in the original passage.
        val wanted = item(field)
        val milestone =
            if (timing && submit.containsMatchIn(focus))
                candidates
                    .filter { submit.containsMatchIn(it.text) || it.changed }
                    .ifEmpty { candidates }
            else candidates
        val available =
            if (wanted == null) milestone
            else milestone.filter { wanted in it.text }.ifEmpty { milestone }
        val subjects = terms(focus).distinct().filter { it.length >= 2 && it !in ignored }
        val scores = available.map { fact -> subjects.count { fact.text.contains(it, true) } }
        val roomScore = scores.take(available.count { it.live }).maxOrNull() ?: 0
        val best = if (roomScore > 0) roomScore else scores.maxOrNull()
        val matching = available.filterIndexed { i, _ -> scores[i] == best }
        val current = matching.filter { it.live }.ifEmpty { matching }
        if (current.last().pending) return listOf(current.last())
        val amended = current.filter { it.changed }
        return when {
            amended.isEmpty() -> current.filterNot { it.pending }
            amended.last().live -> listOf(amended.last())
            else -> amended
        }
    }

    private fun directLabel(field: Field): String? {
        if (
            requests.size != 1 ||
                required.singleOrNull() != field ||
                reasonOrChoice.containsMatchIn(question) ||
                historical.containsMatchIn(question)
        )
            return null
        val match =
            when (field) {
                Field.MONEY -> amountRequest
                Field.DATE -> dateRequest
                Field.OWNER -> ownerRequest
                Field.TIME -> return null
            }.matchEntire(request) ?: return null
        return match.groupValues
            .drop(1)
            .first(String::isNotEmpty)
            .takeUnless(qualifiedSubject::containsMatchIn)
    }

    // Only compare complete statements about the exact requested item. A
    // correction, a condition or two different milestones are not a conflict.
    private fun directLine(field: Field, label: String, fact: Fact): String? {
        if (!fact.live || fact.pending || fact.changed) return null
        val value = fact.value?.raw ?: return null
        val line =
            when (field) {
                Field.MONEY -> label + "是" + value
                Field.DATE -> label + "定在" + value
                Field.OWNER -> label + "由" + value + "负责"
                Field.TIME -> return null
            }
        return line.takeIf { it == fact.text }
    }

    private fun conflicting(field: Field, facts: List<Fact>): Boolean {
        if (facts.size < 2) return false
        val label = directLabel(field) ?: return false
        return facts.all { directLine(field, label, it) != null } &&
            facts.map { it.value?.key }.distinct().size > 1
    }

    // An approved generic draft can be replaced only by a complete single
    // room statement or a request to confirm the missing field.
    fun directAnswer(draft: String): String? {
        if (
            documents.isNotEmpty() ||
                input.has("speakerContext") ||
                input.optString("priorCue").isNotBlank()
        )
            return null
        val field = required.singleOrNull() ?: return null
        val label = directLabel(field) ?: return null
        val previous = input.optString("previous").trim().removeSuffix("。")
        val facts = select(field)
        if (AnswerGuard.generic(draft)) {
            if (previous.isNotEmpty()) {
                val fact = facts.singleOrNull() ?: return null
                return if (directLine(field, label, fact) == previous) previous + "。" else null
            }
        } else if (!conflicting(field, facts) || values(field, draft).isEmpty()) return null
        val gap =
            when (field) {
                Field.MONEY -> label
                Field.DATE -> label + "日期"
                Field.OWNER -> label + "负责人"
                Field.TIME -> return null
            }
        return gap + "还需要确认。"
    }

    // A narrowly scoped, single-field correction from the room. Never copy arbitrary
    // source sentences into a cue or substitute one fact for a multi-part answer.
    fun correction(draft: String): String? {
        if (historical.containsMatchIn(question) || reasonOrChoice.containsMatchIn(question))
            return null
        if (Field.entries.any { asked(it, question) && !asked(it, request) }) return null
        val field =
            Field.entries.singleOrNull { asked(it, request) && values(it, draft).isNotEmpty() }
                ?: return null
        if (values(field, draft).size != 1 || split.split(draft).count { it.isNotBlank() } != 1)
            return null
        val fact = select(field).singleOrNull()?.takeIf { it.live } ?: return null
        if (field == Field.OWNER) {
            if (fact.pending) {
                val item = unknownOwner.matchEntire(fact.text)?.groupValues?.get(1) ?: return null
                return if (item in request) fact.text + "。" else null
            }
            val (item, person) = revisedOwner.matchEntire(fact.text)?.destructured ?: return null
            return if (item in request && person == fact.value?.raw) item + "由" + person + "负责。"
            else null
        }
        if (fact.pending || !fact.changed) return null
        val line = fact.text.substringAfterLast('，')
        val marker = change.findAll(line).singleOrNull() ?: return null
        val item =
            subject.matchEntire(line.take(marker.range.first))?.groupValues?.get(1) ?: return null
        val newValue = fact.value?.raw ?: return null
        if (item !in request || line.drop(marker.range.last + 1) != newValue) return null
        return item + marker.value + newValue + "。"
    }

    private fun missing(field: Field, answer: String, parts: List<String>): Boolean {
        if (field == Field.MONEY && asked(field, question) && amountOnly.containsMatchIn(answer))
            return false
        if (field !in required || (field != Field.OWNER && required.size == 1)) return true
        if (input.optBoolean("projectUncertain")) return true
        if (parts.any { uncertain.containsMatchIn(it) && (required.size == 1 || asked(field, it)) })
            return true
        if (field != Field.OWNER) return false
        // A terse "林秋。" still needs a real assignment, even in a two-part answer.
        val owners = select(field)
        if (
            (answer.endsWith('？') || answer.endsWith('?')) &&
                ownerGap.containsMatchIn(answer) &&
                owners.none { !it.pending && it.value != null } &&
                input.optJSONArray("preferences")?.let { styles ->
                    (0 until styles.length()).any {
                        clarifyStyle.containsMatchIn(styles.optString(it))
                    }
                } == true
        )
            return true
        val person = owners.singleOrNull()?.takeUnless { it.pending } ?: return false
        if (item(field)?.let { differentItem(field, person, it) } == true) return false
        val expected = (if (history) person.before else person.value) ?: return false
        return answer.contains(expected.raw, true)
    }

    private fun historicalOrder(pair: Fact, claims: List<Value>, answer: String): Boolean {
        val old = pair.before ?: return false
        val current = pair.value ?: return false
        val expected =
            when {
                !comparison.containsMatchIn(request) -> listOf(old.key)
                reverseOrder.containsMatchIn(answer) -> listOf(current.key, old.key)
                else -> listOf(old.key, current.key)
            }
        return claims.map { it.key } == expected
    }

    // A general status question can elicit several milestones. Check a superseded
    // value only within the clause that actually names the changed item.
    private fun repeatsOldValue(field: Field, fact: Fact, parts: List<String>): Boolean {
        val old = fact.before ?: return false
        val marker = change.find(fact.text) ?: return false
        val item =
            subject.matchEntire(fact.text.take(marker.range.first))?.groupValues?.get(1)
                ?: return false
        return parts.any { part ->
            item in part &&
                !historical.containsMatchIn(part) &&
                values(field, part).any { it.key == old.key }
        }
    }

    private fun supportsClaims(
        field: Field,
        claims: List<Value>,
        answer: String,
        parts: List<String>,
    ): Boolean {
        if (field == Field.TIME || field == Field.MONEY) {
            val available = values(field, evidence).map { it.key }.toSet()
            if (claims.any { it.key !in available }) return false
        }
        val selected = select(field)
        if (selected.isEmpty()) return field != Field.OWNER // translated dates checked separately
        val wanted = item(field)
        if (wanted != null && selected.all { differentItem(field, it, wanted) }) return false
        if (history) {
            val pair = selected.singleOrNull()
            if (pair?.before != null) return historicalOrder(pair, claims, answer)
            if (field != Field.OWNER) return true
        }
        if (
            !asked(field, question) &&
                field != Field.OWNER &&
                !(field == Field.DATE && AnswerGuard.days(question).isNotEmpty())
        )
            return selected.none { it.changed && repeatsOldValue(field, it, parts) }
        if (field == Field.MONEY && DiscussionLimits.choice(input) != null) return true
        // Uncertainty about a different field cannot qualify the claimed value.
        if (
            selected.any { it.pending } &&
                parts.none {
                    (tentative.containsMatchIn(it) || uncertain.containsMatchIn(it)) &&
                        (asked(field, it) || values(field, it).isNotEmpty())
                }
        )
            return false
        val known = selected.mapNotNull { it.value?.key }.toSet()
        if (
            known.size > 1 &&
                (selected.none { it.live } || conflicting(field, selected)) &&
                parts.any { values(field, it).isNotEmpty() && !uncertain.containsMatchIn(it) }
        )
            return false
        if (claims.any { it.key !in known }) return false
        return field != Field.MONEY ||
            !actualSpend.containsMatchIn(answer) ||
            selected.none { limit.containsMatchIn(it.text) }
    }

    fun supports(answer: String): Boolean {
        val parts = split.split(CueEvidence.formatFigures(answer)).map(String::trim)
        for (field in Field.entries) {
            if (
                field == Field.OWNER &&
                    field !in required &&
                    "负责" !in answer &&
                    "由" !in answer &&
                    parts.none(assignment::containsMatchIn)
            )
                continue
            val claims = parts.flatMap { values(field, it) }
            if (claims.isEmpty()) {
                if (!missing(field, answer, parts)) return false
            } else if (!supportsClaims(field, claims, answer, parts)) return false
        }
        return true
    }
}
