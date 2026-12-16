// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * A native review must yield to the exact same Capture/RecordingWriter/decoder soak as Lite. The
 * provider response and transcription labels are synthetic. No provider credentials.
 */
internal class NativeContinuityTest : ReviewFixture() {
    @Test
    fun preemptThenCapture() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val tc = app.applicationContext as HermesApplication
        assumeTrue(InstrumentationRegistry.getArguments().getString("continuity") != null)
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && !tc.keys.configured())
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        val pool = Executors.newFixedThreadPool(2)
        val started = CountDownLatch(1)
        val audioReady = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val window = tc.styleWindow()
        options()
        val turn = record()
        check(approve(turn))
        val response = contract(turn)
        val worker = experiment {
            calls.incrementAndGet()
            started.countDown()
            check(release.await(25, TimeUnit.SECONDS))
            answer(response)
        }
        val profile = db.learningOptions().profile
        val realm = scopes().single()
        val files = LearningFiles(app)
        try {
            val job = pool.submit<Boolean> { worker.step(window) }
            assertTrue(started.await(25, TimeUnit.SECONDS))
            val before = calls.get()
            assertEquals(1, before)
            val begin = SystemClock.elapsedRealtime()
            ins.runOnMainSync { tc.startingMeeting = true }
            assertFalse(window())
            val checks =
                pool.submit {
                    try {
                        assertTrue(job.get(4, TimeUnit.SECONDS))
                        val stopped = SystemClock.elapsedRealtime() - begin
                        assertTrue(audioReady.await(10, TimeUnit.SECONDS))
                        assertEquals(1L, release.count)
                        assertEquals(listOf("unknown"), states())
                        ins.sendStatus(
                            2,
                            Bundle().apply {
                                putString(
                                    "stream",
                                    "REVIEW_PREEMPTED stopMs=$stopped micReadyMs=${SystemClock.elapsedRealtime()-begin} before=$before inMeeting=${calls.get() - before}",
                                )
                            },
                        )
                    } finally {
                        release.countDown()
                    }
                }
            AudioContinuityTest().captureAndVerify { audioReady.countDown() }
            checks.get(5, TimeUnit.SECONDS)
            assertEquals(1, calls.get())
            assertFalse(window())
            restart()
            assertEquals(listOf("unknown"), states())
            assertFalse(experiment { error("resend") }.step { true })
            assertTrue(db.rows("SELECT 1 FROM skill_draft") { true }.isEmpty())
            assertTrue(db.rows("SELECT 1 FROM experience") { true }.isEmpty())
        } finally {
            release.countDown()
            ins.runOnMainSync { tc.startingMeeting = false }
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
            files.erase(profile, realm)
        }
    }
}
