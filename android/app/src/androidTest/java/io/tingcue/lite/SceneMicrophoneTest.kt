// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.Manifest
import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Disposable emulator only. No user-prepared answers. Count bundled, reused and live audio
 * separately.
 */
class SceneMicrophoneTest {
    @Test
    fun unpreparedQuestion() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val app = ctx.applicationContext as TingCue
        val file = File(ctx.cacheDir, "qa-scene-key")
        assumeTrue(file.isFile && !app.keys.configured())
        val scene = requireNotNull(InstrumentationRegistry.getArguments().getString("scene"))
        val extra = InstrumentationRegistry.getArguments().getString("discussionCase")
        val cases = if (extra != null) "discussion-prompts.json" else "scenes.json"
        val item =
            JSONObject(ins.context.assets.open(cases).bufferedReader().use { it.readText() })
                .getJSONObject(extra ?: scene)
        val activity =
            ins.startActivitySync(
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val ready = File(ctx.cacheDir, "qa-mic-ready")
        val source = UUID.randomUUID().toString()
        val topic = "测试" + source.take(8)
        val original =
            listOf("lang", "scene", "pinned", "topic").associateWith {
                app.settings.getString(it, null)
            }
        fun await(ms: Long, condition: () -> Boolean): Boolean {
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) {
                var yes = false
                ins.runOnMainSync { yes = condition() }
                if (yes) return true
                Thread.sleep(80)
            }
            return false
        }
        try {
            app.library.addDocument(source, "现场背景", "note", listOf(item.getString("context")))
            app.library.revise(
                source,
                app.library.document(source)!!.getLong("updated"),
                topic,
                true,
                null,
            )
            app.settings
                .edit()
                .putString("topic", topic)
                .putString("lang", "zh")
                .putString("scene", scene)
                .remove("pinned")
                .commit()
            app.keys.save(file.readText().trim())
            file.delete()
            ins.uiAutomation.grantRuntimePermission(
                ctx.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            val denoise = InstrumentationRegistry.getArguments().getString("denoise") == "true"
            ins.runOnMainSync {
                ctx.startForegroundService(
                    Intent(ctx, ListeningService::class.java)
                        .putExtra("keepAudio", false)
                        .putExtra("denoise", denoise)
                )
            }
            assertTrue(await(15000) { app.meeting.phase == "active" })
            ready.writeText("ready")
            val follow = InstrumentationRegistry.getArguments().getString("followUp")
            val delegated = follow == "assigned"
            val expected = if (follow == null || delegated) 1 else 2
            val masked =
                InstrumentationRegistry.getArguments().getString("maskedCorrection") == "true"
            // Wait past the full injection. An early fragment must not pass as an abstention.
            if (masked) SystemClock.sleep(9000)
            val played =
                await(if (follow == null) 25000 else 34000) {
                    if (masked) {
                        val rows = app.meeting.diagnosticsReport()!!.getJSONArray("turns")
                        rows.optJSONObject(0)?.optString("result") in setOf("BACKGROUND", "PLAYED")
                    } else if (follow == null) app.meeting.timings.has("ttsFinishedMs")
                    else {
                        val rows = app.meeting.diagnosticsReport()!!.getJSONArray("turns")
                        rows.length() >= 2 &&
                            rows.getJSONObject(0).optString("result") == "PLAYED" &&
                            rows.getJSONObject(1).optString("result") in
                                (if (delegated) setOf("NOTE", "PLAYED") else setOf("PLAYED"))
                    }
                }
            var rooms = listOf<String>()
            var replies = listOf<String>()
            var diagnostics = JSONObject()
            var words = ""
            var overlapLines = 0
            var cue = ""
            var count = 0
            var sources = listOf<String>()
            var times = JSONObject()
            ins.runOnMainSync {
                fun messages(role: String) =
                    app.meeting.lines
                        .filter { it.optString("role") == role }
                        .map { it.getString("text") }
                rooms = messages("room")
                overlapLines = app.meeting.lines.count { it.optString("asr") == "overlap" }
                replies = messages("coach")
                words = rooms.joinToString("")
                diagnostics = app.meeting.diagnosticsReport()!!
                cue = app.meeting.cue
                count = app.meeting.lines.count { it.optString("role") == "coach" }
                sources = app.meeting.latestRefs.map { it.id }
                times = JSONObject(app.meeting.timings.toString())
            }
            File(ctx.cacheDir, "qa-mic-result.json")
                .writeText(
                    obj(
                            "maskedCorrection" to masked,
                            "overlapLines" to overlapLines,
                            "room" to words,
                            "cue" to cue,
                            "questions" to jsonList(rooms),
                            "answers" to jsonList(replies),
                            "timings" to times,
                        )
                        .toString()
                )
            val expectedOverlap = InstrumentationRegistry.getArguments().getString("expectOverlap")
            if (expectedOverlap != null) {
                val report = diagnostics.getJSONArray("turns")
                assertEquals(1, report.length())
                val row = report.getJSONObject(0)
                assertEquals(expectedOverlap.toBooleanStrict(), row.getBoolean("overlapDetected"))
                if (row.getBoolean("overlapDetected"))
                    assertEquals(1, row.getJSONObject("requests").optInt("isolate"))
                if (row.getBoolean("overlapSessionOnly")) {
                    assertEquals(rooms.size, overlapLines)
                    assertFalse(row.getJSONObject("timings").has("archiveQueuedMs"))
                } else assertEquals(0, overlapLines)
            }
            val turns = diagnostics.getJSONArray("turns")
            for (i in 0 until turns.length()) {
                val row = turns.getJSONObject(i)
                val timing = row.getJSONObject("timings")
                if (timing.has("bundledVoiceMs")) {
                    assertEquals(0, row.getJSONObject("requests").optInt("tts"))
                    assertTrue(timing.has("approvedMs") && timing.has("ttsFinishedMs"))
                    assertTrue(timing.getLong("bundledVoiceMs") >= timing.getLong("approvedMs"))
                    assertFalse(timing.has("preparedVoiceMs") || timing.has("sessionVoiceMs"))
                    val answer = replies[i]
                    assertNotNull(ReplyAudio(ctx.assets).audio(answer))
                }
            }
            if (masked) {
                assertTrue("No conclusive result", played)
                val rows = diagnostics.getJSONArray("turns")
                assertEquals(1, rows.length())
                assertEquals(0, diagnostics.getJSONArray("recoveries").length())
                val row = rows.getJSONObject(0)
                assertTrue(row.getLong("spanMs") >= 4000)
                val req = row.getJSONObject("requests")
                val timing = row.getJSONObject("timings")
                assertFalse("咖啡" in words)
                assertFalse(Regex("周五|星期五").containsMatchIn(replies.joinToString() + cue))
                if (count == 0) {
                    assertEquals("BACKGROUND", row.getString("result"))
                    assertEquals(1, req.optInt("isolate"))
                    assertTrue(timing.has("mixedUncertainMs") || timing.has("mixedFilteredMs"))
                    assertFalse(timing.has("retrievalStartMs"))
                    assertEquals(0, req.optInt("tts"))
                    assertFalse(timing.has("ttsStartMs"))
                    assertTrue(words.isEmpty() && cue.isEmpty())
                } else {
                    assertEquals(1, count)
                    assertEquals("PLAYED", row.getString("result"))
                    val wednesday = Regex("周三|星期三")
                    assertTrue(wednesday.containsMatchIn(words))
                    assertTrue(wednesday.containsMatchIn(replies.single()))
                    if (words.contains("试点报告改到周三交了，那现在报告最晚哪天交")) {
                        assertTrue(timing.has("correctedDayMs"))
                        assertEquals("最新日期是周三。", replies.single())
                        assertTrue(sources.isEmpty())
                    }
                }
                return
            }
            assertTrue("No completed cue for $words", played)
            assertTrue("Missing question tail: $words", words.contains(item.getString("tail")))
            assertEquals(expected, count)
            val originalDate = Regex(item.getString("answer"))
            assertTrue(replies.first(), originalDate.containsMatchIn(replies.first()))
            if (item.has("avoid"))
                assertFalse(cue, Regex(item.getString("avoid")).containsMatchIn(cue))
            if (item.has("required"))
                assertTrue(words, Regex(item.getString("required")).containsMatchIn(words))
            if (follow != null) {
                assertEquals(2, rooms.size)
                for (q in rooms) assertTrue(q, "报告" in q && "交" in q)
                val wednesday = Regex("周三|星期三")
                if (follow == "changed") {
                    assertTrue(words, wednesday.containsMatchIn(rooms.last()))
                    assertTrue(cue, wednesday.containsMatchIn(replies.last()))
                    assertFalse(cue, originalDate.containsMatchIn(replies.last()))
                } else if (delegated) {
                    assertTrue(words, "经理" in rooms.last() && "回答" in rooms.last())
                } else assertTrue(cue, originalDate.containsMatchIn(replies.last()))
                val rows = diagnostics.getJSONArray("turns")
                assertEquals(2, rows.length())
                val first = rows.getJSONObject(0)
                val next = rows.getJSONObject(1)
                assertEquals(1, first.getJSONObject("requests").optInt("tts"))
                assertTrue(next.getJSONObject("requests").optInt("screen") > 0)
                if (delegated || follow == "changed") {
                    assertFalse(next.getJSONObject("timings").has("sessionVoiceMs"))
                    assertEquals(
                        if (delegated || next.getJSONObject("timings").has("bundledVoiceMs")) 0
                        else 1,
                        next.getJSONObject("requests").optInt("tts"),
                    )
                    assertEquals(if (delegated) "NOTE" else "PLAYED", next.getString("result"))
                }
                if (follow == "reuse") {
                    assertEquals(replies.first(), replies.last())
                    assertTrue(next.getJSONObject("timings").has("sessionVoiceMs"))
                    assertEquals(0, next.getJSONObject("requests").optInt("tts"))
                }
            }
            val rows = diagnostics.getJSONArray("turns")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (denoise) assertTrue(row.getBoolean("denoiseUsed"))
                else assertFalse(row.has("denoiseUsed"))
            }
            if (
                follow == "changed" &&
                    rows.getJSONObject(1).getJSONObject("timings").has("correctedDayMs")
            )
                assertTrue(sources.isEmpty())
            else assertEquals(listOf(source), sources)
        } finally {
            ins.runOnMainSync { app.meeting.stop() }
            await(12000) { app.meeting.phase == "idle" }
            ins.runOnMainSync {
                app.meeting.diagnosticsReport()?.let {
                    File(ctx.cacheDir, "qa-diagnostics.json").writeText(it.toString())
                }
                activity.finish()
            }
            app.keys.save("")
            file.delete()
            ready.delete()
            val edit = app.settings.edit()
            original.forEach { (k, v) -> edit.putString(k, v) }
            edit.commit()
            app.library.delete(source)
        }
    }
}
