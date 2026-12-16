// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.EOFException
import java.util.UUID
import java.util.concurrent.Executor
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class AsrReplaySafetyTest {
    @Test
    fun noSecondRequestForMissingOrAmbiguousUploadEvidence() {
        val call =
            OkHttpClient().newCall(okhttp3.Request.Builder().url("https://example.invalid").build())
        val ticket = EarlyTranscript.Ticket(Executor { it.run() }, 30000)
        assertFalse(ticket.canRetry(EOFException()))
        ticket.token.timing.callStart(call)
        assertTrue(ticket.canRetry(EOFException()))
        ticket.token.timing.requestBodyStart(call)
        assertFalse(ticket.canRetry(EOFException()))
        assertFalse(ticket.canRetry(java.net.SocketTimeoutException()))
    }

    @Test
    fun mismatchedReceiptDoesNotRepeatTheSameWaveform() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "receipt-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val pcm = ByteArray(96000) { 2 }
            val early = EarlyTranscript(inline) { _, _ -> throw AsrDurationMismatch() }
            early.frame(3200, 48000, true) { pcm }
            val log =
                CloudTranscript(
                    db,
                    db.start("", "zh"),
                    inline,
                    inline,
                    inline,
                    { _, _ -> error("unexpected second upload") },
                    {},
                )
            val metrics = TurnMetrics(0L)
            var failure: String? = null
            log.appendRoom(
                "",
                pcm,
                null,
                { error("unexpected screen") },
                { failure = it },
                requireNotNull(early.take(false)),
                metrics,
            ) { _, _, verdict ->
                assertEquals(TurnAction.DROP, verdict)
            }
            log.close()
            assertEquals("cloudAsrFailed", failure)
            assertEquals("AUDIO_LENGTH", metrics.failure(TurnStage.ASR))
            assertEquals(
                1,
                metrics.appendTo(obj("timings" to obj())).getJSONObject("requests").getInt("asr"),
            )
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun httpClientCannotTransparentlyReplayRecordingBodies() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val keys = Credentials(ctx, UUID.randomUUID().toString())
        try {
            keys.save("offline-placeholder")
            val client =
                OkHttpClient.Builder()
                    .addInterceptor {
                        assertTrue(it.request().body!!.isOneShot())
                        throw EOFException()
                    }
                    .build()
            val agent = Agent(keys, client)
            assertThrows(EOFException::class.java) { agent.transcribe(ByteArray(16000)) }
            assertThrows(EOFException::class.java) {
                agent.transcribeMedia(ByteArray(16000), Generation())
            }
        } finally {
            keys.erase()
        }
    }

    @Test
    fun cancelledUncertainUploadCannotBePaidTwiceButNewQuietWordsAreANewRevision() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "cancelled-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        val inline = Executor { it.run() }
        val call =
            OkHttpClient().newCall(okhttp3.Request.Builder().url("https://example.invalid").build())
        try {
            val id = db.start("", "zh")
            val original = ByteArray(48000) { 1 } + ByteArray(12800)
            val revision = original.copyOf().apply { this[48002] = 1 }
            val errors = mutableListOf<Int>()
            var attempts = 0
            val pipe =
                CloudTranscript(
                    db,
                    id,
                    inline,
                    inline,
                    inline,
                    { bytes, _ ->
                        attempts++
                        assertArrayEquals(asrInput(revision), bytes)
                        "轻声改到明天"
                    },
                    {},
                )
            for (turn in 1..4) {
                val early =
                    EarlyTranscript(inline) { _, token ->
                        if (turn != 2) {
                            token.timing.callStart(call)
                            token.timing.requestBodyStart(call)
                            token.timing.requestBodyEnd(call, 1)
                        }
                        throw EOFException()
                    }
                early.frame(3200, 48000, true) { original }
                val ticket = requireNotNull(early.take(true))
                // A stop can remove only digital padding. That is not new speech.
                val pcm =
                    when (turn) {
                        3 -> revision
                        4 -> original.copyOf(48000)
                        else -> original
                    }
                pipe.appendRoom(
                    "",
                    pcm,
                    null,
                    { TurnAction.NOTE },
                    { errors.add(turn) },
                    early = ticket,
                    liveTurn = turn,
                ) { _, _, action ->
                    assertEquals(if (turn == 3) TurnAction.NOTE else TurnAction.DROP, action)
                }
            }
            pipe.close()
            assertEquals(1, attempts)
            assertEquals(listOf(1, 2, 4), errors)
            assertEquals("轻声改到明天", db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
