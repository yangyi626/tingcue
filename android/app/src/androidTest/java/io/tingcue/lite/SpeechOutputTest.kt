package io.tingcue.lite

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpeechOutputTest {
    @Test
    fun installedEnglishVoiceGeneratesAudio() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val initialized = CountDownLatch(1)
        var available = false
        val engine =
            TextToSpeech(ctx) {
                available = it == TextToSpeech.SUCCESS
                initialized.countDown()
            }
        val wave = File.createTempFile("voice-", ".wav", ctx.cacheDir)
        try {
            assumeTrue(
                "System speech engine available",
                initialized.await(15, TimeUnit.SECONDS) && available,
            )
            assumeTrue("English voice installed", engine.setLanguage(Locale.US) >= 0)
            val complete = CountDownLatch(1)
            var success = false
            engine.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(id: String) {}

                    override fun onDone(id: String) {
                        success = true
                        complete.countDown()
                    }

                    @Deprecated("System speech callback")
                    override fun onError(id: String) {
                        complete.countDown()
                    }
                }
            )
            assertEquals(
                TextToSpeech.SUCCESS,
                engine.synthesizeToFile(
                    "Keep the offline ticket scanner.",
                    Bundle(),
                    wave,
                    "sample",
                ),
            )
            assertTrue(complete.await(20, TimeUnit.SECONDS) && success)
            val data = wave.readBytes()
            assertTrue(data.size > 4096 && data.copyOfRange(44, data.size).any { it != 0.toByte() })
        } finally {
            wave.delete()
            engine.shutdown()
        }
    }
}
