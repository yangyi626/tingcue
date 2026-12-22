// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real worker and local wall clock. Only the model response is synthetic. */
internal class NativeReviewLimitsTest : ReviewFixture() {
    private fun report(message: String) =
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("stream", message) })

    @Test
    fun dailyTaskBoundaryWithConcurrentClaimAndRestart() {
        options()
        val sent = AtomicInteger()
        val gate = CountDownLatch(1)
        val start = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        fun queue() = check(approve(record(pin = makeAnchor())))
        try {
            queue()
            val first =
                pool.submit<Boolean> {
                    experiment {
                            sent.incrementAndGet()
                            start.countDown()
                            check(gate.await(10, TimeUnit.SECONDS))
                            answer("NONE")
                        }
                        .step { true }
                }
            check(start.await(25, TimeUnit.SECONDS))
            assertFalse(experiment { error("duplicate claim") }.step { true })
            gate.countDown()
            assertTrue(first.get(10, TimeUnit.SECONDS))
            repeat(5) {
                restart()
                queue()
                assertTrue(
                    experiment {
                            sent.incrementAndGet()
                            answer("NONE")
                        }
                        .step { true }
                )
            }
            assertEquals(listOf("none", "none", "none", "none", "none", "budget"), states())
            assertEquals(5, sent.get())
            assertEquals(
                listOf(5L to 5L),
                db.rows("SELECT tasks,requests FROM review_budget") {
                    it.getLong(0) to it.getLong(1)
                },
            )
            report("NATIVE_LIMIT tasks=5 requests=5 sixth=budget duplicate=0")
        } finally {
            gate.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun realOfflineIntervalsThenLostResponse() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realRetry") == "1")
        options()
        assertTrue(approve(record()))
        val start = SystemClock.elapsedRealtime()
        var sent = 0
        fun step(online: Boolean) =
            HermesReviews(
                    db,
                    api,
                    { online },
                    { _, _, _ ->
                        sent++
                        throw java.io.IOException("lost after send")
                    },
                )
                .step { true }
        for (delay in listOf(15000L, 60000L)) {
            val before = System.currentTimeMillis()
            assertTrue(step(false))
            val wake = checkNotNull(db.reviewWake())
            assertTrue(wake >= before + delay)
            restart()
            assertFalse(step(true))
            SystemClock.sleep((wake - System.currentTimeMillis()).coerceAtLeast(0) + 10)
        }
        assertEquals(0, sent)
        assertTrue(step(true))
        restart()
        assertEquals(listOf("unknown"), states())
        assertFalse(step(true))
        assertEquals(1, sent)
        report(
            "NATIVE_RETRY elapsedMs=${SystemClock.elapsedRealtime()-start} offline=2 sent=1 unknown=1 replay=0"
        )
    }
}
