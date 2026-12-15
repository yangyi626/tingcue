package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class ListeningTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val question by lazy {
        val bytes = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        ShortArray(samples.remaining()) { samples.get() }
    }

    private var onsets = 0

    private fun replay(input: ShortArray): List<Int> {
        val ended = mutableListOf<Int>()
        var at = 0
        val events =
            object : CaptureEvents {
                override fun ready() {}

                override fun onset() {
                    onsets++
                }

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    // End-of-input flush cannot deliver a live suggestion.
                    if (!continued && at < input.size) ended.add(pcm.size / 2)
                }
            }
        Capture(ctx, events).process { block ->
            val n = minOf(block.size, input.size - at)
            input.copyInto(block, 0, at, at + n)
            at += n
            n
        }
        return ended
    }

    @Test
    fun noPhantomAsrForFaintStartupAndQuietSpeechStillSurvives() {
        val floor = ShortArray(question.size) { (question[it].toInt() / 2048).toShort() }
        val voice = ShortArray(question.size) { (question[it].toInt() / 128).toShort() }
        val sent = mutableListOf<ByteArray>()
        var first = 0
        val early =
            EarlyTranscript(java.util.concurrent.Executor { it.run() }) { pcm, _ ->
                sent.add(pcm)
                "synthetic"
            }
        val capture =
            Capture(
                ctx,
                object : CaptureEvents {
                    override fun ready() {}

                    override fun onset() {
                        first++
                    }

                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) {
                        val pending = early.take(continued)
                        if (pending == null || pending.token.cancelled) sent.add(asrInput(pcm))
                    }
                },
            )
        capture.earlyTranscript = early
        val input =
            floor +
                ShortArray(recordingRate) +
                voice +
                ShortArray(recordingRate) +
                floor +
                ShortArray(recordingRate)
        val split = (floor.size + recordingRate + voice.size + recordingRate)
        var i = 0
        var cut = false
        capture.decodeFrames {
            if (i == input.size) null
            else if (i == split && !cut) {
                cut = true
                Frame(ShortArray(0), 0, 0, i.toLong())
            } else {
                val n = minOf(640, (if (i < split) split else input.size) - i)
                val audio = input.copyOfRange(i, i + n)
                Frame(audio, n, 0, i.toLong()).also { i += n }
            }
        }
        assertEquals(1, first)
        assertEquals(1, sent.size)
        val raw = ByteBuffer.wrap(sent.single()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val actual = ShortArray(raw.remaining()) { raw.get() }
        fun trim(data: ShortArray) =
            data.copyOfRange(
                data.indexOfFirst { it.toInt() != 0 },
                data.indexOfLast { it.toInt() != 0 } + 1,
            )
        assertArrayEquals(trim(voice), trim(actual))
    }

    @Test
    fun separateTwoQuestionsOverContinuousHum() {
        val input =
            ShortArray(24 * recordingRate) {
                (390 * sin(2 * Math.PI * 180 * it / recordingRate)).toInt().toShort()
            }
        for (s in listOf(3, 14)) question.forEachIndexed { i, v ->
            val j = s * recordingRate + i
            input[j] = (input[j] + v.toInt()).coerceIn(-32768, 32767).toShort()
        }
        val turns = replay(input)
        assertEquals(turns.toString(), 2, turns.size)
        assertTrue(turns.toString(), turns.all { it >= recordingRate * 3 })
    }

    @Test
    fun fourMinuteSessionResumesAfterLongQuietInterval() {
        val input = ShortArray(240 * recordingRate)
        for (s in listOf(2, 30, 79, 225)) question.copyInto(input, s * recordingRate)
        val turns = replay(input)
        assertEquals(turns.toString(), 4, turns.size)
        assertTrue(turns.toString(), turns.all { it >= recordingRate * 3 })
    }

    @Test
    fun humStartingAfterDeviceNoiseIsNotAQuestion() {
        val unwanted = mutableListOf<String>()
        for (start in listOf(160, 280, 360, 480)) for (frequency in listOf(150, 180, 220)) {
            val input =
                ShortArray(2 * recordingRate) { i ->
                    if (i < start * 16) ((i * 13) % 15 - 7).toShort()
                    else
                        (780 * sin(2 * Math.PI * frequency * (i - start * 16) / recordingRate))
                            .toInt()
                            .toShort()
                }
            val ended = replay(input)
            if (ended.isNotEmpty()) unwanted.add("$start/$frequency=$ended")
        }
        assertTrue(unwanted.toString(), unwanted.isEmpty())
    }

    @Test
    fun steadyHumWithoutSpeechProducesNoTurn() {
        val input =
            ShortArray(9 * recordingRate) {
                (390 * sin(2 * Math.PI * 180 * it / recordingRate)).toInt().toShort()
            }
        assertTrue(replay(input).isEmpty())
        assertEquals(0, onsets)
    }

    @Test
    fun openingDeviceIsNotEvidenceOfMicrophoneData() {
        val h = ListeningHealth()
        h.opened(100)
        assertEquals("STARTING", h.state(2600))
        assertEquals("NO_FRAMES", h.state(2601))
        h.read(640, 640, 2800)
        assertEquals("STARTING", h.state(2800))
        assertTrue(h.metrics().isNull("firstSignalMs"))
        h.read(1280, 0, 2840)
        h.read(1920, 0, 2880)
        assertEquals("LISTENING", h.state(2880))
        assertEquals(2700, h.metrics().getInt("firstFrameMs"))
        assertEquals(2740, h.metrics().getInt("firstSignalMs"))
    }

    @Test
    fun firstNonzeroFrameIsNotProofOfAnOpenAudioPath() {
        val h = ListeningHealth()
        h.opened(0)
        h.read(640, 0, 40, true)
        assertEquals("STARTING", h.state(40))
        assertEquals(40, h.metrics().getInt("firstSignalMs"))
        assertTrue(h.metrics().isNull("firstLevelMs"))
        h.read(48000, 0, 3000, true)
        h.frame(48000, 640, false)
        assertEquals("FAINT", h.state(3000))
        h.read(48640, 0, 3040, false)
        assertEquals("LISTENING", h.state(3040))
        h.reopened()
        h.read(49280, 0, 3080, true)
        assertEquals("STARTING", h.state(3080))
        h.read(49920, 0, 3120, false)
        assertEquals("LISTENING", h.state(3120))
        assertEquals(3040, h.metrics().getInt("firstLevelMs"))
    }

    @Test
    fun reportMutedInputAndBacklogSeparately() {
        val h = ListeningHealth()
        assertEquals("STARTING", h.state(0))
        h.read(48000, 48000, 3000)
        assertEquals("ZERO", h.state(3000))
        assertEquals("NO_FRAMES", h.state(5600))
        h.read(96000, 0, 6000)
        assertEquals("BEHIND", h.state(6000))
        h.frame(96000, 640, true)
        assertEquals("SPEECH", h.state(6000))
        h.read(128000, 0, 8000)
        h.frame(128000, 640, false)
        assertEquals("LISTENING", h.state(8000))
        val log = TurnDiagnostics(false, false)
        log.health = h
        val info = log.report().getJSONObject("listening")
        assertEquals(3000, info.getInt("longestZeroMs"))
        assertEquals(6000, info.getInt("lastSpeechMs"))
        assertEquals(40, info.getInt("speechMs"))
    }

    @Test
    fun suppressedRestartCanRecoverAfterTheRestrictionEnds() {
        val watchdog = InputWatchdog()
        val muteChecks = mutableListOf<Long>()
        val restarts = mutableListOf<Long>()
        val zeros = ShortArray(640)
        for (frame in 1..500) {
            val now = 40L * frame
            if (
                watchdog.shouldRestart(zeros, 640, now) {
                    muteChecks.add(now)
                    now < 6000L
                }
            )
                restarts.add(now)
        }
        assertEquals(1, restarts.size)
        assertTrue(restarts.single() in 6000L..7500L)
        assertTrue(muteChecks.size in 2..6)
    }

    @Test
    fun quietInputInspectionIsBoundedAndCannotFailCapture() {
        val health = ListeningHealth()
        var calls = 0
        fun frame(i: Int, quiet: Boolean) {
            health.read(i * 640L, 0, i * 40L, quiet) {
                if (++calls == 1) throw SecurityException("private")
                InputPolicy.SILENCED
            }
        }
        for (i in 1..74) frame(i, true)
        assertEquals(0, calls)
        for (i in 75..100) frame(i, true)
        assertEquals(1, calls)
        assertEquals("UNKNOWN", health.metrics().getString("faintPolicy"))
        assertFalse(health.metrics().toString().contains("private"))
        frame(101, false)
        for (i in 102..205) frame(i, true)
        assertEquals(2, calls)
        assertEquals("SILENCED", health.metrics().getString("faintPolicy"))
        assertEquals(listOf(QuietSpan(101 * 640L, 201 * 640L, false)), health.bookmarks(201 * 640L))
        assertTrue(health.bookmarks(150 * 640L).isEmpty())
    }

    @Test
    fun lowNonzeroFloorIsVisibleButNeverRestartsTheRecorder() {
        val health = ListeningHealth()
        val watchdog = InputWatchdog()
        health.opened(0)
        fun frame(i: Int, peak: Int): String {
            val data = ShortArray(640) { if (it % 2 == 0) peak.toShort() else (-peak).toShort() }
            val now = i * 40L
            assertFalse(watchdog.shouldRestart(data, 640, now) { false })
            health.read(watchdog.total, watchdog.silentSamples, now, watchdog.nearSilent)
            health.frame(watchdog.total, 640, false)
            return health.state(now)
        }
        assertEquals("LISTENING", frame(1, 32))
        for (i in 2..75) assertEquals("LISTENING", frame(i, if (i % 2 == 0) 0 else 2))
        for (i in 76..150) assertEquals("FAINT", frame(i, 4))
        assertEquals("LISTENING", frame(151, 17))
        assertEquals(5960, health.metrics().getInt("longestFaintMs"))
        assertEquals(40, health.metrics().getInt("longestFaintStartMs"))
    }

    @Test
    fun quietFadeBeforeFlatlineRestartsOnceUnlessMuted() {
        for (muted in listOf(false, true)) {
            val wd = InputWatchdog()
            val restarts =
                (1..1200).filter { i ->
                    val data =
                        ShortArray(640) {
                            when {
                                i <= 28 -> 1100
                                i <= 30 -> 12
                                else -> 0
                            }
                        }
                    wd.shouldRestart(data, 640, 40L * i) { muted }
                }
            assertEquals(if (muted) emptyList<Int>() else listOf(230), restarts)
        }
    }

    @Test
    fun reviewCannotPromoteBackgroundOrForceRepliesOnError() {
        val q = "预算减少一半拟建议先保留什么功能"
        val note = TurnAction.NOTE
        for (action in
            listOf(TurnAction.DROP, TurnAction.BACKGROUND, TurnAction.REPLY)) assertEquals(
            action,
            ReplyReview.decide(q, action) { error("unnecessary call") },
        )
        for (text in
            listOf(
                "我觉得先交初稿",
                "王经理请你说说怎么办",
                "如何取舍？我认为先做小范围试点",
                "哪个方案最好我选第一个",
                "小李，你建议先保留什么功能",
                "预算不足，你觉得",
                "大家怎么看先别回答",
                "should we",
            )) assertEquals(
            note,
            ReplyReview.decide(text, note) { throw AssertionError("unnecessary call") },
        )
        assertEquals(note, ReplyReview.decide(q, note) { throw java.io.InterruptedIOException() })
        assertEquals(note, ReplyReview.decide(q, note) { note })
        assertEquals(TurnAction.REPLY, ReplyReview.decide(q, note) { TurnAction.REPLY })
        assertTrue(ReplyReview.retryAfterWait(q, false))
        assertTrue(ReplyReview.retryAfterWait("我觉得先做小范围试点，你们觉得呢", false))
        assertFalse(ReplyReview.retryAfterWait(q, true))
        assertFalse(ReplyReview.retryAfterWait("让我先说完", false))
    }

    @Test
    fun onlineSpeakingOpportunities() {
        val file = java.io.File(ctx.cacheDir, "qa-uncertain-key")
        org.junit.Assume.assumeTrue("Optional synthetic online cases", file.isFile)
        val keys = Credentials(ctx, "qa-listen")
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            val cases =
                listOf(
                    "预算减少一半拟建议先保留什么功能" to true,
                    "预算减少一半李建议先保留什么功能" to true,
                    "你觉得我们应该先解决哪个问题为什么" to true,
                    "大家怎么看，哪个风险最值得先解决" to true,
                    "小王，请你说说预算减少一半先保留什么功能" to false,
                    "应该先保留什么功能我觉得先保留支付就够了" to false,
                    "他说他不知道怎么做，我觉得可以先试试" to false,
                    "这次会议决定预算初稿周五提交" to false,
                    "欢迎来到直播间点关注领优惠券" to false,
                    "你觉得" to false,
                    "这个问题怎么解决，先别回答" to false,
                    "这个方案最大的风险是什么" to true,
                    "如果只能选一个我们先做哪项" to true,
                    "王经理请你谈谈应该怎么做" to false,
                    "我问他下一步应该怎么做他说他要先征求财务意见" to false,
                    "你要喝什么奶茶我下楼帮你买" to false,
                )
            val errors = mutableListOf<Int>()
            cases.forEachIndexed { i, (q, expected) ->
                val input = obj("topic" to "试点预算", "previous" to "", "utterance" to q)
                val first = TurnAction.valueOf(agent.generate("relevance", input, "zh"))
                val actual =
                    ReplyReview.decide(q, first) {
                        TurnAction.valueOf(agent.generate("review", input, "zh"))
                    }
                android.util.Log.i("ReviewTest", "case=$i $first -> $actual")
                if ((actual == TurnAction.REPLY) != expected) errors.add(i)
            }
            assertTrue("Misclassified synthetic cases: $errors", errors.isEmpty())
        } finally {
            file.delete()
            keys.save("")
        }
    }
}
