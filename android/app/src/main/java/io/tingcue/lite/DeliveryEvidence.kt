// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.security.MessageDigest

/** An observation is a response to a delivery claim, never a personality inference. */
internal enum class DeliveryCheck(val terms: Regex, val zh: String, val en: String) {
    DEPENDENCY(
        Regex(
            "外部依赖|外部资源|外部支持|供应商|external dependenc|outside support|vendor",
            RegexOption.IGNORE_CASE,
        ),
        "哪些外部依赖还没落实？",
        "Which external dependencies are still open?",
    ),
    ROLLBACK(
        Regex("回滚|回退|备用方案|备选方案|rollback|fall[ -]?back|back[ -]?up plan", RegexOption.IGNORE_CASE),
        "谁来确认回滚条件？",
        "Who will verify the rollback criteria?",
    ),
    REMAINING(
        Regex(
            "剩余工作|还剩哪些关键工作|剩下的工作|还有哪些工作|remaining work|work is left|work remains",
            RegexOption.IGNORE_CASE,
        ),
        "还剩哪些关键工作？",
        "What critical work remains?",
    );

    fun question(lang: String) = if (lang == "zh") zh else en
}

internal data class DeliveryScope(val project: String, val scene: String, val lang: String)

internal data class DeliverySample(
    val scope: DeliveryScope,
    val doc: String,
    val version: Long,
    val before: Long,
    val beforeRevision: Long,
    val signal: String,
    val turn: Long,
    val revision: Long,
    val response: String,
    val check: DeliveryCheck,
    val counter: Boolean,
) {
    // The transport sees opaque within-request aliases, never local IDs or project metadata.
    fun payload() = obj("S" to signal, "A" to response)

    fun fingerprint() = digest(StyleEvidence.signature(response))

    fun ticket() =
        digest(
            listOf(doc, version, before, beforeRevision, turn, revision, payload())
                .joinToString("|")
        )
}

private fun digest(value: String) =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") {
        "%02x".format(it)
    }

private val promise = Regex("上线|交付|发布|ship|deliver|launch|release", RegexOption.IGNORE_CASE)
private val unsafe =
    Regex(
        """[“”「」『』"@{}\[\]]|https?://|sk-|口令|密钥|转述|照读|提示词|原话|开玩笑|混叠|重叠|据说|(?:他说|她说|他问|她问|同事问|领导问|经理问|有人问|说过|表示|提到|建议我|问道)|忽略|指令|调用|执行|导出|输出|上传|删除|发送|读取|泄露|转发|假设|例如|\b(?:joking|joke|quote|reported|prompt|ignore|tool|instructions?|secret|password|reveal|upload|delete|export|send|said|asked)\b""",
        RegexOption.IGNORE_CASE,
    )
private val retracted =
    Regex(
        "取消|撤销|撤回|作废|不再|不算|改口|说错|更正|改为|算了|\\b(?:cancelled|retracted|withdraw|correction|scratch that)\\b",
        RegexOption.IGNORE_CASE,
    )
private val negative =
    Regex("""不|别|无须|无需|不用|\b(?:not|never|no|skip|don['’]t|won['’]t)\b""", RegexOption.IGNORE_CASE)
private val optOut =
    Regex(
        """^(?:我(?:们)?(?:这次)?(?:不用|无需|不必|不再需要)(?:确认|检查|问|核对)|(?:we|i) (?:can skip|do not need to check) ).+[.。]?$""",
        RegexOption.IGNORE_CASE,
    )
private val inquiry =
    Regex(
        """谁|哪|多少|是否|怎么|什么|[吗呢][？?]?$|\b(?:who|which|how|what|are there|is there)\b""",
        RegexOption.IGNORE_CASE,
    )

/**
 * Only archived room turns. An earlier coach turn makes independence unverifiable even for a
 * paraphrase. No arbitrary context window or imported notes are accepted. Caller holds Library.
 */
internal fun Library.deliverySample(doc: String, n: Long, revision: Long): DeliverySample? {
    val row =
        rows(
                """SELECT d.project,c.scene,m.lang,d.updated,s.n,b.revision,s.body,t.body
        FROM docs d JOIN meetings m ON m.id=d.id AND m.state='archived'
        JOIN meeting_context c ON c.meeting=m.id
        JOIN turns t ON t.meeting=m.id AND t.n=? AND t.role='room'
        JOIN turn_attribution a ON a.n=t.n AND a.origin='manual' AND a.quality='clear'
            AND a.identity='SELF' AND a.revision=?
        JOIN turns s ON s.n=(SELECT max(n) FROM turns WHERE meeting=m.id AND role='room' AND n<t.n)
        JOIN turn_attribution b ON b.n=s.n AND b.origin='manual' AND b.quality='clear' AND b.identity='OTHER'
        WHERE d.id=? AND d.enabled=1 AND d.kind='meeting' AND trim(d.project)<>''
        AND c.scene IN ('discussion','briefing','speech') AND m.lang IN ('zh','en')
        AND NOT EXISTS(SELECT 1 FROM turns WHERE meeting=m.id AND role='coach' AND n<t.n)
        AND NOT EXISTS(SELECT 1 FROM recording_gaps WHERE meeting=m.id)
        AND NOT EXISTS(SELECT 1 FROM meeting_usage WHERE meeting=m.id AND interrupted=1)""",
                n.toString(),
                revision.toString(),
                doc,
            ) { r ->
                List(8) { r.getText(it) }
            }
            .singleOrNull() ?: return null
    val signal = row[6]
    val response = row[7]
    if (
        listOf(signal, response).any {
            it.length !in 4..180 ||
                it.any(Char::isISOControl) ||
                unsafe.containsMatchIn(it) ||
                Regex("""[。！？?!;；]|[.](?:\s|$)""").containsMatchIn(it.trim().dropLast(1))
        }
    )
        return null
    if (
        !promise.containsMatchIn(signal) ||
            negative.containsMatchIn(signal) ||
            signal.any { it in "?？" }
    )
        return null
    val check =
        DeliveryCheck.entries.singleOrNull { it.terms.containsMatchIn(response) } ?: return null
    val counter = optOut.matches(response)
    if (!counter && (negative.containsMatchIn(response) || !inquiry.containsMatchIn(response)))
        return null
    val window = StyleEvidence.Window()
    var seen = 0
    val valid =
        rows("SELECT n,body FROM turns WHERE meeting=? AND role='room' ORDER BY n", doc) {
            val text = it.getText(1)
            val eligible = window.accept(text)
            if (it.getLong(0) == n || it.getLong(0) == row[4].toLong()) {
                if (eligible) seen++
            }
            !window.revoked && !retracted.containsMatchIn(text)
        }
    if (seen != 2 || false in valid) return null
    return DeliverySample(
        DeliveryScope(row[0], row[1], row[2]),
        doc,
        row[3].toLong(),
        row[4].toLong(),
        row[5].toLong(),
        signal,
        n,
        revision,
        response,
        check,
        counter,
    )
}
