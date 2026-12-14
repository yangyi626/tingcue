package io.tingcue.lite

import android.media.AudioAttributes
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class DeepSeekVoiceTest {
    @Test
    fun pcmHandlesOddPacketSizesAndRejectsTruncatedSample() {
        val stream =
            object : ByteArrayInputStream(byteArrayOf(0, -128, 0, 0, -1, 127)) {
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, minOf(len, 3))
            }
        val samples = pcmChunks(stream).flatMap { it.asSequence() }.toList()
        assertEquals(listOf(-1f, 0f, 32767f / 32768f), samples)
        assertTrue(
            runCatching { pcmChunks(ByteArrayInputStream(byteArrayOf(1))).toList() }.isFailure
        )
    }

    @Test
    fun emptyOrFailedAsrNeverReportsLocalFallback() {
        val log = TurnDiagnostics(true, false)
        for (i in 1..2) {
            val trace = log.capture(i, 16000, 0, false, 420)
            trace.transcribing()
            assertEquals("TRANSCRIBING", log.latest())
            if (i == 1) trace.transcriptionFailed()
            trace.screened(TurnAction.DROP, 0, false, true, 1000)
            assertEquals(if (i == 1) "ASR_FAILED" else "NO_TEXT", log.latest())
            assertEquals("CLOUD", trace.json().getString("asr"))
        }
    }

    @Test
    fun realChineseAndEnglishWhenKeyProvided() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(ctx.cacheDir, "qa-voice-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-voice")
        val agent = Agent(keys)
        val voice =
            DeepSeekSpeech(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                agent,
            )
        try {
            keys.save(file.readText().trim())
            file.delete()
            for ((lang, text) in listOf("zh" to "语音播报已就绪。", "en" to "Audio playback is ready.")) {
                val done = CountDownLatch(1)
                var started = 0
                var issue: String? = null
                voice.speak(text, { started++ }) {
                    issue = it
                    done.countDown()
                }
                assertTrue(lang, done.await(30, TimeUnit.SECONDS))
                assertNull(lang, issue)
                assertEquals(lang, 1, started)
            }
        } finally {
            voice.stop()
            keys.save("")
            file.delete()
        }
    }
}
