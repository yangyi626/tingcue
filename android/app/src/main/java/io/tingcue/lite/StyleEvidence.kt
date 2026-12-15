// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/**
 * Conservative boundary for the *additional* opt-in, post-meeting call. Unrecognized statements
 * stay out of this path. Manual preferences are free text. Nothing here identifies which person was
 * speaking.
 */
internal object StyleEvidence {
    private val framing =
        Regex(
            """举(?:个|一个)?例|示例|比如(?:说)?|(?:举例|假设|假如|引用|转述|照着念|原话|打个比方)|(?:他|她|同事|老师|面试官)说|\b(?:example|quote|quoting|quoted|suppose|imagine|said|says|read aloud)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val withdrawal =
        Regex(
            """不是我(?:的|说)|别记(?:住|下)?|不要(?:记住|记录|提取|保存)|撤回(?:刚才|上句|之前)|不代表我|刚才.{0,12}(?:举例|例子|原话|说错)|\b(?:not my (?:words|preference|style)|not what I|just an example|was quoting|don['’]t (?:save|remember|record)|do not (?:save|remember|record)|forget (?:that|my))\b""",
            RegexOption.IGNORE_CASE,
        )

    // A quotation can straddle a sentence boundary or a VAD split.
    // Keep only one candidate and one bit of context while scanning room turns.
    class Window {
        private var introduced = false
        private var revoked = false
        var selected: Long? = null
            private set

        fun observe(n: Long, text: String) {
            if (revoked) return
            if (withdrawal.containsMatchIn(text)) {
                revoked = true
                selected = null
                return
            }
            val quoted = framing.containsMatchIn(text)
            if (!introduced && !quoted) {
                val sample = styleExample(text)
                if (sample != null && concepts(sample) != null) selected = n
            }
            introduced = quoted
        }
    }

    // Tokenize only speaking vocabulary. Removing a few named entities or
    // splitting at a comma would still leak the rest of a mixed sentence.
    private val conceptsByWord = buildMap {
        fun add(kind: String, words: String) {
            words.split(' ').forEach { word -> check(put(word, kind) == null) }
        }
        add(
            "point",
            "结论 观点 要点 重点 核心观点 主旨 核心 结论先行 conclusion conclusions point points takeaway bottom-line",
        )
        add("why", "理由 原因 依据 理据 背景 逻辑 原理 reason reasons why rationale reasoning evidence context")
        add(
            "brief",
            "简洁 简短 简明 精炼 精简 简练 简要 短句 一句话 concise concisely short brief briefly succinct succinctly",
        )
        add("example", "例子 举例子 实例 故事 案例 example examples story anecdote")
        add("direct", "直白 直接 明确 清晰 明了 清楚 开门见山 direct directly clear clearly straightforward")
        add("gentle", "温和 温柔 委婉 柔和 客气 礼貌 gentle gently polite politely friendly")
        add("calm", "平静 沉稳 冷静 平和 calm calmly")
        add("formal", "正式 严谨 formal formally professional")
        add("natural", "自然 口语化 轻松 conversational natural naturally casual")
        add("slow", "慢 慢一点 放慢 缓慢 slow slower slowly")
        add("pause", "停顿 pause pauses")
        add("question", "提问 问题 问句 反问 question questions")
        add("action", "行动 行动项 下一步 建议 方案 做法 recommendation recommendations action actions steps")
        add("detail", "详细 具体 细节 details detail specific specifically")
        add("structure", "分点 分条 分段 条理 有条理 结构化 structured bullet bullets")
        add(
            "",
            "我 更 会 一般 通常 习惯 希望 喜欢 倾向于 想 在 发言 汇报 演讲 回答 开场 时 的 先 再 接着 然后 最后 首先 之后 后 说 说出 给 给出 提出 阐述 陈述 解释 讲 讲明 补充 说明 表达 措辞 用 以 语气 语速 方式 语言 话 一句 一个 并 且 和 来 保持 是 地 一点 为 开头 开始 进行 作为 开启 跟上 交代 i my prefer like usually tend to a an the when while in of with is be it and then followed by first second next finally start starting begin beginning lead leading open opening give giving state stating present presenting explain explaining follow include including provide providing keep keeping use using speak speaking speech reply replies response responses answer answers answering tone delivery pace wording main key one sentence or two line",
        )
    }
    private val tokens = Regex("""[a-z-]+|[\p{IsHan}]+|[\s,，、;；]+|.""")
    private val han =
        conceptsByWord.keys
            .filter { it.first().code > 127 }
            .groupBy { it.first() }
            .mapValues { (_, words) -> words.sortedByDescending { it.length } }

    private fun concepts(value: String): List<String>? {
        val s = value.trim().removeSuffix("。").removeSuffix(".").lowercase()
        if (s.length !in 2..160 || s.any { it.isISOControl() }) return null
        val list = mutableListOf<String>()
        for (m in tokens.findAll(s)) {
            val word = m.value
            if (word.first() in " ,，、;；") continue
            var i = 0
            while (i < word.length) {
                val token =
                    if (word.first().code < 128) word
                    else han[word[i]]?.firstOrNull { word.startsWith(it, i) } ?: return null
                val c = conceptsByWord[token] ?: return null
                if (c.isNotEmpty()) list.add(c)
                i += token.length
            }
        }
        return list.distinct().takeIf { it.isNotEmpty() }
    }

    fun grounded(sample: String, suggestion: String, lang: String): Boolean {
        if (suggestion.length !in 2..100 || suggestion.any { it.isISOControl() }) return false
        val chinese = suggestion.any { it.code in 0x4E00..0x9FFF }
        if (chinese != (lang == "zh")) return false
        val original = concepts(sample) ?: return false
        val proposed = concepts(suggestion) ?: return false
        if (!original.containsAll(proposed)) return false
        // Protect the order of content, independent of tone modifiers.
        val items = setOf("point", "why", "example", "question", "action", "detail")
        val order = original.filter { it in items }
        return proposed.filter { it in items } == order
    }
}
