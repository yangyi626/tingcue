// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in only on an isolated AVD with host audio disabled and no configured provider. */
class LocalCaptureTest {
    @Test
    fun recordOnlyNeverStartsACloudCallOrReviewsWithoutConsent() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as TingCue
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolatedRecording") == "true")
        assumeTrue(Build.HARDWARE in listOf("ranchu", "goldfish"))
        check(!app.keys.configured() && !app.reviews.state().getBoolean("auto"))
        val calls = AtomicInteger()
        val fake =
            OkHttpClient.Builder()
                .addInterceptor {
                    calls.incrementAndGet()
                    throw java.io.IOException("offline")
                }
                .build()
        val credentials = Credentials(app, UUID.randomUUID().toString())
        val meeting = Meeting(app, Agent(credentials, fake))
        val activity =
            ins.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val closed = CountDownLatch(1)
        try {
            credentials.save("offline-placeholder")
            ins.uiAutomation.grantRuntimePermission(
                app.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            ins.runOnMainSync { meeting.start(localOnly = true) { closed.countDown() } }
            val deadline = SystemClock.elapsedRealtime() + 8000
            while (
                meeting.recordingSamples < recordingRate &&
                    SystemClock.elapsedRealtime() < deadline &&
                    meeting.phase != "idle"
            ) Thread.sleep(20)
            assertTrue(
                "phase=" + meeting.phase + " samples=" + meeting.recordingSamples,
                meeting.recordingSamples >= recordingRate,
            )
            ins.runOnMainSync {
                assertTrue(meeting.recordOnly)
                assertEquals("", meeting.cue)
                assertNull(meeting.diagnosticsReport())
                meeting.stop()
            }
            assertTrue(closed.await(8, TimeUnit.SECONDS))
            ins.waitForIdleSync()
            val id = meeting.meetingId
            assertEquals(
                meeting.recordingSamples,
                app.library.parts(id).sumOf { it.count.toLong() },
            )
            assertEquals(0, calls.get())
            assertTrue(app.library.pending().none { it.id == id })
            assertTrue(
                app.library
                    .rows("SELECT 1 FROM recording_jobs WHERE meeting=?", id) { true }
                    .isEmpty()
            )
            assertThrows(IllegalStateException::class.java) {
                app.reviews.start(id, "", obj(), false)
            }
            assertThrows(IllegalStateException::class.java) {
                app.reviews.configure(obj("auto" to true))
            }
            assertEquals(0, calls.get())
        } finally {
            ins.runOnMainSync {
                meeting.stop()
                activity.finish()
            }
            closed.await(8, TimeUnit.SECONDS)
            if (meeting.phase == "idle" && meeting.meetingId.isNotBlank())
                app.library.delete(meeting.meetingId)
            credentials.erase()
        }
    }
}
