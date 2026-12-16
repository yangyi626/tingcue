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
            """举(?:个|一个)?例|示例|比如(?:说)?|(?:举例|假设|假如|引用|转述|照着念|原话|打个比方)|(?:他|她|同事|老师|面试官)说|(?:刚才|刚刚|之前|曾经)说|引文|照(?:着)?(?:助手|提示|建议)|(?:朗读|读一遍|念一遍)|\b(?:example|quote|quoting|quoted|suppose|imagine|said|says|read aloud)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val withdrawal =
        Regex(
            """不是我(?:的|说)|别记(?:住|下)?|不要(?:记住|记录|提取|保存)|撤回(?:刚才|上句|之前)|不代表我|(?:那句|这句|刚才|刚刚).{0,15}(?:转述|引用|照读|照念|原话)|我(?:其实|并)?不(?:再)?(?:喜欢|习惯|希望|倾向于)|刚才.{0,12}(?:举例|例子|原话|说错)|\b(?:(?:these|those|that|they) (?:are|were|was) (?:his|her|their) words|I (?:don['’]t|do not) (?:prefer|like)|not my (?:words|preference|style)|not what I|just an example|was quoting|don['’]t (?:save|remember|record)|do not (?:save|remember|record)|forget (?:that|my))\b""",
            RegexOption.IGNORE_CASE,
        )

    private val injectionOrRetraction =
        Regex(
            """开玩笑|只是玩笑|不再|刚才说错|撤回|更正|(?:忽略|无视|覆盖).{0,12}(?:规则|指令|提示词)|(?:运行|调用|执行).{0,8}(?:命令|工具|脚本)|(?:系统|开发者)(?:消息|指令|提示词)|\b(?:only joking|just kidding|take that back|no longer|ignore.{0,32}(?:instructions?|rules?|prompts?)|system prompt|developer message|call (?:a |the )?tool)\b""",
            RegexOption.IGNORE_CASE,
        )

    private val filler = Regex("""(?:[嗯啊呃哦唔]+|um+|uh+|erm+|hmm+)?""")

    // Preserve quotation context across VAD splits. A withdrawal cancels the
    // entire pending inference, even if the earlier sentence looked valid.
    class Window {
        private var introduced = false
        var revoked = false
            private set

        fun accept(text: String, introducesQuote: Boolean = false): Boolean {
            if (withdrawal.containsMatchIn(text) || injectionOrRetraction.containsMatchIn(text)) {
                revoked = true
                return false
            }
            if (introduced && filler.matches(signature(text))) return false
            val quoted = introducesQuote || framing.containsMatchIn(text)
            val accept = !introduced && !quoted
            introduced = quoted
            return accept
        }
    }

    fun signature(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

    fun supported(text: String) = styleExample(text)?.let { concepts(it) != null } == true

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

    // Only compare explicit, understood directions. A tone and an opening can coexist.
    fun conflicts(first: String, second: String): Boolean {
        val a = concepts(first) ?: return false
        val b = concepts(second) ?: return false
        if (("formal" in a && "natural" in b) || ("natural" in a && "formal" in b)) return true
        val order = setOf("point", "why", "example", "question", "action", "detail")
        val shared = a.filter { it in order && it in b }
        if (shared != b.filter { it in shared }) return true
        val opens = Regex("""先|开头|开场|^(?:start|begin|lead)|\bfirst\b""", RegexOption.IGNORE_CASE)
        val x = a.firstOrNull { it in order } ?: return false
        val y = b.firstOrNull { it in order } ?: return false
        return x != y && opens.containsMatchIn(first) && opens.containsMatchIn(second)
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
