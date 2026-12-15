// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Dedicated emulator only. Expose coarse block energy, never the PCM or an API credential. */
class IngressTest {
    @Test
    fun injectedSignal() {
        val ins = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("ingress") == "synthetic")
        val ctx = ins.targetContext
        val ready = File(ctx.cacheDir, "qa-mic-ready")
        val done = File(ctx.cacheDir, "qa-injection-done")
        val activity =
            ins.startActivitySync(
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        val blocks = mutableListOf<List<Long>>()
        val texture = mutableListOf<List<Int>>()
        val clips = mutableListOf<org.json.JSONObject>()
        val restarts = mutableListOf<Long>()
        val gaps = mutableListOf<Long>()
        val stopWithBacklog = InstrumentationRegistry.getArguments().getString("backlog") == "true"
        var atStop: Long? = null
        var acknowledged = -1L
        var start = 0L
        var readyAt = 0L
        var readyCalls = 0
        var firstFrameReady = false
        lateinit var capture: Capture
        var count = 0L
        var earlyPcm = byteArrayOf()
        var submittedAt = 0L
        val early =
            EarlyTranscript(java.util.concurrent.Executor { it.run() }) { pcm, _ ->
                earlyPcm = pcm
                submittedAt = SystemClock.elapsedRealtime()
                "offline"
            }
        val events =
            object : CaptureEvents {
                override fun ready() {
                    readyCalls++
                    firstFrameReady = !capture.health.metrics().isNull("firstFrameMs")
                    readyAt = count / 16
                    ready.writeText("ready")
                }

                override fun inputReopened(
                    reason: InputRecovery,
                    samplesRead: Long,
                    silentSamples: Long,
                ) {
                    restarts.add(samplesRead / 16)
                }

                override fun decoderGap(start: Long, count: Long) {
                    gaps.add(start / 16)
                }

                override fun onset() {}

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    val ticket = early.take(continued)
                    val tentative = ticket != null && !ticket.token.cancelled
                    val sent = if (tentative) earlyPcm else asrInput(pcm)
                    val size = sent.size
                    // Map the normalized upload back to the microphone timeline.
                    // Ignore only the synthetic digital padding at its end.
                    var left = 0
                    while (
                        left < pcm.size && pcm[left].toInt() == 0 && pcm[left + 1].toInt() == 0
                    ) left += 2
                    var right = size
                    while (
                        right > 0 && sent[right - 1].toInt() == 0 && sent[right - 2].toInt() == 0
                    ) right -= 2
                    check(left + right <= pcm.size)
                    assertArrayEquals(pcm.copyOfRange(left, left + right), sent.copyOf(right))
                    earlyPcm = byteArrayOf()
                    clips.add(
                        obj(
                            "from" to range.first / 16,
                            "until" to (range.last + 1) / 16,
                            "uploadMs" to size / 32,
                            "abruptTail" to abruptAudioTail(pcm),
                            "digitalBreaks" to DigitalBreaks.damaged(pcm),
                            "sentFrom" to (range.first + left / 2) / 16,
                            "sentUntil" to (range.first + (left + right) / 2) / 16,
                            "early" to tentative,
                            "accelerated" to ticket?.accelerated,
                            "shortDigital" to ticket?.shortDigital,
                            "sparseTailSamples" to ticket?.sparseSamples,
                            "earlyStartMs" to if (ticket != null) submittedAt - end else null,
                            "submittedAtMs" to if (ticket != null) submittedAt - start else null,
                            "discarded" to (ticket?.token?.cancelled == true),
                            "discardReason" to ticket?.reason?.name,
                            "endpointMs" to SystemClock.elapsedRealtime() - end,
                        )
                    )
                }
            }
        capture =
            Capture(ctx, events) { block, n ->
                if (start == 0L) start = SystemClock.elapsedRealtime()
                val ms = SystemClock.elapsedRealtime() - start
                var sum = 0L
                for (i in 0 until n) sum += block[i].toLong() * block[i]
                blocks.add(
                    listOf(
                        count / 16,
                        ms,
                        kotlin.math.sqrt(sum.toDouble() / n).toLong(),
                        n.toLong(),
                    )
                )
                // Aggregate only. Compare resampling artifacts with sustained changes.
                var changes = 0
                var peak = 0
                var maxChange = 0
                var zeroRun = 0
                var longestZero = 0
                var nonzero = 0
                var first = -1
                var last = -1
                var delta = 0L
                for (i in 0 until n) {
                    if (block[i].toInt() != 0) nonzero++
                    peak = maxOf(peak, kotlin.math.abs(block[i].toInt()))
                    zeroRun = if (block[i].toInt() == 0) zeroRun + 1 else 0
                    longestZero = maxOf(longestZero, zeroRun)
                    if (i < 2) continue
                    val slope = block[i] - block[i - 1]
                    delta += slope.toLong() * slope
                    val change = kotlin.math.abs(slope - (block[i - 1] - block[i - 2]))
                    if (change > 24) {
                        changes++
                        if (first < 0) first = i
                        last = i
                    }
                    maxChange = maxOf(change, maxChange)
                }
                texture.add(
                    listOf(
                        peak,
                        changes,
                        maxChange,
                        longestZero,
                        if (first < 0) 0 else last - first + 1,
                        kotlin.math.sqrt(delta.toDouble() / maxOf(1, n - 2)).times(1000).toInt(),
                        nonzero,
                    )
                )
                count += n
                if (acknowledged < 0 && done.isFile) acknowledged = ms
                if (
                    atStop == null &&
                        ((acknowledged >= 0 &&
                            ms - acknowledged >= (if (stopWithBacklog) 900 else 1200)) ||
                            ms >= 90000)
                ) {
                    // Block this reader, not the virtual audio device. Data arriving
                    // while blocked must still reach the writer in the last read.
                    if (stopWithBacklog) SystemClock.sleep(320)
                    atStop = count
                    capture.stop()
                }
            }
        capture.earlyTranscript = early
        try {
            capture.run()
            File(ctx.cacheDir, "qa-ingress.json")
                .writeText(
                    obj(
                            "blocks" to org.json.JSONArray(blocks),
                            "texture" to org.json.JSONArray(texture),
                            "clips" to jsonList(clips),
                            "restartsMs" to org.json.JSONArray(restarts),
                            "decoderGapsMs" to org.json.JSONArray(gaps),
                            "ackMs" to acknowledged,
                            "stopBacklog" to stopWithBacklog,
                            "drainedSamples" to atStop?.let { count - it },
                            "readyMs" to readyAt,
                            "firstFrameReady" to firstFrameReady,
                            "readyCalls" to readyCalls,
                            "health" to capture.health.metrics(),
                        )
                        .toString()
                )
            assertEquals(1, readyCalls)
            assertTrue(firstFrameReady)
            assertTrue(acknowledged >= 0)
            if (stopWithBacklog)
                assertTrue("No buffered frames at stop", count - checkNotNull(atStop) > 640)
            assertTrue(gaps.isEmpty())
            assertTrue(clips.isNotEmpty())
        } finally {
            ready.delete()
            done.delete()
            ins.runOnMainSync { activity.finish() }
        }
    }
}
