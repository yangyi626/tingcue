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
