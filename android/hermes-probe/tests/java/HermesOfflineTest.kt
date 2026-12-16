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

// The main interpreter retains certifi's absolute bundle path after a test ends. Recreate
// the APK runtime at the same process-local path, as in the app. Each test still removes it
// and uses a new database, temporary profile and agent. Never touch the app's real runtime.
private val styleTestRoot = "qa-hermes-style-" + UUID.randomUUID()

internal fun HermesApplication.freshStyleTestRoot(): File =
    File(cacheDir, styleTestRoot).apply { check(mkdirs()) }

/** Synthetic inputs and a private database. Never read or change the app credentials. */
class HermesOfflineTest {
    @Test
    fun twoMeetingsUseIndependentAgentProfiles() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as HermesApplication
        val name = "qa-hermes-" + UUID.randomUUID() + ".db"
        val root = app.freshStyleTestRoot()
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
                    val pin =
                        db.addDocument(
                            "private-project",
                            "QA",
                            "note",
                            listOf("PREVIOUS_PRIVATE_NOTE"),
                            "QA",
                        )
                    val scope = DeliveryScope("QA", "briefing", "zh")
                    for (response in listOf("谁来确认回滚？", "回退条件由谁核实？")) {
                        val id = db.start("QA", "zh", pinned = pin, scene = "briefing")
                        db.roomLine(id, "EXCLUDED_MEETING_CONTENT")
                        val prior = db.roomLine(id, "周五上线。")
                        val turn = db.roomLine(id, response)
                        db.finish(id)
                        db.saveArchive(db.pending().single(), "QA", "EXCLUDED_MEETING_CONTENT")
                        for ((n, identity) in listOf(prior to "OTHER", turn to "SELF")) db
                            .correctSpeaker(
                                obj(
                                    "meeting" to id,
                                    "n" to n,
                                    "identity" to identity,
                                    "expectedRevision" to 1,
                                    "opId" to UUID.randomUUID().toString(),
                                )
                            )
                        val args = obj("meeting" to id, "n" to turn, "revision" to 2)
                        val preview = db.deliveryPreview(args, 3)
                        assertTrue(
                            db.queueDelivery(
                                args
                                    .put("ticket", preview.getString("ticket"))
                                    .put("confirmed", true)
                                    .put("consent", 3),
                                3,
                            )
                        )
                        val expected =
                            """{"context":"delivery","signal":"S","judgment":"ROLLBACK","action":"ask","reasoning":"observed","boundary":"unresolved_only","outcome":"unknown","provenance":"A"}"""
                        ns.callAttr("get", "expected").call(response, expected)
                        assertTrue(
                            db.processDelivery(3, { true }, { true }) { payload, authorize ->
                                app.runDelivery(payload, root, authorize) { "offline-test" }
                            }
                        )
                    }
                    db.exec("INSERT INTO personal_consent VALUES('profile',1,1)")
                    assertNull(db.prepareDelivery(scope, true) { true })
                    val card = db.cards("current=1").single()
                    db.reviewDelivery(
                        obj(
                            "id" to card.id,
                            "expectedRevision" to card.revision,
                            "action" to "confirm",
                            "opId" to UUID.randomUUID().toString(),
                        ),
                        3,
                    )
                    db.close()
                    db = Library(app, name)
                    val snap = db.prepareDelivery(scope, true) { true }!!
                    val hit = snap.match(scope, "回滚", Applicability.OPEN)!!
                    db.delete(hit.source.doc)
                    assertFalse(snap.current(hit))
                    db.close()
                    db = Library(app, name)
                    assertNull(db.prepareDelivery(scope, true) { true })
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
                assertEquals(5, summary.getInt("requests"))
                assertEquals(6, summary.getInt("profiles"))
                assertEquals(0, summary.getJSONArray("faults").length())
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
            root.deleteRecursively()
        }
    }
}
