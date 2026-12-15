package io.tingcue.lite

/**
 * Keep a disputed budget out of retrieval, generated advice, and future notes. Neither recognizer
 * provides calibrated word confidence. Never guess a replacement.
 */
internal object BudgetCheck {
    const val unknown = "【金额待核实】"
    private val amount = Regex("""[零〇一二两三四五六七八九十百千万亿点\d]+(?:[.]\d+)?(?:万|亿)(?:元|块)?""")
    private val budget = Regex("预算|金额|经费|成本|报价|元|块钱")
    private val repeated = Regex("""([一二三四五六七八九])\1[万亿]""")

    private fun key(value: String): String = buildString {
        for (c in value.removeSuffix("元").removeSuffix("块")) {
            val digit = "零一二三四五六七八九".indexOf(c)
            when {
                digit >= 0 -> append(digit)
                c == '两' -> append('2')
                c == '点' -> append('.')
                else -> append(c)
            }
        }
    }

    private val countUnits = Regex("^(?:次|人|件|张|条|份|台|个|票|笔|公里|千米|用户)")

    private fun money(text: String) =
        amount
            .findAll(text)
            .filterNot { countUnits.containsMatchIn(text.substring(it.range.last + 1).trimStart()) }
            .toList()

    // A bare scale word without a currency unit is particularly ambiguous in
    // speech. Do not silently replace a disputed number with the second guess.
    fun needsCheck(text: String) =
        budget.containsMatchIn(text) &&
            money(text).any { it.value.endsWith("万") || it.value.endsWith("亿") }

    private fun ambiguous(text: String, hit: MatchResult) =
        key(hit.value) == "1万" &&
            hit.value.endsWith("万") &&
            !text.substring(0, hit.range.first).trimEnd().endsWith("人民币")

    // If the only amounts are ambiguous homophones, asking the same service
    // again has yielded matching, wrong results. Ask a person directly instead.
    fun requiresSecondPass(text: String) =
        needsCheck(text) && money(text).any { !ambiguous(text, it) }

    fun reconcile(first: String, second: String?): String {
        if (!needsCheck(first)) return first
        val original = money(first)
        val other = money(second.orEmpty())
        // Repeating ASR on the same waveform is not independent corroboration.
        // Bare 一万 and 一半 were confused even with two agreeing transcripts.
        // Require a currency unit for this ambiguity, and never guess a fraction.
        var result = first
        for ((index, hit) in original.withIndex().reversed()) {
            val confirmed = other.getOrNull(index)?.value.orEmpty()
            val ambiguous = ambiguous(first, hit) && confirmed.endsWith("万")
            if (original.size != other.size || key(hit.value) != key(confirmed) || ambiguous) {
                result = result.replaceRange(hit.range, unknown)
            }
        }
        return result
    }

    fun checked(draft: String, corrected: String?): String {
        val final = corrected ?: draft
        if (!budget.containsMatchIn(final)) return final
        val original = amount.findAll(draft).map { key(it.value) }.toSet()
        return amount.replace(final) { hit ->
            val disputed = corrected != null && !isFiller(draft) && key(hit.value) !in original
            if (disputed || repeated.containsMatchIn(hit.value)) unknown else hit.value
        }
    }
}
