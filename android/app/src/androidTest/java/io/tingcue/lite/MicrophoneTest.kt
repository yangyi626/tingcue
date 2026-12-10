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
                .putBoolean("cloudAsr", true)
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
            val before = app.library.documents().length()
            ins.uiAutomation.grantRuntimePermission(
                ctx.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            ins.runOnMainSync {
                ctx.startForegroundService(Intent(ctx, ListeningService::class.java))
            }
            assertTrue(
                "AudioRecord did not open: " + app.notice,
                await(15000) { app.meeting.phase == "active" },
            )
            ready.writeText("ready")
            var interruptedCue = ""
            assertTrue(
                "No confirmed microphone cue: " + app.notice,
                await(50000) {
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
                },
            )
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
                "Cloud transcript did not reach the live feed",
                await(12000) {
                    app.meeting.lines.any {
                        it.optString("asr") == "cloud" && it.optString("text").contains("功能")
                    }
                },
            )
            assertEquals(1, app.meeting.lines.count { it.optString("role") == "coach" })
            if (cueOnset) assertEquals(interruptedCue, app.meeting.cue)
            val data =
                obj(
                    "room" to
                        app.meeting.lines
                            .first { it.optString("role") == "room" }
                            .getString("text"),
                    "cue" to app.meeting.cue,
                    "refs" to jsonList(app.meeting.latestRefs.map { it.json() }),
                    "playbackCallbackSeconds" to app.meeting.delay,
                    "timings" to app.meeting.timings,
                )
            File(ctx.cacheDir, "qa-mic-result.json").writeText(data.toString())
            ins.runOnMainSync { app.meeting.stop() }
            assertTrue(await(10000) { app.meeting.phase == "idle" })
            assertTrue(
                "Meeting not archived",
                await(25000) { app.library.documents().length() > before },
            )
        } finally {
            ins.runOnMainSync {
                app.meeting.stop()
                activity.finish()
            }
            app.settings.edit().putBoolean("cloudAsr", previousCloud).commit()
            file.delete()
            ready.delete()
            app.keys.save("")
            app.library.delete(previous)
        }
    }
}
