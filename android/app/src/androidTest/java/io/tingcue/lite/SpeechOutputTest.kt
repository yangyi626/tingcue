package io.tingcue.lite

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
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
        val asr = Capture.recognizer(ctx)
        try {
            for ((line, expected) in
                listOf(
                    "我们先讨论项目预算。" to listOf("项目", "预算", "讨论"),
                    "Please check the ticket before Monday." to
                        listOf("check", "ticket", "before", "monday"),
                )) {
                val tts = openSpeech(ctx, if (line.startsWith("Please")) "en" else "zh")
                val wave =
                    try {
                        tts.generate(line, 0, 1.0f)
                    } finally {
                        tts.release()
                    }
                assertTrue(wave.samples.any { kotlin.math.abs(it) > 0.01f })
                val stream = asr.createStream()
                try {
                    stream.acceptWaveform(FloatArray(wave.sampleRate / 4), wave.sampleRate)
                    val block = wave.sampleRate / 20
                    for (offset in wave.samples.indices step block) {
                        stream.acceptWaveform(
                            wave.samples.copyOfRange(
                                offset,
                                minOf(offset + block, wave.samples.size),
                            ),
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
                }
            }
        } finally {
            asr.release()
        }
    }

    @Test
    fun devicePlaybackAdvancesAndCancellationSuppressesObsoleteSpeech() {
        // Only the test instance may route to the emulator's virtual speaker.
        val speech = BundledSpeech(ctx, attrs) { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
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
