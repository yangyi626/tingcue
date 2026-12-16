// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** A question marker can request another model judgment, never authorize playback. */
internal object ReplyReview {
    private val possibleRequest =
        Regex(
            """[?？]|什么|怎么|为什么|如何|哪[一个项种些]|多少|能否|能不能|怎么办|谁来|你[们]?(?:觉得|认为|建议|看呢)|大家(?:觉得|认为|建议)|请.{0,5}(?:谈谈|说说)|(?:吗|呢)[。！\s]*$|\b(?:what|why|how|where|which|when|who|can you|could you|should we|would you)\b""",
            RegexOption.IGNORE_CASE,
        )
    // ASR often omits the question mark from a short request for a date or owner.
    // These weak signals may ask for review, but cannot reopen an answered question.
    private val factualFollowup =
        Regex(
            """周几|星期几|礼拜几|哪天|几号|几点|(?<!为)何时(?!常)|多久|哪[里儿]|为啥|(?:还剩|还差|预算(?:是|有)?)几万|几(?:分钟|小时|人|天|周|个月)|(?:由|归|交给|人是)谁|(?:谁|哪位)(?:负责|跟进|牵头|对接|接手|开场|主讲|审批|签字|主持|确认|联系|管|决定|整理|收件)|是否|是不是|可不可以|要不要|行不行|定了没|能.{1,16}么[。！\s]*$"""
        )
    private val invitation =
        Regex(
            """(?:请(?:你|您|大家)?|(?:你|您)来)(?:(?:围绕|就|接着|关于|从|给)[^，。！？]{1,16})?(?:先|来|简单|做个|说一句|给个|用一句话|做个简短的)?(?:开个头|起个头|开场白?|发言|[说讲谈]两句|讲讲|谈谈|评估|介绍|概括|总结|过渡|收尾|补充)|^(?:用一句话(?:概括|总结)|谈谈|大家说说|怎样|请简述)|(?:^|[，,])(?:给|来)(?:一)?个(?:开场白|开头)"""
        )
    private val scopedRequest =
        Regex(
            """^(?:我|我们)?(?:现在)?(?:只问|改问|问一下)(?!了)[\p{IsHan}A-Za-z]{0,16}(?:负责人|交期|经费|费用|额度|预算|日期|报价|时间|进度|风险)$"""
        )
    private val indirect =
        Regex(
            """(?:不(?:知|清楚)|还没定|没说|先(?:确定|核对|确认)|取决于|[他她](?:说|问)|(?:未|还没)(?:决定|确认|确定))|(?:还剩|只剩|还有)几(?:分钟|小时|人|天|周|个月)[了。！\s]*$"""
        )
    private val boundary = "，,。！？?!；;\n".toCharArray()

    // A decision in an earlier clause may be followed by a genuinely new request.
    // Do not extend that exception to an embedded question ("我建议先确定谁负责").
    private fun openFollowup(text: String): Boolean {
        val words = text.trimEnd().trimEnd('。', '！', '!')
        val last = words.substring(words.lastIndexOfAny(boundary) + 1).trim()
        return (factualFollowup.containsMatchIn(last) ||
            invitation.containsMatchIn(last) ||
            scopedRequest.matches(last)) &&
            !ownAnswer.containsMatchIn(last) &&
            !indirect.containsMatchIn(last)
    }

    // A clipped heading can match a source perfectly without asking a question.
    private val heading =
        Regex(
            """^(?:(?:我们的|本次的?|这次的?|关于|说到)[\u4e00-\u9fff]{0,8}(?:报告|计划|预算|安排|项目|进度|方案|情况|问题|发言|建议)|(?:our|the|about the) (?:[a-z]+ ){0,2}(?:report|budget|project|proposal|schedule))[。.!！,，…]*$""",
            RegexOption.IGNORE_CASE,
        )
    private val agenda = Regex("""^(?:评估|讨论|分析|核对)(?:是否|能否)?[\p{IsHan}]{2,9}[。.]?$""")
    private val headingRequest = Regex("""哪|几|谁|请|能否|说说|谈谈|推荐|需要|给出|介绍|安排一下|选[择出]|有没有|要不要""")
    private val unfinished =
        Regex(
            """(?:还没[说讲]完|先别(?:回答|回应|插话)|让我(?:先)?[说讲]完|你建议|你觉得|你认为|你说|应该|should we|could you|let me finish)[。？！?!\s]*$""",
            RegexOption.IGNORE_CASE,
        )

    // A transitive request without its object is not enough to choose a feature,
    // amount or date. Do not match an ordinary yes/no or an explicit alternative.
    private val unfinishedChoice =
        Regex(
            """(?:^|[，,。！？\s]|[半后时])(?:(?:你|您|你们|大家)(?:建议|觉得|认为)(?:我们)?(?:应该)?|我们应该)(?:优先|先)?(?:保留|削减|取消|选择|去掉|放弃|推进|解决|交给|改到)[。.!！,，…\s]*$|(?:^|[,，.!?]\s*)(?:do you (?:suggest|recommend) (?:keeping|cutting|removing)|should we (?:prioritize|keep|remove|cut))[.!…,\s]*$""",
            RegexOption.IGNORE_CASE,
        )

    private val bareLabel =
        Regex(
            """^(?:(?:方案|项目|选项|计划|路线|小组)\s*[甲乙丙丁戊己庚辛壬癸一二三四五六七八九十A-Z0-9]|(?:plan|option|proposal|project|team)\s+[a-z0-9])[。.!！,，…]*$""",
            RegexOption.IGNORE_CASE,
        )
    private val unfinishedPreference =
        Regex(
            """(?:我(?:更)?(?:习惯|希望|喜欢|倾向于)(?:发言时)?先(?:说|讲|给)(?:的是)?|\bI (?:prefer|like) to (?:lead|start) with)[。.!！,，…]*$""",
            RegexOption.IGNORE_CASE,
        )

    // Only used together with a matching recorder restart. "Plan A" can be a
    // perfectly good answer to the preceding question.
    fun possibleFragment(text: String, recent: String): Boolean {
        val words = text.trim()
        return unfinishedPreference.containsMatchIn(words) ||
            (bareLabel.matches(words) &&
                !possibleRequest.containsMatchIn(recent.substringAfterLast('\n')))
    }

    fun lostTail(text: String, pcm: ByteArray): Boolean {
        // Inspect the captured PCM, before ASR padding. Silence alone is common
        // after a complete sentence. Only quarantine a matching cut-off request.
        val bytes = 320 * 32
        if (pcm.size < bytes || !unfinishedChoice.containsMatchIn(text)) return false
        for (i in pcm.size - bytes until pcm.size) if (pcm[i].toInt() != 0) return false
        return true
    }

    // Preserve a NOTE on explicit vocatives. Rechecking only the last
    // question tends to lose the addressee at the start of a long turn.
    private val addressed =
        Regex(
            """(?:^|[，,。！？\s])(?:[小老阿][\u4e00-\u9fff]{1,2}|[\u4e00-\u9fff]{1,3}(?:经理|总监|主任|总|老师|同学|工|博士|女士|先生))\s*(?:[，,：:]|请|您|你|来谈|来说)"""
        )

    private val invited =
        Regex(
            """(?:请|由|让)(?!${TurnRouting.audienceOrRecipient})(?:[小老阿][\u4e00-\u9fff]{1,2}|[\u4e00-\u9fff]{1,3}(?:经理|总监|主任|总|老师|同学|工|博士|女士|先生))[,，\s]*(?:来|先|再|您|你|用一句话)?(?:回答|发言|介绍|说说|谈谈|讲讲|分享|补充|开场|开个头|起个头|[说讲]两句|概括|总结|过渡|收尾)"""
        )

    private val englishName =
        Regex(
            """^(?:[A-Z][a-z]{1,24})(?:\s+[A-Z][a-z]{1,24})?[,，]\s*(?i:could you|can you|would you|please|what do you|how would you)\b"""
        )

    private val answeredLocation =
        Regex(
            """[？?]\s*(?:(?:就|是)在[\p{IsHan}A-Za-z0-9]{1,18}|(?i:it(?:'s| is) (?:in|on|at) [^?!.]{1,48}))[。.!！\s]*$"""
        )

    private val ownAnswer =
        Regex(
            """我(?:个人)?(?:觉得|认为|建议|选|的看法|会先)|我来回答|答案是|就够了|已经决定|已经定了|不用讨论了|(?:^|[.?!])\s*(?:we|I) already (?:picked|decided|chose)\b|(?:^|\s)(?:I think|I would|my answer is)\b""",
            RegexOption.IGNORE_CASE,
        )

    // Anchor to the end. A hold or an answer followed by a new request is not final.
    private val closed =
        Regex(
            """(?:(?:先)?(?:不用|无需|不必|(?<!分)别(?:急着)?|不要)(?:回答|回应|插话|说)|(?:等我|让我|先听我)(?:把话)?[说讲]完|请先听完|请先等一下|(?:这个)?问题撤回|撤回(?:这个)?问题|我自己(?:说|来|回答)|(?i:never mind|no need to answer|please wait|wait until (?:I|we) finish|(?:I'm|I’m|I am) not done yet))[了吧。！!.\s]*$"""
        )
    private val example =
        Regex("""(?:举个例子|(?:示例|例|样)题|原话)(?:是)?[：:，,]\s*[“「"]?[^。！？?!]{1,100}[?？]?[”」"]?[。.\s]*$""")
    private val shortAnswer =
        Regex(
            """[?？]\s*(?:我(?:刚)?(?:看|查|确认)了[，,])?(?:就|是|就是|定在|就定)?(?:不行|可以|没问题|[本下]?(?:周|星期)[一二三四五六日天]|(?:[\d一二三四五六七八九十]+月)?[\d零一二两三四五六七八九十百千万亿.]+(?:万元?|元|人|分钟|小时|日|号|天|%))[。.!！\s]*$"""
        )

    private val answeredFollowup =
        Regex(
            """[？?，,]\s*(?:就|是|定在)?(?:[本下]?(?:周|星期|礼拜)[一二三四五六日天](提交|交付|交|开会|开始|上线)|(?:由|归|交给)[\p{IsHan}]{2,5}(?:负责|跟进|处理)?|[\p{IsHan}]{2,4}(?:负责|跟进)|[\d零一二两三四五六七八九十百千万亿.]+(?:万元?|元))[。.!！\s]*$"""
        )

    private val milestone = Regex("""提交|交付|结算|付款|回款|开票|验收|开会|开始|上线|发布|签字|交(?!易|通|流)""")

    // A date for a different milestone does not close the last question.
    private fun sameMilestone(prior: String, event: String?): Boolean {
        if (event == null) return true
        val question = prior.substringAfterLast('？').substringAfterLast('?').substringAfterLast('。')
        val requested = milestone.findAll(question).lastOrNull()?.value ?: return true
        return requested == event ||
            (requested == "交" && event in setOf("提交", "交付")) ||
            (event == "交" && requested in setOf("提交", "交付"))
    }

    private val answeredAction =
        Regex(
            """[？?]\s*(?:我(?:们)?(?:想清楚了|决定了)[，,]?先?|就先|先)(?:不|做|选|用|保留|安排|采用|去掉|按)[\p{IsHan}A-Za-z0-9]{1,24}[。！!.\s]*$"""
        )
    private val followup = Regex("""谁|哪|几|是否|何时|要不要|行不行|对不对|能不能|可不可以""")

    // A second model call may recover a missed opportunity, but a mistaken
    // REPLY must not overrule a clear addressee or an explicit self-answer.
    fun hasVeto(text: String): Boolean {
        if (TurnRouting.delegatedToOthers(text)) return true
        val answer = answeredFollowup.find(text)
        if (answer != null) {
            val prior = text.take(answer.range.first)
            val tail = answer.value.drop(1)
            if (
                sameMilestone(prior, answer.groups[1]?.value) &&
                    (possibleRequest.containsMatchIn(prior) ||
                        factualFollowup.containsMatchIn(prior)) &&
                    !possibleRequest.containsMatchIn(tail) &&
                    !followup.containsMatchIn(tail)
            )
                return true
        }
        val closing = answeredAction.find(text)?.value?.drop(1)
        if (
            closing != null &&
                !possibleRequest.containsMatchIn(closing) &&
                !followup.containsMatchIn(closing)
        )
            return true
        if (
            closed.containsMatchIn(text) ||
                example.containsMatchIn(text) ||
                shortAnswer.containsMatchIn(text)
        )
            return true
        if (answeredLocation.containsMatchIn(text)) {
            val tail =
                text
                    .substringAfterLast('？')
                    .substringAfterLast('?')
                    .trim()
                    .trimEnd('。', '.', '！', '!')
            if (
                !possibleRequest.containsMatchIn(tail) &&
                    !Regex("谁|哪|何时|几|是否|怎么办|可否|怎么").containsMatchIn(tail)
            )
                return true
        }
        if (unfinished.containsMatchIn(text) || unfinishedChoice.containsMatchIn(text)) return true
        val last = possibleRequest.findAll(text).lastOrNull()
        if (last == null && agenda.matches(text.trim()) && !headingRequest.containsMatchIn(text))
            return true
        if (last == null && heading.matches(text.trim()) && !headingRequest.containsMatchIn(text))
            return true
        val guest = invited.findAll(text).lastOrNull()
        if (guest != null && !TurnRouting.invitesGroup(text.substring(guest.range.last + 1)))
            return true
        val name = englishName.find(text.trim())
        if (
            name != null &&
                !TurnRouting.invitesGroup(text.trim().substring(name.range.last + 1)) &&
                text.trim().substringBefore(',') !in
                    setOf(
                        "Okay",
                        "Well",
                        "So",
                        "Then",
                        "Now",
                        "Yes",
                        "No",
                        "Hi",
                        "Hello",
                        "Thanks",
                        "Please",
                        "Instead",
                        "Finally",
                        "Everyone",
                        "Team",
                        "Folks",
                        "Guys",
                    )
        )
            return true
        val vocative = addressed.findAll(text).lastOrNull()
        if (vocative != null && !TurnRouting.invitesGroup(text.substring(vocative.range.last + 1)))
            return true
        if (openFollowup(text)) return false
        val request = last ?: factualFollowup.find(text) ?: invitation.find(text) ?: return false
        return ownAnswer.containsMatchIn(text.substring(request.range.last + 1))
    }

    private fun eligible(text: String): Boolean {
        if (hasVeto(text)) return false
        if (possibleRequest.containsMatchIn(text)) return true
        return openFollowup(text)
    }

    fun retryAfterWait(text: String, alreadyRetried: Boolean) = !alreadyRetried && eligible(text)

    fun decide(text: String, initial: TurnAction, review: () -> TurnAction): TurnAction {
        if (initial == TurnAction.REPLY && hasVeto(text)) return TurnAction.NOTE
        if (initial != TurnAction.NOTE || !eligible(text)) return initial
        // A review timeout cannot erase a valid transcript or force a reply.
        return try {
            if (review() == TurnAction.REPLY) TurnAction.REPLY else initial
        } catch (_: Exception) {
            initial
        }
    }
}
