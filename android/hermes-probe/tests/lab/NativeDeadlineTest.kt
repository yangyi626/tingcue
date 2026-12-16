// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

internal class NativeDeadlineTest : ReviewFixture() {
    /** Real wall time and original Hermes fork. The isolated model transport never replies. */
    @Test
    fun busyNativeReviewDoesNotPublishAfterTheDeadline() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realDeadline") == "1")
        val ins = InstrumentationRegistry.getInstrumentation()
        val profile = options().profile
        val pair = record()
        check(approve(pair))
        val scope = scopes().single()
        val calls = AtomicInteger()
        val done = CountDownLatch(1)
        val files = LearningFiles(app)
        val folder = files.locate(profile, scope, UUID.randomUUID().toString()).parentFile!!
        val start = SystemClock.elapsedRealtime()
        val worker =
            HermesReviews(
                db,
                api,
                { true },
                { _, token, allowed ->
                    try {
                        check(allowed())
                        calls.incrementAndGet()
                        while (
                            !token.cancelled && SystemClock.elapsedRealtime() - start < 55_000L
                        ) SystemClock.sleep(10)
                        error("interrupted")
                    } finally {
                        done.countDown()
                    }
                },
            )
        try {
            assertTrue(worker.step { true })
            val spent = SystemClock.elapsedRealtime() - start
            assertTrue("duration: $spent ms", spent in 1..REVIEW_LIMIT_MS)
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            assertEquals(listOf("unknown"), states())
            assertEquals(
                "TIMEOUT",
                db.rows("SELECT reason FROM review_run") { it.getText(0) }.single(),
            )
            assertFalse(File(folder, ".review").exists())
            assertTrue(db.rows("SELECT 1 FROM experience") { true }.isEmpty())
            assertTrue(db.rows("SELECT 1 FROM skill_draft") { true }.isEmpty())
            restart()
            assertFalse(experiment { error("resend") }.step { true })
            ins.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        "NATIVE_TIMEOUT durationMs=$spent calls=${calls.get()} published=0 replay=0",
                    )
                },
            )
        } finally {
            worker.cancel()
            files.erase(profile, scope)
        }
    }
}
