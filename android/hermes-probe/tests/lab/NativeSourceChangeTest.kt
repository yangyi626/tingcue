// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

internal class NativeSourceChangeTest : ApprovalFixture() {
    @Test
    fun correctionWithdrawalMoveAndDeletionCannotReviveOldSearchOrMethod() {
        val profile = options(use = true).profile
        val api = (app.applicationContext as HermesApplication).learningPort
        val files = LearningFiles(app)
        val saved = mutableSetOf<String>()
        fun drain() {
            val index = HermesIndex(db, api)
            var steps = 0
            while (index.step { true }) check(++steps < 10)
            assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isEmpty())
        }
        fun search(id: String, word: String) = HermesIndex(db, api).search(id, word) { true }
        try {
            val control = record(signal = "Cedar 周五上线。", pin = makeAnchor())
            check(approve(control, false))
            val controlJob = jobs().single()
            saved += scopes()
            drain()
            for ((index, change) in listOf("correct", "withdraw", "move", "delete").withIndex()) {
                val pin = makeAnchor()
                val word = "Orchid" + index
                val original = record(signal = "$word 周五上线。", pin = pin)
                val job = observe(original)
                observe(record("谁来确认回滚预案？", pin = pin), 0)
                val method = confirm(draft())
                saved += method.realm
                drain()
                fun live() =
                    db.liveSkills(MeetingScope("QA", pin, "QA"), "discussion", "zh", "") { true }
                val before = live()!!
                val hit = before.snapshot.match(before.scope, "回滚", Applicability.OPEN)!!
                val doc = original.getString("meeting")
                assertEquals(doc, search(job, word).getJSONObject(0).getString("doc"))
                when (change) {
                    "correct" ->
                        db.correctSpeaker(
                            operation(2)
                                .put("meeting", doc)
                                .put("n", original.getLong("n"))
                                .put("identity", "SELF")
                                .put("text", "谁来核对回退安排？")
                        )
                    "withdraw" -> correct(doc, original.getLong("n"), "UNKNOWN", 2)
                    "move" ->
                        db.revise(
                            doc,
                            db.document(doc)!!.getLong("updated"),
                            "different",
                            true,
                            null,
                        )
                    "delete" -> db.delete(doc)
                }
                assertFalse(before.snapshot.current(hit))
                before.close()
                restart()
                drain()
                assertNull(db.currentSkill(method.realm))
                val book = live()
                assertNull(book?.snapshot?.match(book.scope, "回滚", Applicability.OPEN))
                book?.close()
                assertTrue(runCatching { search(job, word) }.isFailure)
                val remaining =
                    db.rows("SELECT job FROM review_run WHERE scope=?", method.realm) {
                        it.getText(0)
                    }
                for (id in remaining) assertEquals(0, search(id, word).length())
                assertEquals(
                    control.getString("meeting"),
                    search(controlJob, "Cedar").getJSONObject(0).getString("doc"),
                )
                assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
                InstrumentationRegistry.getInstrumentation()
                    .sendStatus(
                        2,
                        Bundle().apply {
                            putString("stream", "SOURCE_CHANGE $change old=0 live=0 other=1")
                        },
                    )
            }
        } finally {
            saved.forEach { files.erase(profile, it) }
        }
    }
}
