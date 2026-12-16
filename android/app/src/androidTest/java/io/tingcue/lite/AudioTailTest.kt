package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class AudioTailTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext

    private fun question(name: String = "budget-question.pcm"): ShortArray {
        val raw = ins.context.assets.open(name).use { it.readBytes() }
        return samples(raw)
    }

    private fun samples(raw: ByteArray): ShortArray {
        require(raw.isNotEmpty() && raw.size % 2 == 0)
        val shorts = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(shorts.remaining()) { shorts.get() }
    }

    @Test
    fun tentativeUploadKeepsSpeechAndSkipsTheMidSentencePause() {
        for (name in listOf("budget-question.pcm", "budget-half.pcm")) checkSpeech(question(name))
    }

    @Test
    fun stopWithQueuedSpeechPreservesBothRecordingAndAsrThroughLastSample() {
        for (name in listOf("budget-question.pcm", "budget-half.pcm")) {
            val speech = question(name)
            val last = speech.indexOfLast { it.toInt() != 0 }
            val expected = speech.copyOfRange(speech.indexOfFirst { it.toInt() != 0 }, last + 1)
            for (backlog in listOf(1, 5231, 16001, 48000)) {
                val original = ShortArray(recordingRate + 91) + speech.copyOf(last + 1)
                val saved = ShortArray(original.size)
                var copied = 0
                val frames =
                    InputFrames({ data, n ->
                        data.copyInto(saved, copied, 0, n)
                        copied += n
                    })
                var at = 0
                var stop = false
                MicPump({ at / 16L }, { stop = true })
                    .run(
                        stopped = { stop },
                        read = { block, offset ->
                            val end = if (stop) original.size else original.size - backlog
                            val count = minOf(end - at, block.size - offset)
                            original.copyInto(block, offset, at, at + count)
                            at += count
                            count
                        },
                        restricted = { false },
                        emit = { block, n, ms ->
                            frames.push(block, n, ms)
                            false
                        },
                        cut = { error("cut") },
                        reopen = { error("reopen") },
                    )
                val sent = mutableListOf<ShortArray>()
                Capture(
                        ctx,
                        object : CaptureEvents by events {
                            override fun final(
                                end: Long,
                                continued: Boolean,
                                pcm: ByteArray,
                                range: LongRange,
                            ) {
                                assertFalse(continued)
                                sent.add(samples(asrInput(pcm)))
                            }
                        },
                    )
                    .decodeFrames { frames.next { true } }
                assertEquals(original.size, copied)
                assertArrayEquals(original, saved)
                assertArrayEquals("$name/$backlog", expected, sent.single())
            }
        }
    }

    @Test
    fun scenePreservesRawSpeech() {
        val fixture = java.io.File(ctx.cacheDir, "qa-scene.pcm")
        org.junit.Assume.assumeTrue(fixture.isFile)
        checkSpeech(samples(fixture.readBytes()))
    }

    private fun checkSpeech(speech: ShortArray) {
        val brief = speech.size < 2 * recordingRate
        for (shift in listOf(0, 160, 320, 480)) {
            val input = ShortArray(16000 + shift) + speech + ShortArray(16000)
            val frames = InputFrames(null)
            var finals = 0
            val probes = mutableListOf<ByteArray>()
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { pcm, _ ->
                    probes.add(pcm)
                    "test"
                }
            var ticket: EarlyTranscript.Ticket? = null
            val capture =
                Capture(
                    ctx,
                    object : CaptureEvents by events {
                        override fun final(
                            end: Long,
                            continued: Boolean,
                            pcm: ByteArray,
                            range: LongRange,
                        ) {
                            ticket = early.take(continued)
                            finals++
                            assertFalse(DigitalBreaks.damaged(pcm))
                            val full = asrInput(pcm)
                            if (!brief || ticket != null) {
                                assertEquals(1, probes.size)
                                assertEquals(brief, requireNotNull(ticket).shortDigital)
                                assertFalse(requireNotNull(ticket).token.cancelled)
                                assertArrayEquals(full, probes.single())
                            } else assertTrue(probes.isEmpty())
                            val first = input.indexOfFirst { it.toInt() != 0 }
                            val last = input.indexOfLast { it.toInt() != 0 }
                            val sent =
                                ByteBuffer.wrap(probes.singleOrNull() ?: full)
                                    .order(ByteOrder.LITTLE_ENDIAN)
                                    .asShortBuffer()
                            val raw = ShortArray(sent.remaining()) { sent.get() }
                            assertArrayEquals(
                                input.copyOfRange(first, last + 1),
                                raw.copyOfRange(0, last - first + 1),
                            )
                            for (i in (last - first + 1) until raw.size) assertEquals(
                                0,
                                raw[i].toInt(),
                            )
                        }
                    },
                )
            capture.earlyTranscript = early
            push(frames, input)
            capture.decodeFrames { frames.next { true } }
            assertEquals(1, finals)
            if (!brief) assertEquals("test", requireNotNull(ticket).result())
        }
    }

    @Test
    fun nearDigitalSilenceSavesTimeButTheQuietLastWordStillWins() {
        // The second sample has ~185 ms of irregular noise after speech.
        // Preserve these samples too, even at the cost of less overlap.
        for (name in listOf("budget-half.pcm", "budget-question.pcm")) {
            val q = question(name)
            val speech =
                q.copyOfRange(
                    q.indexOfFirst { it.toInt() != 0 },
                    q.indexOfLast { it.toInt() != 0 } + 1,
                )
            for (noise in listOf(1, 3, 5)) for (extra in listOf(false, true)) {
                val input =
                    ShortArray(recordingRate + speech.size + recordingRate) {
                        ((it * 173) % (2 * noise + 1) - noise).toShort()
                    }
                speech.copyInto(input, recordingRate)
                val onset =
                    recordingRate + speech.size + 16 * (if (name == "budget-half.pcm") 300 else 190)
                // A quiet ending not necessarily detected by VAD, after tentative upload.
                if (extra)
                    for (i in onset until onset + 800) input[i] =
                        (if (i % 2 == 0) 25 else -25).toShort()
                val frames = InputFrames(null)
                val probes = mutableListOf<ByteArray>()
                val early =
                    EarlyTranscript(java.util.concurrent.Executor { it.run() }) { pcm, _ ->
                        probes.add(pcm)
                        "draft"
                    }
                var resolved = false
                val capture =
                    Capture(
                        ctx,
                        object : CaptureEvents by events {
                            override fun final(
                                end: Long,
                                continued: Boolean,
                                pcm: ByteArray,
                                range: LongRange,
                            ) {
                                val ticket = early.take(continued)
                                // With a noisy tail the last sound can arrive before
                                // the speculative window opens. Never use a stale result.
                                if (name == "budget-half.pcm" || !extra) assertNotNull(ticket)
                                assertEquals(if (ticket == null) 0 else 1, probes.size)
                                assertEquals(!extra, ticket != null && !ticket.token.cancelled)
                                val sent = samples(if (extra) asrInput(pcm) else probes.single())
                                val padding = samples(pcm).indexOfFirst { it.toInt() != 0 }
                                val first = recordingRate - range.first.toInt() - padding
                                assertArrayEquals(
                                    speech,
                                    sent.copyOfRange(first, first + speech.size),
                                )
                                if (extra) {
                                    val i = onset - range.first.toInt() - padding
                                    assertArrayEquals(
                                        input.copyOfRange(onset, onset + 800),
                                        sent.copyOfRange(i, i + 800),
                                    )
                                } else {
                                    val leadMs =
                                        (pcm.size - probes.single().size - padding * 2) / 32
                                    android.util.Log.i(
                                        "TingCueDitherTest",
                                        "floor=$noise leadMs=$leadMs",
                                    )
                                    assertTrue(
                                        "$name floor=$noise leadMs=$leadMs",
                                        leadMs >= if (name == "budget-half.pcm") 160 else 40,
                                    )
                                }
                                resolved = true
                            }
                        },
                    )
                capture.earlyTranscript = early
                push(frames, input)
                capture.decodeFrames { frames.next { true } }
                assertTrue(resolved)
            }
        }
    }

    @Test
    fun aCutInsideTheLastSyllableDiffersFromAFadeOrAGatedPause() {
        val speech = question()
        for (mode in listOf("cut", "fade", "whole", "gated", "hum")) {
            for (shift in listOf(0, 160, 320, 480)) {
                val start = recordingRate + shift
                val length = if (mode == "whole") speech.size else 3540 * 16
                val input =
                    ShortArray(start + length + recordingRate) { i ->
                        val pos = i - start
                        val v = if (pos in 0 until length) speech[pos].toInt() else 0
                        val hum =
                            if (mode == "gated") 0
                            else
                                (390 * kotlin.math.sin(2 * Math.PI * 180 * i / recordingRate))
                                    .toInt()
                        when {
                            pos >= length -> if (mode == "hum") hum else 0
                            mode == "fade" && length - pos <= 640 ->
                                (v + hum) * (length - pos) / 640
                            else -> v + hum
                        }.toShort()
                    }
                val frames = InputFrames(null)
                push(frames, input)
                uploads.clear()
                Capture(ctx, events).decodeFrames { frames.next { true } }
                val pcm = uploads.single()
                assertEquals("$mode / $shift", mode == "cut", abruptAudioTail(pcm))
            }
        }
    }

    @Test
    fun briefClicksInAKnownHumDoNotCancelButAWeakEndingStillDoes() {
        for (freq in listOf(120, 180, 230)) {
            for (mode in
                listOf("click", "weak", "vowel", "spaced", "resume", "unknown", "frequency")) {
                val detector = SteadyBackground()
                val early =
                    EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ -> "sent" }
                var calls = 0
                for (i in 0..75) {
                    val changed = i == 72
                    val block =
                        ShortArray(640) { j ->
                            val f = if (changed && mode == "frequency") freq + 45 else freq
                            val x =
                                (780 * kotlin.math.sin(2 * Math.PI * f * (i * 640 + j) / 16000))
                                    .toInt()
                            if (!changed) x.toShort()
                            else
                                when (mode) {
                                    "click" -> if (j in 210..221) (x / 2) else x
                                    "weak" ->
                                        if (j in 200..210) x + (if (j % 2 == 0) 14 else -14) else x
                                    "vowel" ->
                                        x +
                                            (110 * kotlin.math.sin(2 * Math.PI * 400 * j / 16000))
                                                .toInt()
                                    "spaced" -> if (j == 200 || j == 260) x / 2 else x
                                    else -> x
                                }.toShort()
                        }
                    if (i < 16 && mode == "unknown") continue
                    val rms = kotlin.math.sqrt(block.sumOf { it.toDouble() * it } / 640) / 32768
                    val voice = i in 16..65 || (changed && mode == "resume")
                    val matched = detector.frame(block, 640, i >= 16, voice, rms)
                    if (i > 65)
                        early.frame(if (voice) 0 else (i - 65) * 640, i * 640, matched) {
                            calls++
                            byteArrayOf(1, 2)
                        }
                }
                val ticket = early.take(false)
                assertEquals(mode, if (mode == "unknown") 0 else 1, calls)
                if (mode == "unknown") assertNull(ticket)
                else
                    assertEquals(
                        "$mode/$freq",
                        mode != "click",
                        requireNotNull(ticket).token.cancelled,
                    )
            }
        }
    }

    @Test
    fun stationaryHumIsNotPermissionToDropAQuietEnding() {
        for (freq in listOf(60, 120, 180, 247)) {
            val detector = SteadyBackground()
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ -> "fixture" }
            var calls = 0
            fun block(
                n: Int,
                turn: Boolean,
                voice: Boolean = false,
                changed: Boolean = false,
            ): Boolean {
                val data =
                    ShortArray(640) { i ->
                        val x =
                            (390 * kotlin.math.sin(2 * Math.PI * freq * (n * 640 + i) / 16000))
                                .toInt()
                        (if (changed && i in 225..428) x + (if (i % 2 == 0) 20 else -20) else x)
                            .toShort()
                    }
                val rms = kotlin.math.sqrt(data.sumOf { it.toDouble() * it } / 640) / 32768
                return detector.frame(data, 640, turn, voice, rms)
            }
            for (i in 0..16) assertFalse(block(i, false))
            for (i in 17..80) assertFalse(block(i, true, true))
            for (i in 81..90) early.frame(
                (i - 80) * 640,
                50000,
                block(i, true, changed = i == 87),
            ) {
                calls++
                byteArrayOf(1, 2)
            }
            assertEquals("frequency=$freq", 1, calls)
            assertTrue(requireNotNull(early.take(false)).token.cancelled)
            detector.reset()
            repeat(12) { assertFalse(block(it, true)) }
        }
    }

    @Test
    fun learnedHumCanStartEarlierWithoutChangingTheSpeechSamples() {
        val source = question()
        val input =
            ShortArray(32000 + source.size) {
                (390 * kotlin.math.sin(2 * Math.PI * 180 * it / recordingRate)).toInt().toShort()
            }
        for (i in source.indices) input[i + 16000] =
            (input[i + 16000] + source[i]).coerceIn(-32768, 32767).toShort()
        val sent = mutableListOf<ByteArray>()
        val early =
            EarlyTranscript(java.util.concurrent.Executor { it.run() }) { pcm, _ ->
                sent.add(pcm)
                "fixture"
            }
        var checked = 0
        val capture =
            Capture(
                ctx,
                object : CaptureEvents by events {
                    override fun final(
                        end: Long,
                        continued: Boolean,
                        pcm: ByteArray,
                        range: LongRange,
                    ) {
                        val ticket = requireNotNull(early.take(continued))
                        assertFalse(ticket.token.cancelled)
                        val clip = sent.single()
                        val start = range.first.toInt()
                        val last = 16000 + source.indexOfLast { it.toInt() != 0 }
                        assertTrue(start <= 16000 && start + clip.size / 2 > last)
                        assertArrayEquals(pcm.copyOfRange(0, clip.size), clip)
                        assertTrue("expected a head start", pcm.size - clip.size >= 1280)
                        checked++
                    }
                },
            )
        capture.earlyTranscript = early
        val frames = InputFrames(null)
        push(frames, input)
        capture.decodeFrames { frames.next { true } }
        assertEquals(1, checked)
    }

    @Test
    fun compareUploadAgainstTheKnownLastSample() {
        for (name in listOf("budget-question.pcm", "budget-half.pcm")) for (hum in
            listOf(true, false)) for (shift in listOf(0, 160, 320, 480)) {
            val source = question(name)
            val start = recordingRate + shift
            val first = start + source.indexOfFirst { it.toInt() != 0 }
            val last = start + source.indexOfLast { it.toInt() != 0 }
            val pcm =
                ShortArray(start + source.size + recordingRate) { i ->
                    val background =
                        if (hum)
                            (390 * kotlin.math.sin(2 * Math.PI * 180 * i / recordingRate)).toInt()
                        else 0
                    (background + (source.getOrNull(i - start)?.toInt() ?: 0))
                        .coerceIn(-32768, 32767)
                        .toShort()
                }
            val frames = InputFrames(null)
            for (i in pcm.indices step 640) {
                val part = pcm.copyOfRange(i, minOf(i + 640, pcm.size))
                frames.push(part, part.size, (i + part.size) / 16L)
            }
            var at = 0L
            var sentAt = 0L
            var sent = byteArrayOf()
            var count = 0
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { data, _ ->
                    sentAt = at
                    sent = data
                    "fixture"
                }
            val capture =
                Capture(
                    ctx,
                    object : CaptureEvents by events {
                        override fun final(
                            end: Long,
                            continued: Boolean,
                            pcmBytes: ByteArray,
                            range: LongRange,
                        ) {
                            count++
                            val job = early.take(continued)
                            val used = job != null && !job.token.cancelled
                            val uploaded = samples(if (used) sent else asrInput(pcmBytes))
                            val offset =
                                range.first.toInt() +
                                    samples(pcmBytes).indexOfFirst { it.toInt() != 0 }
                            assertTrue(
                                "$name/$hum/$shift",
                                offset <= first && offset + uploaded.size > last,
                            )
                            assertArrayEquals(
                                pcm.copyOfRange(first, last + 1),
                                uploaded.copyOfRange(first - offset, last - offset + 1),
                            )
                            val submitted = if (used) sentAt else at
                            assertTrue(at - end >= 400)
                            android.util.Log.i(
                                "TingCueEndTest",
                                "$name,$hum,$shift,${last/16},$end,$submitted,$at,${job?.token?.cancelled==true}",
                            )
                        }
                    },
                )
            capture.earlyTranscript = early
            capture.decodeFrames { frames.next { true }?.also { at = it.at } }
            assertEquals(1, count)
        }
    }

    @Test
    fun acceleratedUploadNeverRelaxesTheSignalCheck() {
        for (change in listOf("weak", "voice", "cut", "none")) {
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ -> "tentative" }
            var calls = 0
            early.frame(0, 48000, true, settled = true) { error("VAD still voiced") }
            for (i in 1..10) {
                val altered = i == 8
                early.frame(
                    if (altered && change == "voice") 0 else i * 640,
                    48000 + i * 640,
                    true,
                    settled = !(altered && change == "weak"),
                ) {
                    assertEquals(1, i)
                    calls++
                    byteArrayOf(1, 2)
                }
            }
            val ticket = requireNotNull(early.take(change == "cut"))
            assertEquals(1, calls)
            assertTrue(ticket.accelerated)
            assertEquals(change != "none", ticket.token.cancelled)
            assertEquals(
                when (change) {
                    "weak" -> EarlyTranscript.Discard.SIGNAL_CHANGE
                    "voice" -> EarlyTranscript.Discard.SPEECH
                    "cut" -> EarlyTranscript.Discard.CUT
                    else -> null
                },
                ticket.reason,
            )
        }
    }

    @Test
    fun shortFollowupsNeverUseToneOrEstimatedSilenceAlone() {
        for (age in listOf(12000, 16000, 31360)) {
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ ->
                    error("extra ASR")
                }
            for (n in 1..10) early.frame(n * 640, age + n * 640, true, settled = true) {
                error("short follow-up must not launch tentative ASR")
            }
            assertNull(early.take(false))
        }
    }

    @Test
    fun shortDigitalTailCanOverlapOnlyTheEndpointAndNeverSurvivesNewSamples() {
        for (mode in listOf("complete", "correction", "weak", "cut", "tooShort", "late")) {
            val span = if (mode == "tooShort") 15200 else 16640
            var calls = 0
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ ->
                    calls++
                    "下周五提交吗"
                }
            for (n in 1..10) {
                val resumed = mode == "correction" && n == 7
                val zeros =
                    when {
                        resumed || (mode == "weak" && n == 7) -> 0
                        mode == "late" -> maxOf(0, n - 4) * 640
                        else -> n * 640
                    }
                early.frame(
                    if (resumed) 0 else n * 640,
                    span + n * 640,
                    true,
                    settled = true,
                    zeroTail = zeros,
                ) {
                    assertEquals(5, n)
                    byteArrayOf(1, 2)
                }
            }
            val ticket = early.take(mode == "cut")
            if (mode == "tooShort" || mode == "late") {
                assertNull(ticket)
                assertEquals(0, calls)
            } else {
                assertTrue(requireNotNull(ticket).shortDigital)
                assertEquals(1, calls)
                assertEquals(mode != "complete", ticket.token.cancelled)
                val metrics = TurnMetrics(0)
                metrics.asr(16000, ticket)
                assertTrue(
                    metrics
                        .appendTo(obj("timings" to obj()))
                        .getJSONObject("timings")
                        .has("briefAsrMs")
                )
            }
        }
    }

    @Test
    fun shortBreathDoesNotConsumeTheNextQuestionPrefetch() {
        val early = EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ -> "full" }
        for (n in 1..9) early.frame(640 * n, 16000 + 640 * n, true) { error("early breath") }
        early.frame(0, 23040, false) { error("speech resumed") }
        early.frame(3200, 48000, true) { byteArrayOf(1, 2) }
        assertEquals("full", requireNotNull(early.take(false)).result())
    }

    @Test
    fun resumedSpeechAndForcedCutsDiscardThePrefix() {
        repeat(3) { mode ->
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ -> "prefix" }
            early.frame(3200, 48000, true) { byteArrayOf(1, 2) }
            if (mode != 2)
                early.frame(if (mode == 0) 0 else 3840, 48640, mode == 0) { error("extra request") }
            val ticket = requireNotNull(early.take(mode == 2))
            assertTrue(ticket.token.cancelled)
            val reason = listOf("SPEECH", "SIGNAL_CHANGE", "CUT")[mode]
            val metrics = TurnMetrics(0L)
            metrics.asr(4, ticket)
            val report = metrics.appendTo(obj("timings" to obj()))
            assertEquals(reason, report.getString("discardReason"))
            assertEquals(1, report.getInt("discardedAsr"))
            repeat(3) {
                early.frame(3200, 48000, true) { error("must back off after discarded ASR") }
                assertNull(early.take(false))
            }
            early.frame(3200, 48000, true) { byteArrayOf(1, 2) }
            assertEquals("prefix", requireNotNull(early.take(false)).result())
        }
    }

    private val uploads = mutableListOf<ByteArray>()
    private val gaps = mutableListOf<Long>()
    private val events =
        object : CaptureEvents {
            override fun ready() {}

            override fun onset() {}

            override fun decoderGap(start: Long, count: Long) {
                gaps.add(count)
            }

            override fun final(end: Long, continued: Boolean, pcm: ByteArray, range: LongRange) {
                uploads.add(pcm)
            }
        }

    private fun push(frames: InputFrames, input: ShortArray) {
        for (start in input.indices step 640) {
            val part = input.copyOfRange(start, minOf(start + 640, input.size))
            frames.push(part, part.size, 0)
        }
    }

    @Test
    fun lastWordSurvivesImmediateStopAndQuietInput() {
        val original = question()
        val trimmed =
            original.copyOf(original.indexOfLast { kotlin.math.abs(it.toInt()) > 100 } + 1)
        for (shift in listOf(0, 160, 320, 480, 640, 3200, 8192, 16000)) {
            val input =
                ShortArray(shift) +
                    ShortArray(trimmed.size) {
                        (trimmed[it] / (if (shift % 320 == 0) 20 else 1)).toShort()
                    }
            val frames = InputFrames(null)
            push(frames, input)
            uploads.clear()
            Capture(ctx, events).decodeFrames { frames.next { true } }
            val raw =
                ByteBuffer.wrap(uploads.single()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val sent = ShortArray(raw.remaining()) { raw.get() }
            assertTrue("offset $shift", sent.size >= trimmed.size)
            assertArrayEquals(input.copyOfRange(input.size - sent.size, input.size), sent)
        }
    }

    @Test
    fun alternateVoicePreservesBothClausesForCloudTranscription() {
        val source = question("budget-half.pcm")
        val first = source.indexOfFirst { kotlin.math.abs(it.toInt()) > 100 }
        val last = source.indexOfLast { kotlin.math.abs(it.toInt()) > 100 }
        val input = ShortArray(16000) + source + ShortArray(16000)
        val frames = InputFrames(null)
        push(frames, input)
        Capture(ctx, events).decodeFrames { frames.next { true } }
        val buffer =
            ByteBuffer.wrap(uploads.single()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val raw = ShortArray(buffer.remaining()) { buffer.get() }
        val begin = raw.indexOfFirst { kotlin.math.abs(it.toInt()) > 100 }
        val stop = raw.indexOfLast { kotlin.math.abs(it.toInt()) > 100 }
        assertEquals("The first or last syllable was cut", last - first, stop - begin)
        assertArrayEquals(source.copyOfRange(first, last + 1), raw.copyOfRange(begin, stop + 1))
    }

    @Test
    fun flatlineAfterBriefRoomSoundRecoversBeforeTheFirstQuestion() {
        for (burst in listOf(240, 280, 400)) for (amplitude in listOf(8, 310)) {
            val speech = question()
            val original = ShortArray(2200 * 16) + speech + ShortArray(16000)
            for (i in 0 until burst * 16) original[i] =
                if (amplitude == 8)
                    when (i % 93) {
                        in 0..8 -> 8
                        in 9..18 -> -7
                        else -> 0
                    }
                else (amplitude * kotlin.math.sin(i * 0.094)).toInt().toShort()
            val saved = ShortArray(original.size)
            var copied = 0
            val frames =
                InputFrames({ data, n ->
                    data.copyInto(saved, copied, 0, n)
                    copied += n
                })
            val detector = InputWatchdog()
            val log = TurnDiagnostics(true, true)
            val restarts = mutableListOf<Long>()
            var at = 0
            MicPump({ at / 16L }, { error("Unexpected idle read") })
                .run(
                    stopped = { at >= original.size },
                    read = { block, offset ->
                        val n = minOf(block.size - offset, original.size - at)
                        // Simulate a driver stuck at zero until reopened, with 120 ms
                        // startup time on the replacement recorder. Lost input stays lost.
                        if (
                            at < burst * 16 ||
                                restarts.lastOrNull()?.let { at >= (it + 120) * 16 } == true
                        )
                            original.copyInto(block, offset, at, at + n)
                        else block.fill(0, offset, offset + n)
                        at += n
                        n
                    },
                    restricted = { false },
                    emit = { data, n, ms ->
                        frames.push(data, n, ms)
                        detector.shouldRestart(data, n, ms) { false }
                    },
                    cut = frames::cut,
                    reopen = { cause ->
                        assertEquals(InputRecovery.DIGITAL_SILENCE, cause)
                        log.restart(cause, detector.total, detector.silentSamples)
                        restarts += detector.total / 16
                    },
                )
            val eligible = mutableListOf<ShortArray>()
            Capture(
                    ctx,
                    object : CaptureEvents by events {
                        override fun final(
                            end: Long,
                            continued: Boolean,
                            pcm: ByteArray,
                            range: LongRange,
                        ) {
                            if (!continued) {
                                val zeros = samples(pcm).indexOfFirst { it.toInt() != 0 } / 16
                                assertFalse(
                                    "burst=$burst amplitude=$amplitude first=${range.first/16} zeros=$zeros cuts=$restarts",
                                    log.crossesInputGap(range, pcm),
                                )
                                eligible.add(samples(asrInput(pcm)))
                            }
                        }
                    },
                )
                .decodeFrames { frames.next { true } }
            assertEquals(
                "Reopen delay after a ${burst}ms burst",
                listOf(burst + if (amplitude == 8) 1440L else 1200L),
                restarts,
            )
            assertEquals(original.size, copied)
            assertArrayEquals(original, saved)
            fun trimmed(a: ShortArray) =
                a.copyOfRange(
                    a.indexOfFirst { it.toInt() != 0 },
                    a.indexOfLast { it.toInt() != 0 } + 1,
                )
            assertArrayEquals(trimmed(speech), trimmed(eligible.single()))
        }
    }

    @Test
    fun completeOpeningAfterFaintLeadInMustNotBeMarkedAsACut() {
        val speech = question()
        for (lead in listOf(160, 240, 440, 560)) for (pause in listOf(1200, 1280, 1320, 1400)) {
            val at = (lead + pause) * 16
            val input =
                ShortArray(lead * 16) { if (it % 2 == 0) 8 else -8 } +
                    ShortArray(pause * 16) +
                    speech +
                    ShortArray(recordingRate)
            val watchdog = InputWatchdog()
            val log = TurnDiagnostics(true, true)
            val frames = InputFrames(null)
            var cuts = 0
            var calls = 0
            for (i in input.indices step 640) {
                val raw = input.copyOfRange(i, minOf(i + 640, input.size))
                val now = (i + raw.size) / 16L
                frames.push(raw, raw.size, now)
                if (watchdog.shouldRestart(raw, raw.size, now) { false }) {
                    cuts++
                    log.restart(
                        InputRecovery.DIGITAL_SILENCE,
                        watchdog.total,
                        watchdog.silentSamples,
                    )
                    frames.cut()
                }
            }
            val capture =
                Capture(
                    ctx,
                    object : CaptureEvents by events {
                        override fun final(
                            end: Long,
                            continued: Boolean,
                            pcm: ByteArray,
                            range: LongRange,
                        ) {
                            if (continued || log.crossesInputGap(range, pcm)) return
                            val overlap =
                                (minOf(range.last.toInt() + 1, at + speech.size) -
                                    maxOf(range.first.toInt(), at))
                            if (overlap > recordingRate) calls++
                        }
                    },
                )
            capture.decodeFrames { frames.next { true } }
            assertEquals("lead=$lead pause=$pause cuts=$cuts", 1, calls)
            assertEquals("unnecessary reopen at $lead + $pause", 0, cuts)
        }
    }

    @Test
    fun sparseTicksOnlyKeepAnExistingOrdinaryUpload() {
        val ordinary = ShortArray(640) { if (it % 160 == 0) 2 else 0 }
        for (test in
            listOf(
                "sparse",
                "louder",
                "dense",
                "overBudget",
                "resume",
                "cut",
                "noZero",
                "tinyWord",
                "accelerated",
                "short",
                "partial",
            )) {
            val early =
                EarlyTranscript(java.util.concurrent.Executor { it.run() }) { _, _ -> "test" }
            val n = if (test == "short") 3200 else if (test == "accelerated") 1280 else 1920
            val span = if (test == "short") 22000 else 40000
            early.frame(
                n,
                n + span,
                true,
                settled = test == "accelerated" || test == "short",
                zeroTail = if (test == "accelerated" || test == "short") 1920 else 1280,
            ) {
                byteArrayOf(1, 0)
            }
            val pulse =
                when (test) {
                    "partial" -> ordinary.copyOf(400)
                    "louder" -> ordinary.clone().also { it[16] = -3 }
                    "dense" -> ShortArray(640) { if (it < 9) 1 else 0 }
                    "tinyWord" -> ShortArray(640) { if (it % 2 == 0) 1 else -1 }
                    else -> ordinary
                }
            fun tick(at: Int) {
                early.frame(
                    at,
                    span + at,
                    false,
                    previousZeros = if (test == "noZero") 0 else 640,
                    raw = pulse,
                ) {
                    error("second request")
                }
            }
            tick(n + 640)
            early.frame(n + 1280, span + n + 1280, true, zeroTail = 640) { error("second request") }
            tick(n + 1920)
            if (test == "overBudget") {
                early.frame(n + 2560, span + n + 2560, true, zeroTail = 640) {
                    error("second request")
                }
                tick(n + 3200)
            }
            if (test == "resume") early.frame(0, span + 5120, false) { error("resumed") }
            val ticket = requireNotNull(early.take(test == "cut"))
            assertEquals(test, test != "sparse", ticket.token.cancelled)
            if (test == "sparse") {
                assertEquals(8, ticket.sparseSamples)
                val metrics = TurnMetrics(0L)
                metrics.asr(50000, ticket)
                assertEquals(
                    8,
                    metrics.appendTo(obj("timings" to obj())).getInt("sparseTailSamples"),
                )
            }
        }
    }

    @Test
    fun advancingClockDoesNotLetAFrozenMicRunForever() {
        for ((mode, expected) in
            mapOf(
                "MOVING" to 1680L,
                "FAILED" to 1680L,
                "MISSING" to 1680L,
                "STALLED" to 1680L,
                "RATE" to 1680L,
                "JUMP" to 1680L,
            )) {
            var now = 0L
            var queries = 0
            val clock = StartupClock {
                queries++
                val t = now
                when (mode) {
                    "FAILED" -> throw SecurityException()
                    "MISSING" -> null
                    "STALLED" -> StartupClock.Stamp(900, 900_000_000)
                    "RATE" -> StartupClock.Stamp(t * 48, t * 1000000)
                    "JUMP" -> StartupClock.Stamp(t * 16, t * 5000000)
                    else -> StartupClock.Stamp(t * 16, t * 1000000)
                }
            }
            val wd = InputWatchdog(clock)
            val level = ShortArray(640) { if (it % 2 == 0) 8 else -8 }
            val zeros = ShortArray(640)
            val opens = mutableListOf<Long>()
            repeat(1000) {
                now += 40
                if (wd.shouldRestart(if (it < 6) level else zeros, 640, now) { false })
                    opens.add(now)
            }
            assertEquals(mode, listOf(expected), opens)
            assertTrue(mode, queries in 2..6)
            assertEquals(
                when (mode) {
                    "FAILED",
                    "MISSING" -> "UNAVAILABLE"
                    "RATE",
                    "JUMP" -> "INCONSISTENT"
                    else -> mode
                },
                clock.evidence.status,
            )
        }
    }

    @Test
    fun fastProbeOnlyOnTheInitialDropAndNeverDuringPlaybackOrMute() {
        fun run(
            levels: List<Int>,
            silent: Int = 20,
            muted: Boolean = false,
            playing: Boolean = false,
            denied: Boolean = false,
        ): List<Int> {
            val wd = InputWatchdog()
            val all = levels + List(silent) { 0 }
            return all.indices
                .filter { i ->
                    val block =
                        ShortArray(640) {
                            if (it % 2 == 0) all[i].toShort() else (-all[i]).toShort()
                        }
                    wd.shouldRestart(block, 640, (i + 1) * 40L, playing) {
                        if (denied) throw SecurityException()
                        muted
                    }
                }
                .map { it + 1 }
        }
        val floor = List(7) { 360 }
        assertEquals(listOf(37), run(floor, 1000))
        assertEquals(listOf(42), run(List(6) { 8 }, 1000))
        for (frames in 11..16) {
            assertEquals(listOf(frames + 36), run(List(frames) { 8 }, 100))
            assertTrue(run(List(frames) { 8 }, 29).isEmpty())
            assertTrue(run(List(frames) { 8 }, 60, muted = true).isEmpty())
            assertTrue(run(List(frames) { 8 }, 60, playing = true).isEmpty())
        }
        assertTrue(run(List(17) { 8 }, 36).isEmpty())
        assertEquals(listOf(42), run(listOf(9, 9, 9, 10, 0, 9), 100))
        assertEquals(listOf(43), run(listOf(9, 9, 9, 9, 3, 9, 8), 100))
        // Reproduce the quiet lead-in from a normal virtual microphone.
        for (burst in 3..10) {
            assertTrue(run(List(burst) { 8 }, 29).isEmpty())
            assertTrue(run(List(burst) { 8 } + List(25) { 0 } + List(26) { 2000 }, 100).isEmpty())
        }
        assertTrue(run(List(6) { 8 }, 100, muted = true).isEmpty())
        assertTrue(run(List(6) { 8 }, 100, playing = true).isEmpty())
        assertEquals(listOf(37), run(listOf(4, 6, 7, 8, 310, 315, 320), 100))
        assertTrue(run(floor, 29).isEmpty())
        assertTrue(run(floor, 100, muted = true).isEmpty())
        assertTrue(run(floor, 100, denied = true).isEmpty())
        assertTrue(run(floor, 100, playing = true).isEmpty())
        for (signal in
            listOf(
                List(9) { 2 },
                listOf(360, 360),
                floor + 4,
                listOf(1900) + floor,
                floor + 0 + floor,
                List(11) { 360 },
                listOf(300, 120, 900, 540),
            )) {
            assertTrue(run(signal, 35).isEmpty())
        }
    }

    @Test
    fun startupSilenceRecoversOnlyOnceAndRespectsMute() {
        for (muted in listOf(false, true)) {
            val detector = InputWatchdog()
            val zeros = ShortArray(640)
            val restarts =
                (1..1000).filter { detector.shouldRestart(zeros, 640, it * 40L) { muted } }
            assertEquals(if (muted) emptyList<Int>() else listOf(75), restarts)
        }
    }

    @Test
    fun mediaGatingDefersButDoesNotDisableRecovery() {
        for (stuck in listOf(false, true)) {
            val watchdog = InputWatchdog()
            val restarts =
                (1..410).filter { n ->
                    val frame = ShortArray(640) { if (n <= 50) 1500 else 0 }
                    watchdog.shouldRestart(frame, 640, n * 40L, stuck || n in 100..230) { false }
                }
            assertEquals(if (stuck) listOf(350) else listOf(255), restarts)
        }
    }

    @Test
    fun gatedPausesBetweenSpeakersDoNotReopenTheRecorder() {
        val detector = InputWatchdog()
        var frames = 0L
        fun feed(value: Short, count: Int): Int {
            val data = ShortArray(640) { value }
            return (1..count).count {
                detector.shouldRestart(data, data.size, ++frames * 40L) { false }
            }
        }
        repeat(3) {
            assertEquals(0, feed(1800, 60))
            assertEquals(0, feed(0, 100))
        }
        assertEquals(0, feed(0, 49))
        assertEquals(1, feed(0, 1))
        assertEquals(0, feed(0, 900))
    }

    @Test
    fun failedStartupReopenGetsOneMoreChanceAfterABriefBurst() {
        for (level in listOf(10, 1300)) for (muted in listOf(false, true)) {
            val detector = InputWatchdog()
            val restarts =
                (1..650).filter { n ->
                    val value = if (n in 76..88 || n in 164..175) level else 0
                    detector.shouldRestart(ShortArray(640) { value.toShort() }, 640, n * 40L) {
                        muted && n > 75
                    }
                }
            assertEquals(if (muted) listOf(75) else listOf(75, 163), restarts)
        }
        val healthy = InputWatchdog()
        val restarts =
            (1..600).filter { n ->
                healthy.shouldRestart(
                    ShortArray(640) { if (n in 76..115) 1200 else 0 },
                    640,
                    n * 40L,
                ) {
                    false
                }
            }
        assertEquals(listOf(75), restarts)
    }

    @Test
    fun noisyStartupThenDigitalSilenceIsNotHealthyInput() {
        val detector = InputWatchdog()
        val restarts =
            (1..1252).filter { n ->
                val data = ShortArray(640) { if (n <= 9) 12 else 0 }
                detector.shouldRestart(data, 640, n * 40L) { false }
            }
        assertEquals(listOf(84), restarts)
        assertEquals(50080L, detector.total / 16)
        assertEquals(49720L, detector.zeroSamples / 16)
    }

    @Test
    fun disputedAmountsCannotBecomeMeetingDecisions() {
        val clean = "预算只有一半了，你觉得应该保留什么功能？"
        val amount = "预算只有1万了，你觉得应该保留什么功能？"
        val local = "预算只有一一万个你觉得应该保留什么功"
        assertTrue(BudgetCheck.needsCheck(amount))
        assertFalse(BudgetCheck.requiresSecondPass(amount))
        assertTrue(BudgetCheck.requiresSecondPass("预算只剩三万了"))
        assertFalse(BudgetCheck.needsCheck(clean))
        assertFalse(BudgetCheck.needsCheck("已有一万次点击"))
        assertTrue(BudgetCheck.reconcile(amount, clean).contains(BudgetCheck.unknown))
        assertTrue(BudgetCheck.reconcile(amount, null).contains(BudgetCheck.unknown))
        assertTrue(
            BudgetCheck.reconcile(amount, amount.replace("1万", "一万")).contains(BudgetCheck.unknown)
        )
        assertEquals(amount, BudgetCheck.reconcile(amount, amount.replace("1万", "一万元")))
        assertFalse(BudgetCheck.needsCheck("预算支持1万次验票"))
        assertEquals("报价12万", BudgetCheck.reconcile("报价12万", "报价12万"))
        assertEquals("预算一万元", BudgetCheck.reconcile("预算一万元", null))
        assertEquals(clean, BudgetCheck.checked(local, clean))
        assertTrue(BudgetCheck.checked(local, null).contains(BudgetCheck.unknown))
        assertEquals("预算只有【金额待核实】了，你觉得应该保留什么功能？", BudgetCheck.checked(local, amount))
        assertTrue(BudgetCheck.checked(clean, amount).contains(BudgetCheck.unknown))
        assertEquals(amount, BudgetCheck.checked("预算只有一万", amount))
        assertEquals("经费两万元", BudgetCheck.checked("经费2万", "经费两万元"))
        assertEquals("已有1万次点击", BudgetCheck.checked("点击量增加", "已有1万次点击"))
        assertEquals("预算只有一半了", BudgetCheck.checked("预算只有一半了", null))
    }

    @Test
    fun slowDecoderNeverStopsAudioOrShiftsNextUtterance() {
        val total = mutableListOf<Int>()
        val pcm = question()
        val input = pcm + ShortArray(32 * recordingRate) + pcm
        val frames = InputFrames({ _, n -> total.add(n) })
        push(frames, input)
        assertEquals(input.size, total.sum())
        Capture(ctx, events).decodeFrames { frames.next { true } }
        assertTrue("Decoder backlog lost samples: $gaps", gaps.isEmpty())
        assertEquals(2, uploads.size)
        assertTrue(uploads.all { it.size >= 2 * recordingRate * 3 })
    }

    @Test
    fun decodeTwoBoundariesAndFinalPartialFrame() {
        val source = question()
        val cropped = source.copyOf(source.indexOfLast { kotlin.math.abs(it.toInt()) > 100 } + 1)
        // Both 30 s cuts cross speech. The session ends on the very last voiced sample.
        val start = segmentSamples - 2 * recordingRate
        val input = ShortArray(start + segmentSamples + cropped.size)
        cropped.copyInto(input, start)
        cropped.copyInto(input, start + segmentSamples)
        val dir = java.io.File(ctx.cacheDir, UUID.randomUUID().toString())
        val parts = mutableListOf<AudioPart>()
        var saved = 0L
        val writer = RecordingWriter(dir, { parts.add(it) }, { _, samples -> saved = samples })
        try {
            try {
                for (pos in input.indices step 640) {
                    val block = input.copyOfRange(pos, minOf(pos + 640, input.size))
                    assertTrue(writer.offer(block, block.size))
                }
            } finally {
                writer.finish()
            }
            assertEquals(input.size.toLong(), saved)
            assertEquals(3, parts.size)
            val bytes = java.io.ByteArrayOutputStream()
            val reader = AudioContinuityTest()
            for (part in parts) reader.decodedVoicedMs(part.file, bytes)
            val pcm =
                ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            // AAC adds codec delay and padding. Decode exactly what is playable.
            Capture(ctx, events).process { block ->
                val n = minOf(block.size, pcm.remaining())
                pcm.get(block, 0, n)
                n
            }
            assertEquals(2, uploads.size)
            for (clip in uploads) assertTrue(clip.size >= cropped.size * 2 - recordingRate / 2)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun silenceWithoutAReopenIsLocatedAfterRelaunchAndRemovedWithTheAudio() {
        val dbName = "qa-quiet-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, dbName)
        val id = db.start("", "zh")
        try {
            db.beginRecording(id)
            val health = ListeningHealth()
            val first = 4160L * 16
            val total = first + 5232L * 16
            health.read(first, 0, 4160)
            health.read(total, total - first, 9392)
            val markers = health.bookmarks(total)
            assertEquals(listOf(QuietSpan(first, total, true)), markers)
            val writer =
                RecordingWriter(
                    db.audioDir(id),
                    { db.segment(id, it) },
                    { status, saved -> db.finishRecording(id, status, health.bookmarks(saved)) },
                )
            val signal = ShortArray(total.toInt()) { if (it < first) 99.toShort() else 0.toShort() }
            assertTrue(writer.offer(signal, signal.size))
            writer.finish()
            db.finish(id)
            db.close()
            db = Library(ctx, dbName)
            fun audio() = db.readMeeting(id)!!.getJSONObject("recording")
            assertEquals("ready", audio().getString("status"))
            val gap = audio().getJSONArray("gaps").getJSONObject(0)
            assertEquals(first, gap.getLong("sample"))
            assertEquals(total, gap.getLong("end"))
            assertEquals("DIGITAL_SILENCE", gap.getString("reason"))
            db.recordingGap(id, first, InputRecovery.DIGITAL_SILENCE)
            assertEquals(1, audio().getJSONArray("gaps").length())
            db.deleteAudio(id)
            assertEquals(0, audio().getJSONArray("gaps").length())
        } finally {
            db.delete(id)
            db.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun interruptedInputKeepsPartialAacAndGapAfterRestart() {
        val dbName = "test-${UUID.randomUUID()}.db"
        var db = Library(ctx, dbName)
        val id = db.start("", "zh")
        try {
            db.beginRecording(id)
            val writer =
                RecordingWriter(
                    db.audioDir(id),
                    { db.segment(id, it) },
                    { state, _ -> db.recordingStatus(id, state) },
                )
            val pcm = question()
            writer.offer(pcm, pcm.size)
            db.recordingGap(id, pcm.size.toLong(), InputRecovery.DEAD_OBJECT)
            writer.offer(pcm, pcm.size)
            writer.finish(true)
            db.finish(id)
            db.close()
            db = Library(ctx, dbName)
            val recording = db.readMeeting(id)!!.getJSONObject("recording")
            assertEquals("interrupted", recording.getString("status"))
            assertEquals(pcm.size * 2, recording.getInt("samples"))
            assertEquals(pcm.size, recording.getJSONArray("gaps").getJSONObject(0).getInt("sample"))
            db.deleteAudio(id)
            assertEquals(
                0,
                db.readMeeting(id)!!.getJSONObject("recording").getJSONArray("gaps").length(),
            )
        } finally {
            db.delete(id)
            db.close()
            ctx.deleteDatabase(dbName)
        }
    }
}
