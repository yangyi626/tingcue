// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real AIAgents in both processes, separate synthetic DB and offline disposable emulator only. */
internal class NativeConcurrentTest : ReviewFixture() {
    @Test
    fun assistantStartsWhileStyleAndReviewAreBlockedAndEvidenceIsErased() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val tc = app.applicationContext as HermesApplication
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolatedRecording") == "true")
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && !tc.keys.configured())
        check(Settings.Global.getInt(tc.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        val idle = tc.styleWindow()
        val callbacks = CountDownLatch(2)
        val styleCallbacks = AtomicInteger()
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        val sends = AtomicInteger()
        val liveCalls = AtomicInteger()
        val warmed = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val client =
            OkHttpClient.Builder()
                .addInterceptor {
                    if (it.request().url.encodedPath == "/models") warmed.countDown()
                    else liveCalls.incrementAndGet()
                    throw java.io.IOException("offline")
                }
                .build()
        val meeting = Meeting(tc, Agent(tc.keys, client))
        val activity =
            ins.startActivitySync(
                Intent(tc, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val temp = tc.freshStyleTestRoot()
        val files = LearningFiles(app)
        val profile = db.learningOptions().profile
        var scope = ""
        try {
            options()
            val record = record()
            val result = contract(record)
            assertTrue(approve(record))
            scope = scopes().single()
            val index = HermesIndex(db, api)
            check(index.step { true })
            val projection =
                db.rows("SELECT locator FROM hermes_projection WHERE scope=?", scope) {
                        it.getText(0)
                    }
                    .single()
            val home = files.locate(profile, scope, projection)
            assertTrue(File(home, "state.db").isFile)
            tc.keys.save("offline-placeholder")
            ins.uiAutomation.grantRuntimePermission(
                tc.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            val worker = experiment { body ->
                check(!body.toString().contains("STYLE_ONLY_CANARY"))
                sends.incrementAndGet()
                callbacks.countDown()
                check(release.await(35, TimeUnit.SECONDS))
                answer(result)
            }
            val reflected = pool.submit<Boolean> { worker.step(idle) }
            val styled =
                pool.submit<Boolean> {
                    runCatching {
                            tc.runStyle(
                                "I prefer concise responses STYLE_ONLY_CANARY",
                                "en",
                                temp,
                                {
                                    styleCallbacks.incrementAndGet()
                                    callbacks.countDown()
                                    check(release.await(35, TimeUnit.SECONDS))
                                    false
                                },
                            ) {
                                "offline-test"
                            }
                        }
                        .isFailure
                }
            val blocked = callbacks.await(30, TimeUnit.SECONDS)
            assertTrue("style=${styleCallbacks.get()} review=${sends.get()}", blocked)
            assertEquals(1, styleCallbacks.get())
            assertEquals(1, sends.get())
            val start = SystemClock.elapsedRealtime()
            val clear = pool.submit { db.eraseUserProfile() }
            ins.runOnMainSync {
                tc.startingMeeting = true
                meeting.start(keepAudio = false) { ended.countDown() }
            }
            warmed.await(6, TimeUnit.SECONDS)
            var phase = ""
            ins.runOnMainSync { phase = meeting.phase }
            assertEquals("active", phase)
            val duration = SystemClock.elapsedRealtime() - start
            assertEquals(1L, release.count)
            clear.get(5, TimeUnit.SECONDS)
            assertTrue(db.rows("SELECT 1 FROM hermes_projection") { true }.isEmpty())
            assertTrue(db.rows("SELECT 1 FROM learning_job WHERE extractor=2") { true }.isEmpty())
            assertFalse(idle())
            release.countDown()
            assertTrue(styled.get(10, TimeUnit.SECONDS))
            assertTrue(reflected.get(10, TimeUnit.SECONDS))
            ins.runOnMainSync { meeting.stop() }
            assertTrue(ended.await(8, TimeUnit.SECONDS))
            var handled = 0
            while (index.step { true }) check(++handled < 5)
            restart()
            assertFalse(home.exists())
            assertTrue(temp.walkTopDown().none { it.name == "USER.md" || it.name == "state.db" })
            assertFalse(db.hermesStatePresent())
            assertEquals(1, sends.get())
            assertEquals(0, liveCalls.get())
            ins.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        "CONCURRENT activeMs=$duration blocked=2 reviewBefore=1 reviewAfter=0 liveModels=0 remaining=0",
                    )
                },
            )
        } finally {
            release.countDown()
            ins.runOnMainSync {
                meeting.stop()
                tc.startingMeeting = false
                activity.finish()
            }
            if (meeting.meetingId.isNotBlank()) {
                ended.await(8, TimeUnit.SECONDS)
                if (meeting.phase == "idle") tc.library.delete(meeting.meetingId)
            }
            tc.keys.erase()
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
            if (scope.isNotBlank()) files.erase(profile, scope)
            temp.deleteRecursively()
        }
    }
}
