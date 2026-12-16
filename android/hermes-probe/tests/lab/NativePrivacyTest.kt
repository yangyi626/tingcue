// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Independent synthetic markers. Never include them in test output, exceptions or analytics. */
internal class NativePrivacyTest : ReviewFixture() {
    private val files = LearningFiles(app)
    private val pref = "tcMarkerPreference"
    private val privateText = "tcMarkerUnselected"
    private val pair = "tcMarkerExchange"
    private val transient = "tcMarkerTemporary"
    private val diagnostic = "tcMarkerDiagnostic"
    private val cached = "tcMarkerVoice"
    private val forbidden = listOf(pref, privateText, transient, diagnostic, cached)

    private fun pump() {
        val index = HermesIndex(db, api)
        var attempts = 0
        while (index.step { true }) check(++attempts < 7)
        assertTrue(db.rows("SELECT 1 FROM hermes_sync") { true }.isEmpty())
    }

    private fun logicalHits(marker: String): Int {
        val tables =
            db.rows(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
            ) {
                it.getText(0)
            }
        var hits = 0
        for (table in tables) {
            check(Regex("[a-zA-Z0-9_]+").matches(table))
            val fields = db.rows("PRAGMA table_info($table)") { it.getText(1) }
            val sql = fields.joinToString(" OR ") { "instr(CAST(\"$it\" AS TEXT),?)>0" }
            hits +=
                db.rows("SELECT count(*) FROM $table WHERE $sql", *Array(fields.size) { marker }) {
                        it.getLong(0).toInt()
                    }
                    .single()
        }
        return hits
    }

    @Test
    fun onlyApprovedPairLeavesTheNativeReviewAndErasedMarkersDoNotReturn() {
        val profile = options().profile
        val selection = record(signal = "${pair}周五上线。")
        check(approve(selection))
        val job = jobs().single()
        val realm = scopes().single()
        val doc = selection.getString("meeting")
        val unselected = record(response = "谁负责${privateText}回滚？")
        val vocabulary = forbidden + pair
        fun directory(scope: String) =
            files.locate(profile, scope, UUID.randomUUID().toString()).parentFile!!
        val memory = directory(preferenceRealm)
        val search = directory(realm)
        try {
            db.editPreference("", "先核对验收条件 $pref")
            val arg =
                db.rows("SELECT uid,revision FROM pref_metadata") {
                        operation(it.getLong(1)).put("id", it.getText(0)).put("enabled", true)
                    }
                    .single()
            db.selectMemory(arg)
            pump()
            assertTrue(
                memory.walkTopDown().single { it.name == "USER.md" }.readText().contains(pref)
            )
            assertTrue(
                search.walkTopDown().none { it.name == "USER.md" && it.readText().contains(pref) }
            )
            assertEquals(1, HermesIndex(db, api).search(job, "回滚") { true }.length())
            assertTrue(logicalHits(pair) > 0)
            assertTrue(logicalHits(pref) > 0)
            assertTrue(logicalHits(privateText) > 0)
            assertTrue(
                runCatching {
                        files.temporary(profile, realm) {
                            File(it, "qa").writeText(transient)
                            error("CANCEL")
                        }
                    }
                    .isFailure
            )
            assertFalse(File(search, ".review").exists())
            val copy = SessionVoice.Copy()
            val block = cached.toByteArray().copyOf(4800)
            copy.append(block, 0, block.size)
            copy.end()
            val voice = SessionVoice()
            voice.played(cached, copy)
            assertNotNull(voice.find(cached))
            val trace = TurnDiagnostics(true, false)
            val event = trace.capture(1, 16000, 6, false, 150)
            event.screened(TurnAction.REPLY, 6, false, false, 300)
            event.metrics.failed(TurnStage.PLAYBACK, Exception(diagnostic))
            event.show(
                obj(
                    "ttsStartMs" to privateText,
                    "transcript" to pair,
                    "memory" to pref,
                    "voice" to cached,
                )
            )
            event.finished(null)
            trace.end("")
            val archive = DiagnosticArchive(db)
            archive.save(
                doc,
                DiagnosticArchive.Entry.capture(
                    trace,
                    "off",
                    0,
                    "0.2.38",
                    System.currentTimeMillis(),
                ),
            )
            val report = archive.preview()!!
            val bytes = archive.export(report.handle)
            assertTrue(bytes.isNotEmpty())
            assertFalse(vocabulary.any { String(bytes).contains(it) })
            val response = contract(selection)
            var calls = 0
            // Exercise the normal Android keystore, endpoint, headers and JSON adapter.
            // Only HTTP delivery is intercepted. Block DNS as a second offline guard.
            val synthetic = UUID.randomUUID().toString()
            val keys = Credentials(app, UUID.randomUUID().toString())
            val client =
                OkHttpClient.Builder()
                    .dns(
                        object : okhttp3.Dns {
                            override fun lookup(hostname: String): List<java.net.InetAddress> =
                                error("unexpected network access")
                        }
                    )
                    .addInterceptor { chain ->
                        val request = chain.request()
                        calls++
                        check(
                            request.method == "POST" &&
                                request.url.toString() ==
                                    "https://api.deepseek.com/v1/chat/completions"
                        )
                        check(request.headers("Authorization") == listOf("Bearer $synthetic"))
                        val buffer = okio.Buffer()
                        checkNotNull(request.body).writeTo(buffer)
                        val text = buffer.readUtf8()
                        check(JSONObject(text).getString("model") == "deepseek-flash")
                        check(text.contains(pair) && forbidden.none(text::contains))
                        check(
                            listOf(job, realm, doc, anchor, profile, synthetic).none(text::contains)
                        )
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("fixture")
                            .body(answer(response).toString().toResponseBody())
                            .build()
                    }
                    .build()
            try {
                keys.save(synthetic)
                val review = HermesReviews(db, api, { true }, Agent(keys, client)::review)
                assertTrue(review.step { true })
            } finally {
                keys.erase()
            }
            assertFalse(keys.configured())
            assertEquals(0, logicalHits(synthetic))
            val usage = db.studyBoard().getJSONObject("usage")
            assertEquals(1, usage.getInt("metered"))
            assertEquals(0, usage.getInt("uncertain"))
            assertEquals(0, usage.getInt("noMeter"))
            assertEquals(100, usage.getInt("input"))
            assertEquals(20, usage.getInt("output"))
            assertEquals(listOf("observed"), states())
            assertFalse(File(search, ".review").exists())
            assertEquals(1, calls)
            db.eraseUserProfile()
            voice.close()
            assertNull(voice.find(cached))
            assertTrue(runCatching { HermesIndex(db, api).search(job, "回滚") { true } }.isFailure)
            // Forgetting a profile must not destroy raw meeting notes or unselected material.
            assertTrue(logicalHits(pair) > 0 && logicalHits(privateText) > 0)
            assertEquals(0, logicalHits(pref))
            db.delete(doc)
            db.delete(unselected.getString("meeting"))
            restart()
            pump()
            assertFalse(memory.exists())
            assertFalse(search.exists())
            assertTrue(runCatching { DiagnosticArchive(db).export(report.handle) }.isFailure)
            for (marker in vocabulary) assertEquals(0, logicalHits(marker))
            assertFalse(vocabulary.any(db.studyBoard().toString()::contains))
            assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
            InstrumentationRegistry.getInstrumentation()
                .sendStatus(
                    2,
                    Bundle().apply {
                        putString(
                            "stream",
                            "MARKER_SCAN markers=${vocabulary.size} approved=$calls diagnosticsBytes=${bytes.size} residual=0 crossScope=0 unauthorized=0",
                        )
                    },
                )
        } finally {
            files.erase(profile, preferenceRealm)
            files.erase(profile, realm)
        }
    }
}
