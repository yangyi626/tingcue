// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.UUID

// A summary has no reliable speaker label. Only extract first-person promises from room turns.
private val firstPerson = Regex("""^(?:我(?!们)|I(?:\b|['’]))""", RegexOption.IGNORE_CASE)

internal fun personalChecklist(text: String) =
    firstPerson.containsMatchIn(text.trimStart(' ', '"', '“', '「', '‘', '*'))

private val action =
    Regex(
        """^我(?:会|来|负责|打算|将|今天|明天|后天|本周|下周|周[一二三四五六日天])(?:[一二三四五六日天]|今天|明天|后天|(?:本|下)?周[一二三四五六日天]|上午|下午|中午|晚上|早上|之前|前|会|负责|来|先|再|尽快|按时|统一|\s|[，,]|\d{1,2}点){0,8}(?:补|发(?!票|现|言)|交(?!通)|写|整理|核对|核实|复核|确认|联[络系]|跟进|更新|修改|修复|安排|提供|完成|落实|准备|同步|回复|汇报|推进|处理|做|给|协调|通知|对接|检查|评估|列出|执行|提交|收集|测试|发布|分享|签署|支付|交付|上传|review)[^？?！!。]{1,100}[。.]?$|^I(?:['’]ll| will) (?:send|submit|check|review|finish|prepare|follow up|share|update|schedule|deliver|write|confirm|organize|contact|call|fix|provide|complete|draft|take care of|handle|arrange|test|publish|upload|report|coordinate|collect|supply) [^?.!]{1,170}[.]?$""",
        RegexOption.IGNORE_CASE,
    )
private val excluded =
    Regex(
        """不|没|吗|呢|如果|可能|也许|希望|习惯|假如|比如|转述|原话|转告|[“”「」"]|别记|撤回|已经|过了|算了|再说|看情况|\b(?:not|unless|if|maybe|quote|prefer|perhaps|might)\b""",
        RegexOption.IGNORE_CASE,
    )
private val relativeDay =
    Regex(
        """今天|明天|后天|(?:本|下)?周[一二三四五六日天]|\b(?:today|tomorrow|(?:this |next )?(?:mon|tues|wednes|thurs|fri|satur|sun)day)\b""",
        RegexOption.IGNORE_CASE,
    )
private val ambiguous =
    Regex(
        """或|\d+\s*(?:月|日|号|[./-]\d)|\b(?:or|next|day after tomorrow)\b""",
        RegexOption.IGNORE_CASE,
    )

private fun dueDate(text: String, meetingDate: LocalDate): String {
    if (ambiguous.containsMatchIn(text)) return ""
    val day = relativeDay.findAll(text).singleOrNull()?.value?.lowercase() ?: return ""
    return when (day) {
        "今天",
        "today" -> meetingDate
        "明天",
        "tomorrow" -> meetingDate.plusDays(1)
        "后天" -> meetingDate.plusDays(2)
        else -> {
            val index =
                if ('周' in day) "一二三四五六日天".indexOf(day.last()).coerceAtMost(6)
                else DayOfWeek.valueOf(day.substringAfter(' ').uppercase()).ordinal
            val date =
                meetingDate
                    .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .plusDays(index.toLong() + if (day.startsWith("下周")) 7 else 0)
            if (date < meetingDate) return ""
            date
        }
    }.toString()
}

private val speakerLead = Regex("""(?:说|表示|提到|答复|承诺|回答)(?:过|的是)?[：:，,。\s]*$""")

private fun Library.promises(meeting: String): Map<Long, String> {
    val echoes =
        rows("SELECT body FROM turns WHERE meeting=? AND role='coach'", meeting) {
                StyleEvidence.signature(it.getText(0))
            }
            .toHashSet()
    val turns =
        rows(
            """SELECT t.n,t.body,coalesce(a.identity='SELF' AND a.quality='clear',0)
        FROM turns t LEFT JOIN turn_attribution a ON t.n=a.n
        WHERE t.meeting=? AND t.role='room' ORDER BY t.n""",
            meeting,
        ) {
            Triple(it.getLong(0), it.getText(1).trim(), it.getLong(2) == 1L)
        }
    val candidates = linkedMapOf<Long, String>()
    var window = StyleEvidence.Window()
    var last: Long? = null
    for ((n, text, self) in turns) {
        // Preserve the quote boundary through short fillers, including a name followed by 说.
        val accepted = window.accept(text, introducesQuote = speakerLead.containsMatchIn(text))
        if (window.revoked) {
            if (self) last?.let { candidates.remove(it) }
            last = null
            window = StyleEvidence.Window()
            continue
        }
        if (self && accepted && text.length > 3) last = null
        if (
            !accepted ||
                !self ||
                text.length !in 4..180 ||
                !action.matches(text) ||
                excluded.containsMatchIn(text)
        )
            continue
        val key = StyleEvidence.signature(text)
        if (echoes.any { key in it }) continue
        candidates[n] = text
        last = n
    }
    return candidates
}

internal fun Library.detachCommitment(n: Long) {
    exec(
        "UPDATE followups SET meeting=NULL WHERE id=(SELECT task FROM commitment WHERE n=?)",
        n.toString(),
    )
    exec("DELETE FROM commitment WHERE n=?", n.toString())
}

// Correcting a different line must not recreate a dismissed draft. Recheck existing quotes,
// then allow only the corrected line to create a new task.
internal fun Library.commitmentDrafts(
    meeting: String,
    corrected: Long? = null,
    textChanged: Boolean = false,
) {
    val context =
        rows(
                """SELECT m.started,c.zone FROM meetings m JOIN meeting_context c ON c.meeting=m.id WHERE m.id=?""",
                meeting,
            ) {
                Instant.ofEpochMilli(it.getLong(0)).atZone(ZoneId.of(it.getText(1))).toLocalDate()
            }
            .singleOrNull() ?: return
    val eligible = promises(meeting)
    val linked =
        rows(
                """SELECT c.n FROM commitment c JOIN turns t ON t.n=c.n WHERE t.meeting=?""",
                meeting,
            ) {
                it.getLong(0)
            }
            .toSet()
    for (n in linked) {
        if (n in eligible && !(n == corrected && textChanged)) continue
        exec(
            "DELETE FROM followups WHERE status='draft' AND id=(SELECT task FROM commitment WHERE n=?)",
            n.toString(),
        )
        detachCommitment(n)
    }
    val seen =
        rows("SELECT title FROM followups WHERE meeting=?", meeting) {
                StyleEvidence.signature(it.getText(0))
            }
            .toMutableSet()
    for ((n, text) in eligible) {
        if (corrected != null && n != corrected) continue
        if (n in linked && !textChanged) continue
        if (!seen.add(StyleEvidence.signature(text))) continue
        val id = UUID.randomUUID().toString()
        exec(
            """INSERT INTO followups(id,title,due,status,meeting,position) VALUES(?,?,?,'draft',?,
            (SELECT coalesce(max(position),0)+1 FROM followups))""",
            id,
            text,
            dueDate(text, context),
            meeting,
        )
        exec("INSERT INTO commitment VALUES(?,?)", n.toString(), id)
    }
}
