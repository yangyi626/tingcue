// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AsrReceiptTest {
    @Test
    fun compareOnlySentPcmAndRejectInvalidResponses() {
        val timing = TransportTiming()
        val body = obj("text" to "  周四  ", "request_id" to "private-id")
        assertEquals("周四", asrResponse(body, 32014, timing))
        assertFalse(timing.snapshot().has("reportedAudioMs"))
        for (value in listOf(999, 1000, 1001)) {
            assertEquals("周四", asrResponse(body.put("duration_ms", value), 32014, timing))
            assertEquals(value, timing.snapshot().getInt("reportedAudioMs"))
        }
        for (value in listOf(JSONObject.NULL, "1000", 123456789L, -1, 1.1, 990, 1002)) {
            val failure =
                runCatching { asrResponse(body.put("duration_ms", value), 32014, timing) }
                    .exceptionOrNull()
            assertTrue(failure is AsrDurationMismatch)
        }
        assertEquals(1000, timing.snapshot().getInt("sentAudioMs"))
        assertFalse(timing.snapshot().toString().contains("private-id"))
        for (value in listOf(JSONObject.NULL, 1, obj("x" to 1))) {
            assertTrue(
                runCatching {
                        asrResponse(body.put("duration_ms", 1000).put("text", value), 32014, timing)
                    }
                    .isFailure
            )
        }
    }

    @Test
    fun onlyAConfirmedFullResponseCanReachScreeningAndNotes() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "qa-receipt-" + UUID.randomUUID() + ".db"
        val db = Library(ctx, name)
        try {
            val inline = Executor { it.run() }
            val session = db.start("QA", "zh")
            var calls = 0
            val issues = mutableListOf<String?>()
            val screened = mutableListOf<String>()
            val transcript =
                CloudTranscript(
                    db,
                    session,
                    inline,
                    inline,
                    inline,
                    { raw, token ->
                        calls++
                        val body =
                            if (calls == 2) obj("text" to "错误日期", "duration_ms" to 300)
                            else obj("text" to "周四", "duration_ms" to 3000)
                        asrResponse(body, raw.size, token.timing)
                    },
                    {},
                )
            fun submit(early: Boolean): JSONObject {
                val ticket =
                    if (early) {
                        val job =
                            EarlyTranscript(inline) { audio, token ->
                                asrResponse(
                                    obj("text" to "不完整", "duration_ms" to 160),
                                    audio.size,
                                    token.timing,
                                )
                            }
                        job.frame(3200, 48000, true) { ByteArray(80000) { 1 } }
                        requireNotNull(job.take(false))
                    } else null
                val metrics = TurnMetrics(0)
                transcript.appendRoom(
                    "",
                    ByteArray(96000) { 1 },
                    null,
                    {
                        screened.add(it)
                        TurnAction.NOTE
                    },
                    { issues.add(it) },
                    ticket,
                    metrics,
                ) { _, _, _ ->
                }
                return metrics.appendTo(obj("timings" to JSONObject()))
            }
            val retried = submit(true)
            val wire = retried.getJSONObject("transport")
            assertEquals(2500, wire.getJSONObject("earlyAsr").getInt("sentAudioMs"))
            assertEquals(160, wire.getJSONObject("earlyAsr").getInt("reportedAudioMs"))
            assertEquals(3000, wire.getJSONObject("asr").getInt("reportedAudioMs"))
            assertEquals(2, retried.getJSONObject("requests").getInt("asr"))
            assertEquals("AUDIO_LENGTH", retried.getJSONObject("failures").getString("earlyAsr"))
            val dropped = submit(false)
            assertEquals(1, dropped.getJSONObject("requests").getInt("asr"))
            assertEquals("AUDIO_LENGTH", dropped.getJSONObject("failures").getString("asr"))
            assertFalse(dropped.toString().contains("错误日期"))
            submit(false)
            transcript.close()
            assertEquals(listOf("cloudAsrFailed"), issues)
            assertEquals(listOf("周四", "周四"), screened)
            assertEquals("周四\n周四", db.pending().single().text)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
