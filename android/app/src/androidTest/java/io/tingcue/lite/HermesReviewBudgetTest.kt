// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Deterministic scheduler faults, separate from the native process/HTTP fixture tests. */
internal class HermesReviewBudgetTest : StudyFixture() {
    var now = 1750032000000L
    var tick = 0L
    var online = true
    var idle = true
    var sent = 0
    var sendsPerPass = 1
    var before: () -> Unit = {}
    var onSend: () -> Unit = {}
    var fail = false
    var receipt = obj("ok" to true)

    fun pass(connection: () -> Boolean = { online }): Boolean {
        val fake =
            object : LearningPort {
                override fun execute(
                    profile: String,
                    scope: String,
                    operation: String,
                    payload: JSONObject,
                    current: () -> Boolean,
                    exchange: (String) -> String,
                ): JSONObject {
                    before()
                    repeat(sendsPerPass) {
                        val result =
                            exchange(obj("model" to "deepseek-flash", "stream" to false).toString())
                        if (result.isEmpty()) return obj("stage" to "unknown")
                    }
                    return obj("stage" to "complete", "value" to "NONE")
                }
            }
        return HermesReviews(
                db,
                fake,
                connection,
                { _, _, check ->
                    require(check())
                    sent++
                    onSend()
                    if (fail) error("connection lost")
                    receipt
                },
                { now },
                { tick },
            )
            .step { idle }
    }

    private fun stage() =
        db.rows("SELECT stage FROM review_run ORDER BY rowid DESC LIMIT 1") { it.getText(0) }
            .single()

    private fun queue() {
        assertTrue(approve(record(pin = makeAnchor())))
    }

    @Test
    fun noPermissionNoAutomaticNetworkAndNoReplayAfterTransmission() {
        options()
        queue()
        idle = false
        assertFalse(pass())
        idle = true
        online = false
        assertTrue(pass())
        assertEquals(now + 15000, db.reviewWake())
        restart()
        assertFalse(pass())
        now += 15000
        assertTrue(pass())
        assertEquals(now + 60000, db.reviewWake())
        now += 60000
        assertTrue(pass())
        assertEquals("offline", stage())
        online = true
        assertFalse(pass())
        assertEquals(0, sent)
        queue()
        fail = true
        assertTrue(pass())
        assertEquals("unknown", stage())
        restart()
        assertFalse(pass())
        assertEquals(1, sent)
    }

    @Test
    fun cancellationAndLateGenerationLosePermission() {
        options()
        queue()
        before = { idle = false }
        assertTrue(pass())
        assertEquals("cancelled", stage())
        assertEquals(0, sent)
        idle = true
        before = {}
        queue()
        onSend = { idle = false }
        sendsPerPass = 3
        assertTrue(pass())
        assertEquals(1, sent)
        assertEquals("unknown", stage())
        idle = true
        queue()
        onSend = { tick += 45001L }
        assertTrue(pass())
        assertEquals(2, sent)
        assertEquals("unknown", stage())
    }

    @Test
    fun enforceBothDailyCapsAcrossRestartAndLocalMidnight() {
        options()
        sendsPerPass = 3
        repeat(5) {
            queue()
            assertTrue(pass())
            assertEquals("none", stage())
            restart()
        }
        assertEquals(15, sent)
        queue()
        assertTrue(pass())
        assertEquals(15, sent)
        assertEquals("budget", stage())
        now += 86400000L
        sendsPerPass = 1
        repeat(6) {
            queue()
            assertTrue(pass())
        }
        assertEquals(20, sent)
        assertEquals("budget", stage())
        assertEquals(
            listOf(5L, 5L),
            db.rows("SELECT tasks FROM review_budget ORDER BY day") { it.getLong(0) },
        )
        assertEquals(
            listOf(15L, 5L),
            db.rows("SELECT requests FROM review_budget ORDER BY day") { it.getLong(0) },
        )
    }

    @Test
    fun onlyReportedUsageCountsAndUnknownChargesOutliveEvidenceDeletion() {
        options()
        val counts = {
            db.rows(
                    "SELECT tasks,requests,acknowledged,metered,input_tokens,output_tokens FROM review_budget"
                ) { row ->
                    List(6) { row.getLong(it) }
                }
                .single()
        }
        queue()
        receipt = obj("usage" to obj("prompt_tokens" to 120, "completion_tokens" to 30))
        assertTrue(pass())
        assertEquals(listOf(1L, 1L, 1L, 1L, 120L, 30L), counts())
        for (invalid in
            listOf(
                obj("prompt_tokens" to 22),
                obj("prompt_tokens" to -4, "completion_tokens" to 2),
                obj("prompt_tokens" to 0.4, "completion_tokens" to 10),
            )) {
            queue()
            receipt = obj("usage" to invalid)
            assertTrue(pass())
        }
        assertEquals(listOf(4L, 4L, 4L, 1L, 120L, 30L), counts())
        queue()
        fail = true
        assertTrue(pass())
        assertEquals("unknown", stage())
        db.eraseUserProfile()
        restart()
        assertTrue(jobs().isEmpty())
        assertFalse(pass())
        assertEquals(listOf(5L, 5L, 4L, 1L, 120L, 30L), counts())
        assertEquals(5, sent)
    }

    @Test
    fun fourthRequestAndPreSendTimeoutAreBlocked() {
        options()
        queue()
        sendsPerPass = 4
        assertTrue(pass())
        assertEquals(3, sent)
        assertEquals("budget", stage())
        queue()
        before = { tick += 45000 }
        assertTrue(pass())
        assertEquals(3, sent)
        assertEquals("cancelled", stage())
    }

    @Test
    fun checkingConnectivityCannotReopenAJobTakenByAnotherWorker() {
        options()
        queue()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val selected = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        try {
            val delayed =
                executor.submit<Boolean> {
                    pass {
                        selected.countDown()
                        check(resume.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        true
                    }
                }
            assertTrue(selected.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(pass())
            resume.countDown()
            delayed.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(1, sent)
            assertEquals("none", stage())
            assertEquals(
                1L,
                db.rows("SELECT requests FROM review_budget") { it.getLong(0) }.single(),
            )
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun reopeningInterruptedRunAtDifferentBoundaries() {
        options()
        queue()
        db.setReviewStage(jobs().single(), "authorized")
        restart()
        assertEquals("queued", stage())
        assertTrue(pass())
        assertEquals(1, sent)
        queue()
        db.setReviewStage(jobs().last(), "sending")
        restart()
        assertEquals("unknown", stage())
        assertFalse(pass())
        assertEquals(1, sent)
    }
}
