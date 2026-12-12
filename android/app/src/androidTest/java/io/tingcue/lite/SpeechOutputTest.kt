package io.tingcue.lite

import android.media.AudioAttributes
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpeechOutputTest {
    private val ctx
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val attrs =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    @Test
    fun localModelSpeaksMandarinAndEnglish() {
        for ((line, expected) in
            listOf(
                "我们先讨论项目预算。" to listOf("项目", "预算", "讨论"),
                "Please check the ticket before Monday." to
                    listOf("check", "ticket", "before", "monday"),
            )) {
            val language = if (line.startsWith("Please")) "en" else "zh"
            val tts = openSpeech(ctx, language)
            val wave =
                try {
                    tts.generate(line, 0, 1.0f)
                } finally {
                    tts.release()
                }
            assertTrue(wave.samples.any { kotlin.math.abs(it) > 0.01f })
            val asr = Capture.recognizer(ctx, language)
            val stream = asr.createStream()
            try {
                stream.acceptWaveform(FloatArray(wave.sampleRate / 4), wave.sampleRate)
                val block = wave.sampleRate / 20
                for (offset in wave.samples.indices step block) {
                    stream.acceptWaveform(
                        wave.samples.copyOfRange(offset, minOf(offset + block, wave.samples.size)),
                        wave.sampleRate,
                    )
                    while (asr.isReady(stream)) asr.decode(stream)
                }
                stream.acceptWaveform(FloatArray(wave.sampleRate), wave.sampleRate)
                stream.inputFinished()
                while (asr.isReady(stream)) asr.decode(stream)
                val transcript = asr.getResult(stream).text.lowercase()
                assertTrue(
                    "Expected $expected in $transcript",
                    expected.count { it in transcript } >= 2,
                )
            } finally {
                stream.release()
                asr.release()
            }
        }
    }

    @Test
    fun verdictReuseRequiresUnchangedWording() {
        assertTrue(sameWording("计划有变化吗", "计划，有变化吗？"))
        assertFalse(sameWording("保留", "不保留"))
        assertFalse(sameWording("减少1.5万", "减少15万"))
        assertFalse(sameWording("now here", "nowhere"))
        assertFalse(sameWording("下降5%", "下降5"))
    }

    @Test
    fun openingPreservesNumbersAndDoesNotSplitIncompleteWords() {
        assertNull(openingClause("先保留两项"))
        assertEquals("先保留", openingClause("先保留门店支付功能，二期再扩展。"))
        assertEquals("优先支付，", openingClause("优先支付，其他延期。"))
        assertEquals("Set aside 1,500,", openingClause("Set aside 1,500, then review."))
        assertNull(openingClause("Reserve 1,500"))
    }

    @Test
    fun preparedOpeningIsReusedOnlyWhenItMatchesAndPlaybackFinishes() {
        val speech = BundledSpeech(ctx, attrs)
        try {
            val prepared = speech.prepare("先保留门店支付，", "zh")
            val ready = prepared.audio.get(20, TimeUnit.SECONDS).readyAt
            fun play(text: String): Long {
                val done = CountDownLatch(1)
                var result: String? = "no result"
                var preparedAt = 0L
                var starts = 0
                speech.speak(text, "zh", { starts++ }, prepared, { _, at -> preparedAt = at }) {
                    result = it
                    done.countDown()
                }
                assertTrue(done.await(25, TimeUnit.SECONDS))
                assertNull(result)
                assertEquals(1, starts)
                return preparedAt
            }
            assertEquals(ready, play("先保留门店支付，暂缓扩张。"))
            assertTrue(play("暂缓扩张。") > ready)
        } finally {
            speech.release()
        }
    }

    @Test
    fun devicePlaybackAdvancesAndCancellationSuppressesObsoleteSpeech() {
        val speech = BundledSpeech(ctx, attrs)
        try {
            val started = CountDownLatch(1)
            val done = CountDownLatch(1)
            var error: String? = "no result"
            speech.speak("语音测试。", "zh", { started.countDown() }) {
                error = it
                done.countDown()
            }
            assertTrue(done.await(35, TimeUnit.SECONDS))
            assertNull(error)
            assertEquals(0L, started.count)
            val obsolete = CountDownLatch(1)
            speech.speak("This sample was cancelled.", "en", { obsolete.countDown() }) {
                obsolete.countDown()
            }
            speech.stop()
            assertFalse(obsolete.await(1, TimeUnit.SECONDS))
        } finally {
            speech.release()
        }
    }
}
