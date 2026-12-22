// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Native review, local fixed replies, injected billing date only. No device clock changes. */
internal class NativeDayBudgetTest : ReviewFixture() {
    private fun report(line: String) =
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("stream", line) })

    // The production skill grammar ends after read/edit/answer. Challenge the Android broker
    // with a fourth callback after those three real native requests, before returning the result.
    private inner class FourthCallback : LearningPort {
        var blocked = false

        override fun execute(
            profile: String,
            scope: String,
            operation: String,
            payload: JSONObject,
            current: () -> Boolean,
            exchange: (String) -> String,
        ): JSONObject {
            val requests = mutableListOf<String>()
            val result =
                api.execute(profile, scope, operation, payload, current) {
                    requests.add(it)
                    exchange(it)
                }
            check(requests.size == 3 && current())
            blocked = exchange(requests.last()).isEmpty()
            return result
        }
    }

    @Test
    fun nativeEditsReachBothCapsThenRestartAcrossInjectedMidnight() {
        options()
        val zone = ZoneId.systemDefault()
        val day = LocalDate.now(zone)
        fun midnight(offset: Long) =
            day.plusDays(offset).atStartOfDay(zone).toInstant().toEpochMilli()
        var billingTime = midnight(-3)
        val goal = DeliveryCheck.ROLLBACK
        val name = "tc-delivery-review"
        fun tool(name: String, args: JSONObject) =
            answer("", obj("name" to name, "arguments" to args.toString()))
        fun write(index: Int, action: String) =
            tool(
                "skill_manage",
                obj(
                    "name" to name,
                    "action" to action,
                    "content" to goal.skillText("zh", goal.phrasings("zh")[index]),
                ),
            )
        val read = tool("skill_view", obj("name" to name))
        val challenge = FourthCallback()
        fun runReview(
            turn: JSONObject,
            replies: List<JSONObject>,
            expected: String,
            port: LearningPort = api,
        ) {
            assertTrue(approve(turn))
            val responses = replies + answer(contract(turn))
            var calls = 0
            val worker =
                HermesReviews(
                    db,
                    port,
                    { true },
                    { _, _, allowed ->
                        check(allowed())
                        responses[calls++]
                    },
                    wall = { billingTime },
                )
            assertTrue(worker.step { true })
            assertEquals(expected, states().last())
            assertEquals(if (expected == "budget" && port === api) 0 else responses.size, calls)
            report("NATIVE_DAY injected=${localDay(billingTime)} calls=$calls state=$expected")
        }
        val pins = List(5) { makeAnchor() }
        for ((i, pin) in pins.withIndex()) {
            billingTime = midnight(-3L + i / 2)
            runReview(record(pin = pin), emptyList(), "observed")
            runReview(record("谁来确认回滚预案？", pin = pin), listOf(write(0, "create")), "observed")
            val id = db.rows("SELECT id FROM skill_draft") { it.getText(0) }.single()
            db.reviewSkill(operation(0).put("id", id).put("action", "approve"))
        }
        billingTime = midnight(1) - 1
        val today = localDay(billingTime)
        fun counts(key: String) =
            db.rows("SELECT tasks,requests FROM review_budget WHERE day=?", key) {
                    it.getLong(0) to it.getLong(1)
                }
                .single()
        for ((i, pin) in pins.withIndex()) {
            restart()
            runReview(
                record("回滚计划准备好了吗？", pin = pin),
                listOf(read, write(1, "edit")),
                if (i == 0) "budget" else "observed",
                if (i == 0) challenge else api,
            )
            assertEquals(i + 1L to 3L * (i + 1), counts(today))
            if (i == 0) {
                assertTrue(challenge.blocked)
                assertTrue(db.rows("SELECT id FROM skill_draft") { true }.isEmpty())
            }
        }
        restart()
        runReview(record(pin = makeAnchor()), emptyList(), "budget")
        assertEquals(5L to 15L, counts(today))
        billingTime++
        restart()
        runReview(record(pin = makeAnchor()), emptyList(), "observed")
        restart()
        assertEquals(5L to 15L, counts(today))
        assertEquals(1L to 1L, counts(localDay(billingTime)))
        report(
            "DAY_BOUNDARY injectedClock=1 nativeRequests=15 brokerFourthDenied=1 sixthDenied=1 old=5/15 next=1/1"
        )
    }
}
