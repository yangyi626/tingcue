// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Invoke fill, verify and tomorrow on the same disposable install, without changing clocks. */
internal class NativeMidnightTest : ReviewFixture() {
    private fun report(message: String) =
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("stream", message) })

    // Read only diagnostics from the isolated service. Pass the broker through unchanged.
    private inner class Monitor : LearningPort {
        var result: JSONObject? = null

        override fun execute(
            profile: String,
            scope: String,
            operation: String,
            payload: JSONObject,
            current: () -> Boolean,
            exchange: (String) -> String,
        ): JSONObject =
            api.execute(profile, scope, operation, payload, current, exchange).also { result = it }
    }

    private fun run(
        turn: JSONObject,
        replies: List<JSONObject>,
        state: String,
        retry: Boolean = false,
    ) {
        check(approve(turn))
        val monitor = Monitor()
        var calls = 0
        val worker =
            HermesReviews(
                db,
                monitor,
                { true },
                { _, _, allowed ->
                    check(allowed())
                    replies[calls++]
                },
            )
        assertTrue(worker.step { true })
        val result = monitor.result
        report(
            "SDK pid=${result?.optInt("pid")} attempts=${result?.optInt("sdkAttempts")} relay=${result?.optInt("relayCalls")} calls=$calls state=${states().last()} wall=${System.currentTimeMillis()}"
        )
        assertEquals(replies.size, calls)
        assertEquals(state, states().last())
        if (calls == 0) assertNull(result)
        else {
            assertEquals(calls, result!!.getInt("relayCalls"))
            if (retry) {
                assertEquals(4, result.getInt("sdkAttempts"))
                assertEquals("budget", result.getString("stage"))
                assertEquals(
                    "BUDGET",
                    db.rows("SELECT reason FROM review_run ORDER BY rowid DESC LIMIT 1") {
                            it.getText(0)
                        }
                        .single(),
                )
                assertTrue(db.rows("SELECT 1 FROM skill_draft") { true }.isEmpty())
            } else assertEquals(calls, result.getInt("sdkAttempts"))
        }
    }

    private fun fill() {
        options()
        val pin = makeAnchor()
        val name = "tc-delivery-review"
        val goal = DeliveryCheck.ROLLBACK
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
        val one = record(pin = pin)
        run(one, listOf(answer(contract(one))), "observed")
        val two = record("谁来确认回滚预案？", pin = pin)
        run(two, listOf(write(0, "create"), answer(contract(two))), "observed")
        val id = db.rows("SELECT id FROM skill_draft") { it.getText(0) }.single()
        db.reviewSkill(operation(0).put("id", id).put("action", "approve"))
        val three = record("回滚计划准备好了吗？", pin = pin)
        run(
            three,
            listOf(
                tool("skill_view", obj("name" to name)),
                write(1, "edit"),
                answer("<REASONING_SCRATCHPAD>unfinished"),
            ),
            "budget",
            true,
        )
        repeat(2) { run(record(pin = makeAnchor()), listOf(answer("NONE")), "none") }
    }

    @Test
    fun realClock() {
        val phase = InstrumentationRegistry.getArguments().getString("midnight")
        assumeTrue(phase in listOf("fill", "verify", "tomorrow"))
        val ticket = app.getSharedPreferences("qa-natural", 0)
        val zone = ZoneId.systemDefault().id
        val pid = Process.myPid()
        val now = System.currentTimeMillis()
        val today = localDay(now)
        val day = ticket.getString("day", today)!!
        val file = ticket.getString("db", "$name-natural")!!
        check(file.matches(Regex("delivery-[a-f0-9-]{36}[.]db-natural")))
        check(ticket.getString("zone", zone) == zone)
        check(ticket.getInt("pid", 0) != pid)
        check(ticket.contains("db") == (phase != "fill"))
        check(
            ticket.getString("phase", null) ==
                when (phase) {
                    "verify" -> "fill"
                    "tomorrow" -> "verify"
                    else -> null
                }
        )
        report(
            "MIDNIGHT phase=$phase zone=$zone day=$today pid=$pid wall=$now elapsed=${SystemClock.elapsedRealtime()}"
        )
        val original = db
        db = Library(app, file)
        fun counts(d: String) =
            db.rows("SELECT tasks,requests FROM review_budget WHERE day=?", d) {
                    it.getLong(0) to it.getLong(1)
                }
                .single()
        try {
            if (phase == "fill") fill()
            assertEquals(5L to 8L, counts(day))
            if (phase == "tomorrow") {
                assertEquals(LocalDate.parse(day).plusDays(1).toString(), today)
                run(record(pin = makeAnchor()), listOf(answer("NONE")), "none")
                assertEquals(1L to 1L, counts(today))
            } else {
                assertEquals(day, today)
                if (phase == "verify") run(record(pin = makeAnchor()), emptyList(), "budget")
            }
            assertEquals(today, localDay(System.currentTimeMillis()))
            assertEquals(5L to 8L, counts(day))
            report("LEDGER old=${counts(day)} current=${counts(today)} phase=$phase")
        } finally {
            db.close()
            db = original
        }
        if (phase == "tomorrow") {
            check(app.deleteDatabase(file))
            check(ticket.edit().clear().commit())
        } else
            check(
                ticket
                    .edit()
                    .putString("day", day)
                    .putString("db", file)
                    .putString("zone", zone)
                    .putInt("pid", pid)
                    .putString("phase", phase)
                    .commit()
            )
    }
}
