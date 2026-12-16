// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real packaged Background Review. Only the final, metered Android HTTP hop is a fixture. */
internal open class ReviewFixture : StudyFixture() {
    val api
        get() = (app.applicationContext as HermesApplication).learningPort

    fun answer(value: String, tool: JSONObject? = null) =
        obj(
            "choices" to
                jsonList(
                    listOf(
                        obj(
                            "finish_reason" to if (tool == null) "stop" else "tool_calls",
                            "message" to
                                obj("role" to "assistant", "content" to value).apply {
                                    if (tool != null)
                                        put(
                                            "tool_calls",
                                            jsonList(
                                                listOf(
                                                    obj(
                                                        "id" to "test-call",
                                                        "type" to "function",
                                                        "function" to tool,
                                                    )
                                                )
                                            ),
                                        )
                                },
                        )
                    )
                ),
            "usage" to obj("prompt_tokens" to 100, "completion_tokens" to 20),
        )

    fun states() = db.rows("SELECT stage FROM review_run ORDER BY rowid") { it.getText(0) }

    fun experiment(handler: (JSONObject) -> JSONObject) =
        HermesReviews(
            db,
            api,
            { true },
            { data, _, allowed ->
                check(allowed())
                handler(data)
            },
        )

    fun contract(turn: JSONObject) =
        JSONObject(db.deliverySample(turn.getString("meeting"), turn.getLong("n"), 2)!!.contract())
            .toString()
}

internal class NativeReviewTest : ReviewFixture() {
    @Test
    fun forkSeesOnePairAndHasNoAccessToTheProfile() {
        options()
        db.editPreference("", "EXCLUDED_PRIVATE_CONTEXT")
        val turn = record()
        assertTrue(approve(turn))
        val reply = contract(turn)
        val calls = mutableListOf<JSONObject>()
        val worker = experiment { body ->
            calls += body
            answer(reply)
        }
        assertTrue(worker.step { true })
        assertEquals(listOf("observed"), states())
        assertFalse(worker.step { true })
        val body = calls.single()
        assertEquals("deepseek-flash", body.getString("model"))
        assertFalse(body.has("tools"))
        assertFalse(body.toString().contains("EXCLUDED_PRIVATE_CONTEXT"))
        assertFalse(body.toString().contains(db.learningOptions().profile))
        assertFalse(body.toString().contains(turn.getString("meeting")))
        assertTrue(body.toString().contains("谁负责回滚？"))
        assertEquals(
            100L,
            db.rows("SELECT input_tokens FROM review_budget") { it.getLong(0) }.single(),
        )
        assertTrue(db.rows("SELECT * FROM experience") { true }.isEmpty())
        val dir =
            LearningFiles(app)
                .locate(
                    db.learningOptions().profile,
                    scopes().single(),
                    java.util.UUID.randomUUID().toString(),
                )
                .parentFile!!
        assertFalse(java.io.File(dir, ".review").exists())
    }

    @Test
    fun unsupportedEvidenceBadReferencesAndToolUseAreNeverApplied() {
        options()
        for ((i, value) in listOf("NONE", "{}", "malicious").withIndex()) {
            val turn = record(pin = makeAnchor())
            assertTrue(approve(turn))
            val worker = experiment {
                if (value == "malicious")
                    answer("", obj("name" to "read_file", "arguments" to "{}"))
                else answer(value)
            }
            assertTrue(worker.step { true })
            assertEquals(if (i == 0) "none" else "rejected", states().last())
        }
        assertTrue(db.rows("SELECT * FROM skill_draft") { true }.isEmpty())
        assertTrue(db.rows("SELECT * FROM experience") { true }.isEmpty())
        assertEquals(3L, db.rows("SELECT requests FROM review_budget") { it.getLong(0) }.single())
    }

    @Test
    fun revokingDuringPaidSendDoesNotCommitOrRepeat() {
        options()
        val row = record()
        val reply = contract(row)
        assertTrue(approve(row))
        var requests = 0
        val worker = experiment {
            requests++
            options(false, false, false)
            answer(reply)
        }
        assertTrue(worker.step { true })
        assertTrue(states().isEmpty())
        restart()
        options()
        assertFalse(
            experiment {
                    requests++
                    answer(reply)
                }
                .step { true }
        )
        assertEquals(1, requests)
        assertTrue(db.rows("SELECT * FROM experience") { true }.isEmpty())
    }

    @Test
    fun startingARealListeningWindowInvalidatesAnInFlightWorker() {
        val application = app.applicationContext as HermesApplication
        options()
        val turn = record()
        assertTrue(approve(turn))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val response = contract(turn)
        val window = application.styleWindow()
        val worker = experiment {
            entered.countDown()
            release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            answer(response)
        }
        val ins = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        try {
            val done = pool.submit<Boolean> { worker.step(window) }
            assertTrue(entered.await(20, java.util.concurrent.TimeUnit.SECONDS))
            ins.runOnMainSync {
                application.startingMeeting = true
                application.startingMeeting = false
            }
            assertFalse(window())
            assertTrue(done.get(4, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("unknown"), states())
            release.countDown()
            assertTrue(db.rows("SELECT * FROM skill_draft") { true }.isEmpty())
            assertFalse(worker.step { true })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
