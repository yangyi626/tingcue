// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run alone on a fresh, offline disposable emulator for each installed flavor. */
class HermesBuildGateTest {
    @Test
    fun listeningNeverStartsPythonOrGrantsStudy() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val flavor = InstrumentationRegistry.getArguments().getString("hermesBuild")
        assumeTrue(flavor in listOf("lite", "ordinary", "lab"))
        val tc = ins.targetContext.applicationContext as TingCue
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && !tc.keys.configured())
        check(Settings.Global.getInt(tc.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        assertEquals(flavor == "lab", tc.learningPort != null)
        assertEquals(flavor != "lite", tc.hasHermes)
        fun pythonRunning(): Boolean {
            if (!tc.hasHermes) return false
            return Class.forName("com.chaquo.python.Python").getMethod("isStarted").invoke(null)
                as Boolean
        }
        assertFalse(pythonRunning())
        val activity =
            ins.startActivitySync(
                Intent(tc, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val warmed = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val client =
            OkHttpClient.Builder()
                .addInterceptor {
                    if (it.request().url.encodedPath == "/models") warmed.countDown()
                    throw java.io.IOException("offline")
                }
                .build()
        val meeting = Meeting(tc, Agent(tc.keys, client))
        try {
            val settings = tc.library.learningOptions()
            assertFalse(settings.keep || settings.reflect || settings.use)
            val request =
                obj(
                    "schemaVersion" to 1,
                    "requestId" to UUID.randomUUID().toString(),
                    "expectedRevision" to 2,
                    "revision" to 2,
                )
            assertEquals(
                if (flavor == "lab") "NO_CONSENT" else "UNSUPPORTED",
                runCatching { tc.hermesCall("hermes.queue", request) }.exceptionOrNull()?.message,
            )
            tc.keys.save("offline-placeholder")
            ins.uiAutomation.grantRuntimePermission(
                tc.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            ins.runOnMainSync {
                tc.startingMeeting = true
                meeting.start(keepAudio = false) { stopped.countDown() }
            }
            warmed.await(6, TimeUnit.SECONDS)
            ins.runOnMainSync { assertEquals("active", meeting.phase) }
            assertFalse(pythonRunning())
            ins.runOnMainSync { meeting.stop() }
            assertTrue(stopped.await(10, TimeUnit.SECONDS))
            assertFalse(pythonRunning())
            assertFalse(tc.library.hermesStatePresent())
            ins.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        "GATE flavor=$flavor lab=${tc.learningPort != null} active=1 python=0 study=0",
                    )
                },
            )
        } finally {
            ins.runOnMainSync {
                meeting.stop()
                tc.startingMeeting = false
                activity.finish()
            }
            tc.keys.erase()
            if (meeting.meetingId.isNotBlank() && meeting.phase == "idle")
                tc.library.delete(meeting.meetingId)
        }
    }
}
