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
        val pinnedVoice = InstrumentationRegistry.getArguments().getString("pinnedVoice") == "true"
        val prepareVoice =
            InstrumentationRegistry.getArguments().getString("preparedVoice") == "true"
        val withStyle = InstrumentationRegistry.getArguments().getString("hermesStyle") == "true"
        val twoPins = InstrumentationRegistry.getArguments().getString("twoPins") == "true"
        val otherFact = "试点报告周四交付。"
        val priorOptIn = app.styleOptIn
        val approvedStyle = "我讨论方案时用“我的建议是”开头，然后说具体选择。"
        if (withStyle) {
            assertTrue(app.hasHermes)
            assertTrue(app.library.preferences().isEmpty())
        }
        val fact = "预算减半时仅保留蓝鹭离线验票功能。"
        val activity =
            ins.startActivitySync(
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val ready = File(ctx.cacheDir, "qa-mic-ready")
        val previous = app.library.start("试点预算", "zh")
        val topic = "预算" + previous.take(8)
        val original =
            listOf("topic", "pinned", "lang", "scene").associateWith {
                app.settings.getString(it, null)
            }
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
                .putString("topic", topic)
                .remove("pinned")
                .putString("lang", "zh")
                .putString("scene", "discussion")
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
            // A failed earlier test may have left a similar question in this emulator.
            // Keep this run isolated, without deleting or modifying unrelated notes.
            app.library.revise(
                previous,
                app.library.document(previous)!!.getLong("updated"),
                topic,
                true,
                if (twoPins) "**会议决定**\n- $otherFact\n- $fact" else if (pinnedVoice) fact else null,
            )
            if (withStyle) {
                val profileMeeting =
                    app.library.start(
                        "QA",
                        "zh",
                        scene = "discussion",
                        styleConsent = app.styleConsent,
                    )
                try {
                    app.library.roomLine(profileMeeting, "我习惯发言时先说自己的建议，再解释原因。", identity = Identity.SELF)
                    app.library.finish(profileMeeting)
                    val p = app.library.pending().single { it.id == profileMeeting }
                    checkNotNull(app.library.saveArchive(p, "QA", "Synthetic example."))
                    app.settings.edit().putBoolean("styleOptIn", true).commit()
                    assertTrue(app.proposeStyle(profileMeeting))
                    assertTrue(app.library.preferences().isEmpty())
                    // Simulate an explicit edit and acceptance. Never treat the
                    // generated candidate itself as confirmed.
                    app.library.editPreference(
                        "",
                        approvedStyle,
                        profileMeeting,
                        "discussion",
                        "zh",
                        app.styleConsent,
                    )
                    assertTrue(app.library.preferencesFor("briefing", "zh").isEmpty())
                } finally {
                    app.settings.edit().putBoolean("styleOptIn", priorOptIn).commit()
                    app.library.delete(profileMeeting)
                }
            }
            val approved = mutableListOf<String>()
            val tickets =
                if (pinnedVoice) {
                    app.settings.edit().putString("pinned", previous).commit()
                    val list = app.library.visibleDocuments(previous, "zh")
                    val preview =
                        (0 until list.length())
                            .map { list.getJSONObject(it) }
                            .single { it.getString("id") == previous }
                            .getJSONArray("voiceQuotes")
                    if (twoPins) approved.add(otherFact)
                    approved.add(fact)
                    assertEquals(approved.size, preview.length())
                    Array(approved.size) { i ->
                        assertEquals(approved[i], preview.getJSONObject(i).getString("text"))
                        preview.getJSONObject(i).getString("ticket")
                    }
                } else emptyArray<String>()
            if (prepareVoice) {
                ins.waitForIdleSync()
                val draft = app.preparation(app.preparedVoice.clear())
                val q = draft.getJSONArray("questions")
                repeat(q.length()) { approved.add(q.getJSONObject(it).getString("answer").trim()) }
                app.preparedVoice.confirm(draft.getString("draftId"), app.agent::renderVoice)
                assertNotNull(app.preparedVoice.readyId())
            }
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
                    Intent(ctx, ListeningService::class.java)
                        .putExtra("keepAudio", keepAudio)
                        .putExtra("quoteTickets", tickets)
                )
            }
            assertTrue(
                "AudioRecord did not open: " + app.notice,
                await(15000) { app.meeting.phase == "active" },
            )
            ready.writeText("ready")
            var interruptedCue = ""
            var sawPendingQuestion = false
            val gotCue =
                await(50000) {
                    if (
                        pendingOnset &&
                            !sawPendingQuestion &&
                            app.meeting.turnStatus() == "SCREENING"
                    ) {
                        sawPendingQuestion = true
                        app.meeting.onSpeechOnset()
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
                "No cue for synthetic audio, accepted=" +
                    app.meeting.lines +
                    ", notice=" +
                    app.notice,
                gotCue,
            )
            if (pendingOnset) {
                assertTrue("Never saw the question awaiting screening", sawPendingQuestion)
            }
            assertTrue(
                "Prior meeting retrieved automatically",
                app.meeting.latestRefs.map { it.id }.distinct() == listOf(previous),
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
                line.optString("role") == "room" && line.optString("asr") == "cloud"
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
            assertEquals(1, app.meeting.lines.count { it.optString("role") == "coach" })
            if (cueOnset) assertEquals(interruptedCue, app.meeting.cue)
            val diagnostics = app.meeting.diagnosticsReport()!!
            assertTrue(diagnostics.getBoolean("deepSeekVoice"))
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
            val played =
                (0 until turnsLog.length())
                    .map { turnsLog.getJSONObject(it) }
                    .first { it.optString("result") == "PLAYED" }
            val times = played.getJSONObject("timings")
            fun ordered(vararg fields: String) {
                fields.toList().zipWithNext().forEach { (a, b) ->
                    assertTrue(
                        "Expected $a before $b in $times",
                        times.getLong(a) <= times.getLong(b),
                    )
                }
            }
            ordered("confirmedMs", "screenStartMs")
            if (!times.has("earlyAsrMs") || played.has("discardedAsr"))
                ordered("confirmedMs", "asrQueuedMs")
            ordered(
                "asrQueuedMs",
                "asrStartMs",
                "asrDoneMs",
                "screenStartMs",
                "decisionReadyMs",
                "screenedMs",
                "approvedMs",
                "shownMs",
            )
            ordered(
                "asrDoneMs",
                "cueQueuedMs",
                "retrievalStartMs",
                "retrievedMs",
                "sentenceReadyMs",
                "shownMs",
            )
            if (times.has("cueStartMs"))
                ordered("retrievedMs", "cueStartMs", "firstTextMs", "sentenceReadyMs")
            val reused = times.has("preparedVoiceMs")
            if (pinnedVoice) {
                assertEquals("READY", diagnostics.getString("quoteStatus"))
                assertEquals(tickets.size, diagnostics.getInt("quoteRequested"))
                assertEquals(tickets.size, diagnostics.getInt("quoteReady"))
                assertEquals(fact, app.meeting.cue)
                assertTrue(diagnostics.getLong("quoteMs") > 0)
                assertTrue(times.has("jointDecisionMs") && reused)
            } else assertTrue(diagnostics.isNull("quoteStatus"))
            if (reused) {
                assertTrue((prepareVoice || pinnedVoice) && app.meeting.cue in approved)
                assertFalse(times.has("ttsRequestMs") || times.has("ttsFirstPacketMs"))
                assertEquals(previous, app.meeting.latestRefs.single().id)
                ordered(
                    "shownMs",
                    "ttsSubmitMs",
                    "preparedVoiceMs",
                    "audioReadyMs",
                    "ttsStartMs",
                    "ttsFinishedMs",
                )
            } else
                ordered(
                    "shownMs",
                    "ttsSubmitMs",
                    "ttsRequestMs",
                    "ttsFirstPacketMs",
                    "audioReadyMs",
                    "ttsStartMs",
                    "ttsFinishedMs",
                )
            val transport = played.getJSONObject("transport")
            val asrName =
                if (
                    times.has("earlyAsrMs") &&
                        !played.has("discardedAsr") &&
                        !times.has("earlyAsrFailedMs")
                )
                    "earlyAsr"
                else "asr"
            for (name in listOf(asrName, "screen") + if (reused) emptyList() else listOf("tts")) {
                val timing = transport.getJSONObject(name)
                for (key in listOf("acquireMs", "writeMs", "waitMs")) assertTrue(
                    timing.getLong(key) >= 0
                )
                assertTrue(timing.getInt("bodyAttempts") >= 1)
            }
            val recognition = transport.getJSONObject(asrName)
            assertEquals(played.getInt("uploadMs"), recognition.getInt("sentAudioMs"))
            assertTrue(
                kotlin.math.abs(
                    recognition.getInt("reportedAudioMs") - played.getInt("uploadMs")
                ) <= 1
            )
            assertFalse(transport.toString().contains("https"))
            val counts = played.getJSONObject("requests")
            assertEquals(
                1 + played.optInt("discardedAsr") + (if (times.has("earlyAsrFailedMs")) 1 else 0),
                counts.getInt("asr"),
            )
            assertEquals(1, counts.getInt("screen"))
            assertEquals(if (reused) 0 else 1, counts.optInt("tts"))
            assertFalse(diagnostics.toString().contains("预算"))
            assertFalse(diagnostics.toString().contains("验票"))
            val data =
                obj(
                    "room" to finalQuestion,
                    "prepared" to jsonList(approved),
                    "cue" to app.meeting.cue,
                    "refs" to jsonList(app.meeting.latestRefs.map { it.json() }),
                    "playbackCallbackSeconds" to app.meeting.delay,
                    "timings" to app.meeting.timings,
                    "diagnostics" to diagnostics,
                    "onsetWhilePending" to sawPendingQuestion,
                )
            File(ctx.cacheDir, "qa-mic-result.json").writeText(data.toString())
            if (withStyle) {
                if (prepareVoice)
                    assertTrue(
                        "Missing approved opening in a prepared answer",
                        approved.size == 2 && approved.all { it.startsWith("我的建议是") },
                    )
                assertEquals(1, played.getInt("profileCount"))
                assertFalse(diagnostics.toString().contains("我的建议是"))
                assertTrue(
                    "Expected confirmed opening: " + app.meeting.cue,
                    app.meeting.cue.startsWith("我的建议是"),
                )
            }
            if (finalQuestion.contains(BudgetCheck.unknown)) {
                assertTrue(app.meeting.cue.contains("预算"))
                assertFalse(Regex("减半|一半|[0-9万亿]|验票").containsMatchIn(app.meeting.cue))
                assertTrue(played.getBoolean("amountUncertain"))
                assertFalse(Regex("1万|一万").containsMatchIn(finalQuestion))
            }
            // A safe clarification is still a miss on a known-fraction fixture.
            // Assert content after playout so failed trials retain their timings.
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
            assertTrue(app.meeting.cue, app.meeting.cue.contains("离线验票"))
            if (InstrumentationRegistry.getArguments().getString("expectHalf") == "true") {
                assertTrue(
                    "Lost exclusivity: " + app.meeting.cue,
                    Regex("只|仅|唯一").containsMatchIn(app.meeting.cue),
                )
            }
            ins.runOnMainSync { app.meeting.stop() }
            assertTrue(await(10000) { app.meeting.phase == "idle" })
            assertTrue(
                "Meeting not archived",
                await(25000) { app.library.documents().length() > before.size },
            )
            assertNull(app.preparedVoice.readyId())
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
                    "Decision missing: $saved",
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
            val edit = app.settings.edit()
            original.forEach { (key, value) -> edit.putString(key, value) }
            edit.commit()
            file.delete()
            ready.delete()
            app.keys.save("")
            if (withStyle && approvedStyle in app.library.preferences())
                app.library.editPreference(approvedStyle, "")
            app.library.delete(previous)
            report?.let { File(ctx.cacheDir, "qa-diagnostics.json").writeText(it) }
        }
    }
}
