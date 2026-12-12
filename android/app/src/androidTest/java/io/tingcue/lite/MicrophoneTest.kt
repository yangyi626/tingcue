package io.tingcue.lite

import android.Manifest
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MicrophoneTest {
    @Test
    fun listenToInjectedMicrophone() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val app = ctx.applicationContext as TingCue
        val file = File(ctx.cacheDir, "qa-audio-key")
        assumeTrue("Optional external emulator microphone fixture", file.isFile)
        assumeTrue("Use a clean debug-only test profile", !app.keys.configured())
        val cueOnset = InstrumentationRegistry.getArguments().getString("cueOnset") == "true"
        val pendingOnset =
            InstrumentationRegistry.getArguments().getString("pendingOnset") == "true"
        val keepAudio = InstrumentationRegistry.getArguments().getString("keepAudio") != "false"
        val useCloud = InstrumentationRegistry.getArguments().getString("localAsr") != "true"
        val previousCloud = app.cloudAsr
        val fact = "预算减半时仅保留蓝鹭离线验票功能。"
        val activity =
            ins.startActivitySync(
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val ready = File(ctx.cacheDir, "qa-mic-ready")
        val previous = app.library.start("试点预算", "zh")
        fun await(ms: Long, check: () -> Boolean): Boolean {
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) {
                var ok = false
                ins.runOnMainSync { ok = check() }
                if (ok) return true
                Thread.sleep(100)
            }
            return false
        }
        try {
            app.keys.save(file.readText().trim())
            file.delete()
            app.settings
                .edit()
                .putString("topic", "预算")
                .putString("lang", "zh")
                .putBoolean("cloudAsr", useCloud)
                .commit()
            app.library.line(previous, "room", "会议决定：" + fact)
            app.library.finish(previous)
            app.retryArchive()
            assertTrue(
                "Prior meeting archive",
                await(25000) { app.library.document(previous) != null },
            )
            assertTrue(
                "Prior note contains fact",
                app.library.document(previous)!!.getString("text").contains("验票"),
            )
            val existing = app.library.documents()
            val before =
                (0 until existing.length())
                    .map { existing.getJSONObject(it).getString("id") }
                    .toSet()
            ins.uiAutomation.grantRuntimePermission(
                ctx.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            ins.runOnMainSync {
                ctx.startForegroundService(
                    Intent(ctx, ListeningService::class.java).putExtra("keepAudio", keepAudio)
                )
            }
            assertTrue(
                "AudioRecord did not open: " + app.notice,
                await(15000) { app.meeting.phase == "active" },
            )
            ready.writeText("ready")
            var interruptedCue = ""
            var sawPendingQuestion = false
            var sawBlankAfterDraft = false
            val screenedCandidates = linkedSetOf<String>()
            var sawQuestionDraft = false
            val drafts = mutableListOf<String>()
            val gotCue =
                await(50000) {
                    if (
                        app.meeting.partial.isNotEmpty() &&
                            drafts.lastOrNull() != app.meeting.partial
                    )
                        drafts.add(app.meeting.partial)

                    app.meeting.lines
                        .filter { it.optString("asr") == "pending" }
                        .forEach { screenedCandidates.add(it.optString("text")) }
                    if (pendingOnset && app.meeting.cue.isBlank()) {
                        val questionRows =
                            app.meeting.lines.filter {
                                it.optString("role") == "room" && "预算" in it.optString("text")
                            }
                        if (
                            sawQuestionDraft &&
                                app.meeting.partial.isEmpty() &&
                                questionRows.isEmpty()
                        )
                            sawBlankAfterDraft = true
                        if ("预算" in app.meeting.partial) sawQuestionDraft = true
                        if (
                            !sawPendingQuestion &&
                                questionRows.any { it.optString("asr") == "pending" }
                        ) {
                            // The next noise starts while the question is waiting for its verdict.
                            sawPendingQuestion = true
                            app.meeting.onSpeechOnset()
                        }
                    }
                    if (app.meeting.cue.isBlank()) false
                    else {
                        if (cueOnset) {
                            assertNull(
                                "Playback already started before the onset",
                                app.meeting.delay,
                            )
                            interruptedCue = app.meeting.cue
                            app.meeting.onSpeechOnset()
                        }
                        true
                    }
                }
            assertTrue(
                "No cue for synthetic audio; drafts=" +
                    drafts.takeLast(12) +
                    ", accepted=" +
                    app.meeting.lines +
                    ", notice=" +
                    app.notice,
                gotCue,
            )
            if (pendingOnset) {
                assertTrue("No live question draft", sawQuestionDraft)
                assertTrue("Never saw the question awaiting screening", sawPendingQuestion)
                assertFalse(
                    "Transcript vanished between partial and accepted row",
                    sawBlankAfterDraft,
                )
            }
            assertTrue(app.meeting.cue, app.meeting.cue.contains("离线验票"))
            assertTrue(
                "Prior meeting retrieved automatically",
                app.meeting.latestRefs.any { it.id == previous },
            )
            assertTrue(
                "Meeting cue did not start playing on the default media output",
                await(15000) { app.meeting.delay != null },
            )
            assertTrue(
                "Playback did not reach the end of the reply",
                await(20000) { app.meeting.timings.has("ttsFinishedMs") },
            )
            assertTrue(
                app.meeting.timings.getLong("ttsFinishedMs") >
                    app.meeting.timings.getLong("ttsStartMs")
            )
            fun acceptedRoom(line: org.json.JSONObject) =
                line.optString("role") == "room" &&
                    (if (useCloud) line.optString("asr") == "cloud" else !line.has("asr"))
            val transcriptArrived =
                await(12000) {
                    val text =
                        app.meeting.lines.filter(::acceptedRoom).joinToString("") {
                            it.getString("text")
                        }
                    text.contains("预算") && text.contains("保留")
                }
            assertTrue(
                "Cloud result for synthetic question: " +
                    app.meeting.lines.filter { it.optString("role") == "room" },
                transcriptArrived,
            )
            val finalQuestion =
                app.meeting.lines
                    .last {
                        acceptedRoom(it) &&
                            "预算" in it.optString("text") &&
                            "保留" in it.optString("text")
                    }
                    .getString("text")
            if (InstrumentationRegistry.getArguments().getString("expectHalf") == "true") {
                assertTrue("Missing the last word: $finalQuestion", "功能" in finalQuestion)
                assertTrue(
                    "Lost the fraction: $finalQuestion",
                    "一半" in finalQuestion || "减半" in finalQuestion,
                )
                assertFalse(
                    "Invented amount: $finalQuestion",
                    Regex("(?:一一?|1)万").containsMatchIn(finalQuestion),
                )
            }
            assertEquals(1, app.meeting.lines.count { it.optString("role") == "coach" })
            if (cueOnset) assertEquals(interruptedCue, app.meeting.cue)
            val diagnostics = app.meeting.diagnosticsReport()!!
            val turnsLog = diagnostics.getJSONArray("turns")
            assertTrue(
                (0 until turnsLog.length()).any {
                    val row = turnsLog.getJSONObject(it)
                    row.optString("result") == "PLAYED" &&
                        row.optString("decision") == "REPLY" &&
                        row.getJSONObject("timings").getLong("ttsStartMs") ==
                            app.meeting.timings.getLong("ttsStartMs")
                }
            )
            assertFalse(diagnostics.toString().contains("预算"))
            assertFalse(diagnostics.toString().contains("验票"))
            val data =
                obj(
                    "room" to finalQuestion,
                    "cue" to app.meeting.cue,
                    "refs" to jsonList(app.meeting.latestRefs.map { it.json() }),
                    "playbackCallbackSeconds" to app.meeting.delay,
                    "timings" to app.meeting.timings,
                    "diagnostics" to diagnostics,
                    "onsetWhilePending" to sawPendingQuestion,
                    "blankAfterDraft" to sawBlankAfterDraft,
                )
            File(ctx.cacheDir, "qa-mic-result.json").writeText(data.toString())
            ins.runOnMainSync { app.meeting.stop() }
            assertTrue(await(10000) { app.meeting.phase == "idle" })
            assertTrue(
                "Meeting not archived",
                await(25000) { app.library.documents().length() > before.size },
            )
            val docs = app.library.documents()
            val savedId =
                (0 until docs.length())
                    .map { docs.getJSONObject(it).getString("id") }
                    .single { it !in before }
            val doc = app.library.readMeeting(savedId)!!
            if (!keepAudio) {
                assertFalse(doc.has("recording"))
                assertFalse(app.library.audioDir(savedId).exists())
                app.library.delete(savedId)
                return
            }
            val audio = doc.getJSONObject("recording")
            assertEquals("ready", audio.getString("status"))
            val turns = audio.getJSONArray("turns")
            if (InstrumentationRegistry.getArguments().getString("handsFree") == "true") {
                val saved =
                    (0 until turns.length()).joinToString("\n") {
                        turns.getJSONObject(it).getString("text")
                    }
                assertTrue(
                    "Decision missing: $saved; candidates=$screenedCandidates",
                    listOf("周五", "星期五").any { it in saved } && "初稿" in saved,
                )
                assertFalse(
                    "Advert was retained: $saved",
                    listOf("直播", "优惠", "关注").any { it in saved },
                )
            }
            val question =
                (0 until turns.length())
                    .map { turns.getJSONObject(it) }
                    .first { it.getString("text") == finalQuestion }
            assertTrue(question.getLong("start") < question.getLong("end"))
            assertTrue(question.getLong("end") <= audio.getLong("samples"))
            app.library.delete(savedId)
        } finally {
            var report: String? = null
            ins.runOnMainSync { app.meeting.stop() }
            await(10000) { app.meeting.phase == "idle" }
            ins.runOnMainSync {
                report = app.meeting.diagnosticsReport()?.toString()
                activity.finish()
            }
            app.settings.edit().putBoolean("cloudAsr", previousCloud).commit()
            file.delete()
            ready.delete()
            app.keys.save("")
            app.library.delete(previous)
            report?.let { File(ctx.cacheDir, "qa-diagnostics.json").writeText(it) }
        }
    }
}
