package io.tingcue.lite

/** A question marker can request another model judgment, never authorize playback. */
internal object ReplyReview {
    private val possibleRequest =
        Regex(
            """[?？]|什么|怎么|为什么|如何|哪[一个项种些]|多少|能否|能不能|怎么办|谁来|你[们]?(?:觉得|认为|建议|看呢)|大家(?:觉得|认为|建议)|请.{0,5}(?:谈谈|说说)|(?:吗|呢)[。！\s]*$|\b(?:what|why|how|where|which|when|who|can you|could you|should we|would you)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val unfinished =
        Regex(
            """(?:还没[说讲]完|先别(?:回答|回应|插话)|让我(?:先)?[说讲]完|你建议|你觉得|你认为|你说|应该|should we|could you|let me finish)[。？！?!\s]*$""",
            RegexOption.IGNORE_CASE,
        )

    // Preserve a NOTE on explicit vocatives. Rechecking only the last
    // question tends to lose the addressee at the start of a long turn.
    private val addressed =
        Regex(
            """(?:^|[，,。！？\s])(?:[小老阿][\u4e00-\u9fff]{1,2}|[\u4e00-\u9fff]{1,3}(?:经理|总监|主任|总|老师|同学|工|博士|女士|先生))\s*(?:[，,：:]|请|您|你|来谈|来说)"""
        )

    private val ownAnswer =
        Regex(
            """我(?:个人)?(?:觉得|认为|建议|选|的看法|会先)|我来回答|答案是|就够了|已经决定|(?:^|\s)(?:I think|I would|my answer is)\b""",
            RegexOption.IGNORE_CASE,
        )

    private fun eligible(text: String): Boolean {
        if (unfinished.containsMatchIn(text) || addressed.containsMatchIn(text)) return false
        // Keep a note if the speaker answered their own question, but allow
        // a new invitation after their answer.
        val lastRequest = possibleRequest.findAll(text).lastOrNull() ?: return false
        return !ownAnswer.containsMatchIn(text.substring(lastRequest.range.last + 1))
    }

    fun retryAfterWait(text: String, alreadyRetried: Boolean) = !alreadyRetried && eligible(text)

    fun decide(text: String, initial: TurnAction, review: () -> TurnAction): TurnAction {
        if (initial != TurnAction.NOTE || !eligible(text)) return initial
        // A review timeout cannot erase a valid transcript or force a reply.
        return try {
            if (review() == TurnAction.REPLY) TurnAction.REPLY else initial
        } catch (_: Exception) {
            initial
        }
    }
}
