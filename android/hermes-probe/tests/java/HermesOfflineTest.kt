// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic inputs and a private database. Never read or change the app credentials. */
class HermesOfflineTest {
    @Test
    fun twoMeetingsUseIndependentAgentProfiles() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as HermesApplication
        val name = "qa-hermes-" + UUID.randomUUID() + ".db"
        val root = File(app.cacheDir, name).apply { mkdirs() }
        val driver = File(root, "fixture.py")
        ins.context.assets.open("style_endpoint.py").use { src ->
            driver.outputStream().use { src.copyTo(it) }
        }
        var db = Library(app, name)
        try {
            db.editPreference("", "PREVIOUS_PRIVATE_NOTE")
            synchronized(Python::class.java) {
                if (!Python.isStarted()) Python.start(AndroidPlatform(app))
                val ns =
                    Python.getInstance()
                        .getModule("runpy")
                        .callAttr("run_path", driver.absolutePath)
                val durations = mutableListOf<Long>()
                var summary: JSONObject
                try {
                    for ((lang, example, reply) in
                        listOf(
                            Triple("zh", "我习惯先讲结论，再说原因", "我习惯先讲结论，再解释原因。"),
                            Triple("en", "I prefer a concise answer", "I prefer a brief answer."),
                        )) {
                        if (lang == "en") {
                            ns.callAttr("get", "exercise_failure")
                                .call(app.runtime(root).absolutePath, root.absolutePath)
                            val unsupported = "I prefer a calm tone"
                            ns.callAttr("get", "expected").call(unsupported, "NONE")
                            var checked = 0
                            val denied = runCatching {
                                app.runStyle(
                                    unsupported,
                                    "en",
                                    root,
                                    {
                                        checked++
                                        false
                                    },
                                ) {
                                    "offline-test"
                                }
                            }
                            assertTrue(denied.isFailure)
                            assertEquals(1, checked)
                            val failed =
                                runCatching {
                                        app.runStyle(unsupported, "en", root) { "offline-test" }
                                    }
                                    .exceptionOrNull()
                            assertEquals("styleUnavailable", failed?.message)
                        }
                        val id = db.start("QA", lang, scene = "briefing", styleConsent = 3L)
                        db.roomLine(id, "EXCLUDED_MEETING_CONTENT", identity = Identity.SELF)
                        db.roomLine(id, example, identity = Identity.SELF)
                        db.finish(id)
                        db.saveArchive(
                            db.pending().single { it.id == id },
                            "QA",
                            "EXCLUDED_MEETING_CONTENT",
                        )
                        ns.callAttr("get", "expected").call(example, reply)
                        val start = SystemClock.elapsedRealtime()
                        assertTrue(
                            processStyle(db, 3L, id, { true }, { true }) { text, language, authorize
                                ->
                                assertEquals(example, text)
                                app.runStyle(text, language, root, authorize) { "offline-test" }
                            }
                        )
                        durations.add(SystemClock.elapsedRealtime() - start)
                        val candidate = db.candidates(3L).getJSONObject(0)
                        assertEquals(reply, candidate.getString("text"))
                        assertEquals(id, candidate.getString("id"))
                        assertFalse(db.preferencesFor("briefing", lang).contains(reply))
                        db.editPreference("", reply, id, "briefing", lang, 3L)
                        db.close()
                        db = Library(app, name)
                        assertTrue(db.preferencesFor("briefing", lang).contains(reply))
                        assertFalse(db.preferencesFor("discussion", lang).contains(reply))
                        db.editPreference(reply, "")
                        assertEquals(listOf("PREVIOUS_PRIVATE_NOTE"), db.preferences())
                    }
                    val payload = obj("S" to "周五上线。", "A" to "谁来确认回滚？").toString()
                    val expected =
                        """{"context":"delivery","signal":"S","judgment":"ROLLBACK","action":"ask","reasoning":"observed","boundary":"unresolved_only","outcome":"unknown","provenance":"A"}"""
                    ns.callAttr("get", "expected").call("谁来确认回滚", expected)
                    assertEquals(
                        expected,
                        app.runDelivery(payload, root, { true }) { "offline-test" },
                    )
                } finally {
                    summary = JSONObject(ns.callAttr("get", "finish").call().toString())
                    ins.sendStatus(
                        2,
                        Bundle().apply {
                            putString("stream", " offlineHermes=$summary elapsedMs=$durations ")
                        },
                    )
                }
                assertEquals(1, summary.getInt("archives"))
                assertEquals(4, summary.getInt("requests"))
                assertEquals(5, summary.getInt("profiles"))
                assertEquals(0, summary.getJSONArray("faults").length())
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
            root.deleteRecursively()
        }
    }
}
