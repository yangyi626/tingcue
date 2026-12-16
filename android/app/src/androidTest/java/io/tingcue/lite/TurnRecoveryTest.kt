// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class TurnRecoveryTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val inline = Executor { it.run() }

    @Test
    fun failedUploadDoesNotQueueAnEmptyScreenOrReportASecondFailure() {
        val name = "qa-queue-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val id = db.start("", "zh")
            var requests = 0
            var screens = 0
            val errors = mutableListOf<String?>()
            val result = mutableListOf<TurnAction>()
            val transcript =
                CloudTranscript(
                    db,
                    id,
                    inline,
                    inline,
                    inline,
                    { _, _ ->
                        if (++requests == 1) throw java.net.UnknownHostException("private")
                        else "周五交付"
                    },
                    {},
                    Executor {
                        screens++
                        if (requests == 1) throw RejectedExecutionException() else it.run()
                    },
                )
            repeat(2) {
                transcript.appendRoom(
                    "",
                    byteArrayOf(1, 0),
                    null,
                    { TurnAction.NOTE },
                    { errors.add(it) },
                ) { _, _, decision ->
                    result.add(decision)
                }
            }
            transcript.close()
            assertEquals(listOf("cloudAsrFailed"), errors)
            assertEquals(1, screens)
            assertEquals(listOf(TurnAction.DROP, TurnAction.NOTE), result)
            assertEquals("周五交付", db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun providerFailuresAreScopedAndNextSpeechStillArchives() {
        val name = "qa-asr-" + UUID.randomUUID()
        val db = Library(ctx, "$name.db")
        val credentials = Credentials(ctx, name)
        try {
            val statuses = listOf(401, 403, 402, 429, 500, 0, 1, 200)
            var calls = 0
            val http =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val code = statuses[calls++]
                        if (code == 0) throw java.net.UnknownHostException("private address")
                        if (code == 1) throw java.net.SocketTimeoutException("private path")
                        val data =
                            if (code == 200) obj("text" to "周五交付").toString()
                            else "private provider response"
                        Response.Builder()
                            .request(chain.request())
                            .code(code)
                            .message("test")
                            .protocol(Protocol.HTTP_1_1)
                            .body(data.toResponseBody())
                            .build()
                    }
                    .build()
            val agent = Agent(credentials, http)
            val log = TurnDiagnostics(true, false)
            val id = db.start("", "zh")
            val transcript = CloudTranscript(db, id, inline, inline, inline, agent::transcribe, {})
            credentials.save("local-placeholder")
            val expected =
                listOf(
                    "keyDenied",
                    "keyDenied",
                    "balance",
                    "busy",
                    "cloudAsrFailed",
                    "asrNetwork",
                    "asrNetwork",
                    "",
                )
            for ((n, code) in expected.withIndex()) {
                val trace = log.capture(n + 1, 16000, 0, false, 400)
                trace.transcribing()
                transcript.appendRoom(
                    "",
                    ByteArray(32000) { 1 },
                    null,
                    { TurnAction.NOTE },
                    {
                        assertEquals("cloudAsrFailed", it)
                        trace.transcriptionFailed()
                    },
                    metrics = trace.metrics,
                    liveTurn = n + 1,
                ) { text, cloud, decision ->
                    trace.screened(decision, text.length, cloud, true, 500)
                }
                assertEquals(n + 1, calls)
                assertEquals(if (code == "") "NOTE" else "ASR_FAILED", trace.result())
                assertEquals(code, log.notice())
                assertFalse(log.report().toString().contains("private"))
            }
            transcript.close()
            assertEquals("周五交付", db.pending().single().text)
        } finally {
            credentials.erase()
            ctx.deleteSharedPreferences(name)
            db.close()
            ctx.deleteDatabase("$name.db")
        }
    }

    @Test
    fun lateErrorsCannotReplaceNewerNoticesOrReturnAfterDismissal() {
        val log = TurnDiagnostics(true, false)
        fun turn(i: Int) = log.capture(i, 16000, 0, false, 400)
        val first = turn(1)
        val second = turn(2)
        second.screened(TurnAction.REPLY, 12, true, true, 500)
        second.metrics.failed(TurnStage.CUE, java.io.IOException("balance"))
        second.generationFailed(false)
        assertEquals("balance", log.notice())
        log.dismissNotice()
        first.metrics.failed(TurnStage.ASR, java.net.UnknownHostException())
        first.transcriptionFailed()
        assertEquals("", log.notice())
        val third = turn(3)
        val fourth = turn(4)
        fourth.screened(TurnAction.NOTE, 6, true, true, 400)
        third.screenFailed(true)
        assertEquals("", log.notice())
        val fifth = turn(5)
        fifth.metrics.failed(TurnStage.SCREEN, java.io.IOException("busy"))
        fifth.screenFailed()
        assertEquals("busy", log.notice())
        turn(6).screened(TurnAction.DROP, 0, false, true, 400)
        assertEquals("busy", log.notice())
        val seventh = turn(7)
        seventh.screened(TurnAction.REPLY, 12, true, true, 400)
        assertEquals("", log.notice())
        seventh.metrics.failed(TurnStage.CUE, java.net.SocketTimeoutException("private"))
        seventh.generationFailed(true)
        assertEquals("cueNetwork", log.notice())
        assertEquals("GENERATION_TIMEOUT", seventh.result())
        turn(8).screened(TurnAction.NOTE, 6, true, true, 400)
        assertEquals("", log.notice())
        assertFalse(log.report().toString().contains("private"))
    }
}
