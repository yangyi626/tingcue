// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only for an empty, disposable app install. Both invocations use the installed app's Library. */
class HermesUpgradeTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val tc = ins.targetContext.applicationContext as TingCue
    private val data
        get() = tc.library

    private val marker = "QA-038-archive"
    private val prefs
        get() = tc.getSharedPreferences("qa-038", 0)

    private val args = InstrumentationRegistry.getArguments()

    private fun guard(version: String) {
        assumeTrue(args.getString("upgrade038") == "offline")
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && !tc.keys.configured())
        check(Settings.Global.getInt(tc.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        assertEquals(version, tc.packageManager.getPackageInfo(tc.packageName, 0).versionName)
    }

    private fun report(message: String) =
        ins.sendStatus(2, Bundle().apply { putString("stream", message) })

    @Test
    fun seedOnOldBinary() {
        guard("0.2.38")
        check(data.rows("SELECT 1 FROM docs") { true }.isEmpty())
        val anchor =
            data.addDocument(
                UUID.randomUUID().toString(),
                marker,
                "text",
                listOf("Synthetic only"),
                "Atlas",
            )
        val doc = UUID.randomUUID().toString()
        data.startSession(marker, "zh", doc, anchor, "discussion", null, "")
        val other = data.roomLine(doc, "周五上线。", 0L..15999L)
        val own = data.roomLine(doc, "谁负责回滚？", 16000L..31999L)
        data.finish(doc)
        checkNotNull(
            data.saveArchive(data.pending().single { it.id == doc }, marker, "QA synthetic")
        )
        for ((turn, identity) in listOf(other to "OTHER", own to "SELF")) {
            data.correctSpeaker(
                obj(
                    "meeting" to doc,
                    "n" to turn,
                    "expectedRevision" to 1,
                    "identity" to identity,
                    "opId" to UUID.randomUUID().toString(),
                )
            )
        }
        data.editPreference("", "我习惯先说结论")
        if (tc.hasHermes) check(tc.settings.edit().putBoolean("styleOptIn", true).commit())
        check(
            prefs
                .edit()
                .putString("doc", doc)
                .putString("pin", anchor)
                .putLong("turn", own)
                .putString("profile", data.learningOptions().profile)
                .commit()
        )
        assertFalse(data.hermesStatePresent())
        report("SEED version=0.2.38 docs=2 turns=2 legacyStyle=${tc.styleOptIn} study=0")
    }

    private fun startOfflineMeeting(anchor: String): Boolean {
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val client =
            OkHttpClient.Builder()
                .addInterceptor {
                    if (it.request().url.encodedPath == "/models") started.countDown()
                    throw java.io.IOException("offline")
                }
                .build()
        val meeting = Meeting(tc, Agent(tc.keys, client))
        val previous = tc.pinned
        try {
            check(tc.settings.edit().putString("pinned", anchor).commit())
            tc.keys.save("offline-placeholder")
            ins.uiAutomation.grantRuntimePermission(
                tc.packageName,
                Manifest.permission.RECORD_AUDIO,
            )
            ins.runOnMainSync {
                tc.startingMeeting = true
                meeting.start(keepAudio = false) { stopped.countDown() }
            }
            started.await(6, TimeUnit.SECONDS)
            ins.runOnMainSync { assertEquals("active", meeting.phase) }
            val fresh = meeting.meetingId
            val enrolled =
                synchronized(data) {
                    assertEquals(
                        "Atlas",
                        data
                            .rows(
                                "SELECT project FROM meetings WHERE id=? AND state='active'",
                                fresh,
                            ) {
                                it.getText(0)
                            }
                            .single(),
                    )
                    data
                        .rows(
                            "SELECT 1 FROM hermes_session WHERE doc=? AND anchor=?",
                            fresh,
                            anchor,
                        ) {
                            true
                        }
                        .isNotEmpty()
                }
            ins.runOnMainSync { meeting.stop() }
            assertTrue(stopped.await(10, TimeUnit.SECONDS))
            return enrolled
        } finally {
            ins.runOnMainSync {
                meeting.stop()
                tc.startingMeeting = false
            }
            tc.keys.erase()
            check(tc.settings.edit().putString("pinned", previous).commit())
            if (meeting.meetingId.isNotBlank() && meeting.phase == "idle")
                data.delete(meeting.meetingId)
        }
    }

    @Test
    fun inspectAfterReplacement() {
        guard("0.2.43")
        val flavor = args.getString("hermesBuild")
        val lab = flavor == "lab"
        check(flavor in listOf("lite", "ordinary", "lab"))
        assertEquals(lab, tc.learningPort != null)
        val doc = checkNotNull(prefs.getString("doc", null))
        val anchor = checkNotNull(prefs.getString("pin", null))
        val n = prefs.getLong("turn", -1)
        val activity =
            ins.startActivitySync(
                Intent(tc, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        try {
            val initial = data.learningOptions()
            assertFalse(initial.keep || initial.reflect || initial.use)
            assertEquals(prefs.getString("profile", null), initial.profile)
            assertEquals(tc.hasHermes, tc.styleOptIn)
            assertEquals(marker, data.document(doc)!!.getString("title"))
            assertEquals("谁负责回滚？", data.speakers(doc).getJSONObject(1).getString("text"))
            assertEquals(1, data.rows("SELECT 1 FROM prefs WHERE text='我习惯先说结论'") { true }.size)
            assertNotNull(data.document(anchor))
            val old = obj("meeting" to doc, "n" to n, "revision" to 2)
            assertNotNull(data.deliverySample(doc, n, 2))
            fun noUpload() {
                assertTrue(
                    data.rows("SELECT 1 FROM hermes_session WHERE doc=?", doc) { true }.isEmpty()
                )
                assertTrue(data.rows("SELECT 1 FROM review_run") { true }.isEmpty())
                assertTrue(data.rows("SELECT 1 FROM review_budget") { true }.isEmpty())
                assertTrue(
                    data.rows("SELECT 1 FROM learning_job WHERE extractor=2") { true }.isEmpty()
                )
                assertTrue(data.rows("PRAGMA foreign_key_check") { true }.isEmpty())
            }
            noUpload()
            val states =
                if (lab) listOf("000", "001", "100", "101", "110", "111") else listOf("000")
            for (flags in states) {
                val command =
                    obj(
                        "schemaVersion" to 1,
                        "requestId" to UUID.randomUUID().toString(),
                        "expectedRevision" to data.learningOptions().revision,
                        "confirmed" to true,
                        "keep" to (flags[0] == '1'),
                        "reflect" to (flags[1] == '1'),
                        "use" to (flags[2] == '1'),
                    )
                if (lab) tc.hermesCall("hermes.options", command)
                else
                    assertEquals(
                        "UNSUPPORTED",
                        runCatching { tc.hermesCall("hermes.options", command.put("keep", true)) }
                            .exceptionOrNull()
                            ?.message,
                    )
                assertTrue(runCatching { data.studyPreview(old) }.isFailure)
                assertEquals(marker, data.document(doc)!!.getString("title"))
                assertEquals(2, data.speakers(doc).length())
                val enrolled = startOfflineMeeting(anchor)
                assertEquals(flags[0] == '1', enrolled)
                noUpload()
                report(
                    "UPGRADE flavor=$flavor flags=$flags oldPreview=0 active=1 newEnrollment=$enrolled jobs=0 requests=0"
                )
            }
            if (lab)
                tc.hermesCall(
                    "hermes.options",
                    obj(
                        "schemaVersion" to 1,
                        "requestId" to UUID.randomUUID().toString(),
                        "expectedRevision" to data.learningOptions().revision,
                        "confirmed" to true,
                        "keep" to false,
                        "reflect" to false,
                        "use" to false,
                    ),
                )
            noUpload()
        } finally {
            ins.runOnMainSync { activity.finish() }
        }
    }
}
