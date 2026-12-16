// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.FutureTask
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OwnerProbeTest {
    private val reference = floatArrayOf(1f, 0f)
    private val matcher = OwnerMatcher().apply { install(clear(), reference) }
    private val ticket = matcher.ticket()!!

    private fun row(metrics: TurnMetrics) =
        metrics.appendTo(JSONObject().put("timings", JSONObject()))

    @Test
    fun slowResultNeverWaitsOrChangesFrozenOutcome() {
        val probe = OwnerProbe()
        val metrics = TurnMetrics(0)
        val job = FutureTask<FloatArray?> { probe.encode { reference } }
        val snapshot = probe.sample(job)
        assertNull(snapshot)
        job.run()
        assertEquals(Identity.UNKNOWN, probe.check(matcher, ticket, snapshot, true, metrics))
        val report = row(metrics).getJSONObject("ownerCheck")
        assertEquals("DEADLINE", report.getString("status"))
        assertEquals(1, report.length())
        assertEquals(0, row(metrics).getJSONObject("requests").length())
    }

    @Test
    fun missingOrIneligibleResultsCannotCauseAttribution() {
        fun status(job: FutureTask<FloatArray?>?, eligible: Boolean = true): String {
            val probe = OwnerProbe()
            val metrics = TurnMetrics(0)
            assertEquals(
                Identity.UNKNOWN,
                probe.check(matcher, ticket, probe.sample(job), eligible, metrics),
            )
            return row(metrics).getJSONObject("ownerCheck").getString("status")
        }
        assertEquals("BUSY", status(null))
        assertEquals("SKIPPED", status(null, false))
        assertEquals(
            "SKIPPED",
            status(FutureTask<FloatArray?> { reference }.apply { run() }, false),
        )
        assertEquals(
            "CANCELLED",
            status(FutureTask<FloatArray?> { reference }.apply { cancel(false) }),
        )
        assertEquals("UNAVAILABLE", status(FutureTask<FloatArray?> { null }.apply { run() }))
        assertEquals(
            "UNAVAILABLE",
            status(FutureTask<FloatArray?> { error("not exported") }.apply { run() }),
        )
        val metrics = TurnMetrics(0)
        matcher.clear()
        assertEquals(
            Identity.UNKNOWN,
            OwnerProbe().check(matcher, ticket, reference, true, metrics),
        )
        assertFalse(row(metrics).has("ownerCheck"))
    }

    @Test
    fun anonymousMetricsExcludeTimeSpentWaitingOnNetwork() {
        var nanos = 0L
        val probe = OwnerProbe { nanos.also { nanos += 2000 } }
        val job =
            FutureTask<FloatArray?> {
                    probe.encode {
                        nanos += 8000
                        reference
                    }
                }
                .apply { run() }
        nanos += 7000000000L
        val metrics = TurnMetrics(0)
        assertEquals(Identity.SELF, probe.check(matcher, ticket, probe.sample(job), true, metrics))
        val report = row(metrics).getJSONObject("ownerCheck")
        assertEquals(4, report.length())
        assertEquals("READY", report.getString("status"))
        assertEquals(2, report.getInt("queueUs"))
        assertEquals(10, report.getInt("encodeUs"))
        assertEquals(2, report.getInt("compareUs"))
    }

    @Test
    fun alternateThirtySyntheticPairsWithoutChangingFirstTurnOrCallingNetwork() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val bytes = inst.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val encoder = VoiceEncoder(inst.targetContext.assets)
        val voice = requireNotNull(encoder.encode(bytes))
        matcher.install(ticket, voice)
        val model = mutableListOf<Long>()
        val comparison = mutableListOf<Long>()
        var calls = 0
        repeat(60) { i ->
            val enabled = i % 2 == 1
            val probe = if (enabled) OwnerProbe() else null
            val metrics = TurnMetrics(0)
            val job =
                FutureTask<FloatArray?> {
                        calls++
                        if (probe == null) encoder.encode(bytes)
                        else probe.encode { encoder.encode(bytes) }
                    }
                    .apply { run() }
            val vector = if (probe == null) job.get() else probe.sample(job)
            val hint = VoiceContext().hint(vector)
            assertEquals("unknown", hint)
            val label = probe?.check(matcher, ticket, vector, true, metrics) ?: Identity.UNKNOWN
            assertEquals(if (enabled) Identity.SELF else Identity.UNKNOWN, label)
            assertFalse(OwnerPolicy.live)
            val attributed = if (OwnerPolicy.live) label else Identity.UNKNOWN
            assertEquals(TurnAction.REPLY, ownerDecision(TurnAction.REPLY, attributed))
            val diagnostic = row(metrics)
            assertEquals(0, diagnostic.getJSONObject("requests").length())
            assertEquals(enabled, diagnostic.has("ownerCheck"))
            if (enabled) {
                val check = diagnostic.getJSONObject("ownerCheck")
                model.add(check.getLong("encodeUs"))
                comparison.add(check.getLong("compareUs"))
            }
        }
        assertEquals(60, calls)
        model.sort()
        comparison.sort()
        println(
            "Synthetic CAM++ only, 30 pairs, encodeUs P50=${model[14]} P95=${model[28]}, compareUs P50=${comparison[14]} P95=${comparison[28]}"
        )
    }
}
