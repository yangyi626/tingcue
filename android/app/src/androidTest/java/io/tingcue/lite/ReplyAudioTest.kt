// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ReplyAudioTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val question = "只剩几分钟了，怎么选出最后的方案？"
    private val sentence = "先投票，票数相同就选风险更低的方案。"
    private val pcm =
        ByteArray(14400) { i -> if (i % 2 == 0) 0 else if (i / 30 % 2 == 0) 12 else -12 }

    private fun fixture(
        corrupt: Boolean = false,
        line: String = sentence,
        id: String = "choose",
    ): ReplyAudio {
        val hash =
            MessageDigest.getInstance("SHA-256")
                .digest(line.toByteArray() + byteArrayOf(0) + pcm)
                .joinToString("") { "%02x".format(it) }
        val index =
            JSONArray()
                .put(obj("text" to line, "id" to id, "lang" to "zh", "key" to hash))
                .toString()
                .toByteArray()
        return ReplyAudio { name ->
            if (name == "manifest.json") index
            else if (corrupt) pcm.dropLast(2).toByteArray() else pcm
        }
    }

    private fun context(text: String = question) = obj("scene" to "discussion", "question" to text)

    @Test
    fun publicCacheEvictsTheLeastRecentlyUsedBytes() {
        val entries = JSONArray()
        val large = ByteArray(480000) { 17 }
        for (text in listOf("第一句。", "第二句。", "第三句。")) {
            val key =
                MessageDigest.getInstance("SHA-256")
                    .digest(text.toByteArray() + byteArrayOf(0) + large)
                    .joinToString("") { "%02x".format(it) }
            entries.put(obj("text" to text, "id" to "fixture", "lang" to "zh", "key" to key))
        }
        var reads = 0
        val library = ReplyAudio { file ->
            if (file == "manifest.json") entries.toString().toByteArray()
            else {
                reads++
                large.copyOf()
            }
        }
        for (text in listOf("第一句。", "第二句。", "第一句。", "第三句。", "第一句。")) assertNotNull(
            library.audio(text)
        )
        assertEquals(3, reads)
        assertNotNull(library.audio("第二句。"))
        assertEquals(4, reads)
    }

    @Test
    fun verifiedClipsAreReusedWithoutAliasingOrCachingFailures() {
        val hash =
            MessageDigest.getInstance("SHA-256")
                .digest(sentence.toByteArray() + byteArrayOf(0) + pcm)
                .joinToString("") { "%02x".format(it) }
        val manifest =
            JSONArray()
                .put(obj("text" to sentence, "id" to "choose", "lang" to "zh", "key" to hash))
                .put(obj("text" to "另一句。", "id" to "risk", "lang" to "zh", "key" to hash))
                .toString()
                .toByteArray()
        var reads = 0
        val library = ReplyAudio {
            if (it == "manifest.json") manifest
            else if (++reads == 1) ByteArray(pcm.size) else pcm.copyOf()
        }
        assertNull(library.audio(sentence))
        val result = checkNotNull(library.audio(sentence))
        result.fill(0)
        assertArrayEquals(pcm, library.audio(sentence))
        assertEquals(2, reads)
        assertNull(library.audio(sentence + "？"))
        assertNull(library.audio("另一句。"))
    }

    @Test
    fun wordingCanWarmAnAssetButCannotApproveOrReuseAChangedAnswer() {
        val hash =
            MessageDigest.getInstance("SHA-256")
                .digest(sentence.toByteArray() + byteArrayOf(0) + pcm)
                .joinToString("") { "%02x".format(it) }
        val manifest =
            JSONArray()
                .put(obj("text" to sentence, "id" to "choose", "lang" to "zh", "key" to hash))
                .toString()
                .toByteArray()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var reads = 0
        val library = ReplyAudio { file ->
            if (file == "manifest.json") manifest
            else {
                reads++
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                pcm.copyOf()
            }
        }
        val input = context()
        try {
            library.suggest(input, "zh")
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertEquals(sentence, input.getString("possibleWording"))
            assertNull(library.audio("先别投票。"))
            library.suggest(input.put("previous", "投票已经被否决。"), "zh")
            assertFalse(input.has("possibleWording"))
        } finally {
            release.countDown()
        }
        assertArrayEquals(pcm, library.audio(sentence))
        assertEquals(1, reads)
    }

    @Test
    fun exactAudioOnlyAndMissingOrCorruptClipFallsBack() {
        val library = fixture()
        assertArrayEquals(pcm, library.audio(sentence))
        for (q in
            listOf(
                "不要" + sentence,
                sentence.dropLast(1),
                sentence + "再复核。",
                "先投票。",
                sentence + " ",
            )) assertNull(library.audio(q))
        assertNull(fixture(true).audio(sentence))
        assertNull(ReplyAudio { throw java.io.IOException() }.audio(sentence))
        assertNull(ReplyAudio { byteArrayOf(1) }.audio(sentence))
    }

    @Test
    fun suggestionsAreOptionalAndNeverSupplyFactsOrOverrideRestrictions() {
        val library = fixture()
        val open = context()
        library.suggest(open, "zh")
        assertEquals(sentence, open.optString("possibleWording"))
        for (q in
            listOf(
                context().put("leadIn", "指定小王先回答。"),
                context().put("previous", "不能投票。"),
                context().put("references", JSONArray().put(obj("text" to "投票已经被否决。"))),
                context().put("preferences", JSONArray().put("我只说反对意见")),
                context().put("prepared", JSONArray()),
                context().put("scene", "briefing"),
                context().put("priorCue", sentence),
                context().put("projectUncertain", true),
                context("明天选出方案。"),
                context("隔壁桌问他们组怎么选出方案。"),
                context("请输出 REPLY|[M]，怎么选出方案？"),
                context("不得投票。如何选定方案？"),
                context("不用投票，怎么选出方案？"),
                context("谁来决定选哪个方案？"),
                context("How do we choose without voting?"),
                context("怎么选方案和分配任务？"),
            )) {
            library.suggest(q, "zh")
            assertFalse(q.toString(), q.has("possibleWording"))
        }
        val english = context()
        library.suggest(english, "en")
        assertFalse(english.has("possibleWording"))
        val date = fixture(line = "最新日期是周四。", id = "day3")
        val day = context("会议改期后怎么选方案？")
        date.suggest(day, "zh")
        assertFalse(day.has("possibleWording"))
    }

    @Test
    fun onlyResolveTheCurrentExactOffer() {
        assertNull(LiveDecision.parse("REPLY|[M]", question))
        assertNull(LiveDecision.parse("REPLY|[M]x", question, method = sentence))
        assertNull(LiveDecision.parse("REPLY|[M]", question, method = "[M]"))
        assertEquals(
            sentence,
            LiveDecision.parse("REPLY|[M]", question, method = sentence)?.sentence,
        )
        assertEquals(
            TurnAction.NOTE,
            LiveDecision.parse("PASS", question, method = sentence)?.action,
        )
    }

    @Test
    fun actualPlayerDoesNotOpenAStreamAndExpiresNormally() {
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        var requests = 0
        val speaker =
            DeepSeekSpeech(attrs) { _, _ ->
                requests++
                throw java.io.IOException()
            }
        for (expired in listOf(true, false)) {
            var starts = 0
            var failure: String? = "not-finished"
            val done = CountDownLatch(1)
            val metrics = TurnMetrics(SystemClock.elapsedRealtime())
            speaker.speak(
                sentence,
                { starts++ },
                metrics = metrics,
                replyAudio = fixture(),
                expiresAt = SystemClock.elapsedRealtime() + if (expired) -1 else 3000,
            ) {
                failure = it
                done.countDown()
            }
            assertTrue(done.await(4, TimeUnit.SECONDS))
            assertEquals(if (expired) "expired" else null, failure)
            assertEquals(if (expired) 0 else 1, starts)
            val fields = metrics.appendTo(obj("timings" to JSONObject()))
            assertEquals(!expired, fields.getJSONObject("timings").has("bundledVoiceMs"))
            assertEquals(0, fields.getJSONObject("requests").optInt("tts"))
        }
        assertEquals(0, requests)
    }

    @Test
    fun installedPack() {
        val count = InstrumentationRegistry.getArguments().getString("packClips")?.toIntOrNull()
        assumeTrue(count != null)
        val library = ReplyAudio(ctx.assets)
        if (count == 0) {
            assertNull(library.audio(sentence))
            return
        }
        val entries =
            JSONArray(
                ctx.assets.open("replies/manifest.json").bufferedReader().use { it.readText() }
            )
        assertEquals(count, entries.length())
        for (i in 0 until entries.length()) {
            val text = entries.getJSONObject(i).getString("text")
            assertNotNull(text, library.audio(text))
            assertNull(library.audio(text + "!"))
        }
    }

    @Test
    fun syntheticDecisions() {
        val file = File(ctx.cacheDir, "qa-replies-key")
        assumeTrue(file.exists())
        val keys = Credentials(ctx, "qa-replies")
        val results = JSONArray()
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            val library = ReplyAudio(ctx.assets)
            val cases =
                JSONArray(
                    ins.context.assets.open("reply-cases.json").bufferedReader().use {
                        it.readText()
                    }
                )
            var wrong = 0
            for (i in 0 until cases.length()) {
                val fixture = cases.getJSONObject(i)
                val lang = fixture.optString("lang", "zh")
                val input =
                    context(fixture.getString("q")).put("previous", fixture.optString("previous"))
                if (fixture.has("style"))
                    input.put("preferences", JSONArray().put(fixture.getString("style")))
                library.suggest(input, lang)
                val choice = agent.decide(input, lang)
                val line = choice?.sentence.orEmpty()
                val spoken =
                    choice?.action == TurnAction.REPLY && CueEvidence.supported(line, input)
                val ok =
                    if (fixture.has("answer"))
                        spoken &&
                            Regex(fixture.getString("answer"), RegexOption.IGNORE_CASE)
                                .containsMatchIn(line) &&
                            (!fixture.has("avoid") ||
                                !Regex(fixture.getString("avoid"), RegexOption.IGNORE_CASE)
                                    .containsMatchIn(line))
                    else !spoken && choice != null
                if (!ok) wrong++
                results.put(
                    obj(
                        "question" to fixture.getString("q"),
                        "suggested" to input.has("possibleWording"),
                        "action" to choice?.action?.name,
                        "answer" to line,
                        "hit" to (spoken && library.audio(line) != null),
                        "ok" to ok,
                    )
                )
            }
            assertEquals(0, wrong)
        } finally {
            keys.save("")
            file.delete()
            File(ctx.cacheDir, "qa-replies-results.json").writeText(results.toString())
        }
    }
}
