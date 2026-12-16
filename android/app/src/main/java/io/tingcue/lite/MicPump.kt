// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioRecord
import android.os.SystemClock

/**
 * A 40 ms decoder block may take several nonblocking reads. Empty reads have no audio duration.
 * Never pad a stall with zeros or concatenate speech across a reopen.
 */
internal class MicPump(
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val stagedSamples: () -> Int = { 0 },
) {
    fun run(
        stopped: () -> Boolean,
        read: (ShortArray, Int) -> Int,
        restricted: () -> Boolean,
        emit: (ShortArray, Int, Long) -> Boolean,
        cut: () -> Unit,
        reopen: (InputRecovery) -> Unit,
    ) {
        var recovered = false
        var healthySamples = 0
        var block = ShortArray(640)
        var used = 0
        var lastSample = now()
        fun flush(): Boolean {
            if (used == 0) return false
            val reset = emit(block, used, lastSample)
            block = ShortArray(640)
            used = 0
            return reset
        }
        fun poll(target: ShortArray, offset: Int): Int =
            try {
                read(target, offset)
            } catch (failure: RuntimeException) {
                // Some compatibility drivers throw on an asynchronous stop. These samples
                // were returned by a previous successful read and still belong to the writer.
                if (failure is IllegalStateException) AudioRecord.ERROR
                else {
                    flush()
                    if (!stopped()) cut()
                    throw failure
                }
            }
        while (true) {
            // One nonblocking read, never a loop waiting for more audio after stop.
            // A delayed reader can have more than one block queued in AudioRecord.
            if (stopped()) {
                // A previous zero-run probe has already removed its samples from
                // the driver. Leave room for those AND the full hardware ring.
                val snapshot = ShortArray(bufferSamples + stagedSamples())
                val size = poll(snapshot, 0)
                check(size <= snapshot.size)
                val at = now()
                var i = 0
                while (i < size) {
                    val count = minOf(size - i, block.size - used)
                    snapshot.copyInto(block, used, i, i + count)
                    i += count
                    used += count
                    // This is read completion time, not a reconstructed hardware
                    // clock. Backdating the batch would hide the stall in diagnostics.
                    lastSample = at
                    if (used == block.size) flush()
                }
                break
            }
            val n = poll(block, used)
            val at = now()
            if (n > 0) {
                check(n <= block.size - used)
                lastSample = at
                used += n
                if (used < block.size) continue
                val silenceRestart = flush()
                if (stopped()) continue
                if (!silenceRestart) {
                    if (recovered) {
                        healthySamples += block.size
                        if (healthySamples >= recordingRate) recovered = false
                    }
                    continue
                }
                cut()
                if (stopped()) continue
                reopen(InputRecovery.DIGITAL_SILENCE)
                lastSample = now()
                continue
            }

            // Stop can race an empty poll too. Take the same one-shot tail snapshot
            // as a stop between polls, without waiting or reopening a failed recorder.
            if (stopped() && n == 0) continue
            if (stopped()) break
            if (n == 0 && at - lastSample < stallMs) {
                // Poll near the next block boundary, with a shorter wait for a nearly full block.
                try {
                    sleep(((block.size - used) / 16L).coerceIn(4L, 20L))
                } catch (e: InterruptedException) {
                    flush()
                    if (!stopped()) cut()
                    throw e
                }
                continue
            }

            flush()
            cut()
            if (stopped()) break
            val reason =
                when (n) {
                    0 -> InputRecovery.NO_FRAMES
                    AudioRecord.ERROR_DEAD_OBJECT -> InputRecovery.DEAD_OBJECT
                    AudioRecord.ERROR -> InputRecovery.READ_ERROR
                    else -> error("micDenied")
                }
            // Don't fight Android's privacy switch or loop on a broken driver. A full second
            // of received samples is required before another automatic recovery.
            if (recovered || restricted()) error(if (n == 0) "micStalled" else "micDenied")
            recovered = true
            healthySamples = 0
            reopen(reason)
            lastSample = now()
        }
        flush()
    }

    companion object {
        const val bufferSamples = 4 * recordingRate
        const val stallMs = 2500L
    }
}

/**
 * A single nonblocking read before a digital-silence restart. Hand everything back through the
 * usual reader, including short reads and error codes. A stop snapshot can include both the staged
 * samples and newer input.
 */
internal class QueuedInput(private val source: (ShortArray, Int) -> Int) {
    private val samples by lazy(LazyThreadSafetyMode.NONE) { ShortArray(MicPump.bufferSamples) }
    private var next = 0
    private var end = 0

    fun stagedSamples() = (end - next).coerceAtLeast(0)

    private var checkedStart = -1L
    private var denied: SecurityException? = null

    fun checkQueue(zeroStart: Long, count: (Int) -> Unit): Boolean {
        if (next != end) return true
        // A driver that continuously buffers zeros must still recover.
        if (checkedStart == zeroStart) return false
        checkedStart = zeroStart
        next = 0
        end =
            try {
                source(samples, 0)
            } catch (_: IllegalStateException) {
                // Return the error on the next poll, after the frame triggering the probe.
                AudioRecord.ERROR
            } catch (e: SecurityException) {
                // Publish the read which triggered the probe before reporting revocation.
                // Never reopen or read again on this path.
                denied = e
                return true
            }
        check(end <= samples.size)
        if (end > 0) count(end)
        return end != 0
    }

    fun read(target: ShortArray, offset: Int): Int {
        denied?.let { throw it }
        if (next == end) return source(target, offset)
        if (end < 0) {
            val error = end
            end = 0
            return error
        }
        val n = minOf(end - next, target.size - offset)
        samples.copyInto(target, offset, next, next + n)
        next += n
        if (target.size >= MicPump.bufferSamples && offset + n < target.size) {
            // Stop already requested. Preserve staged data even if the HAL
            // declines a last read after an asynchronous stop.
            val extra =
                try {
                    source(target, offset + n).coerceAtLeast(0)
                } catch (_: IllegalStateException) {
                    0
                } catch (_: SecurityException) {
                    // Stop was already requested. Only return samples read before revocation.
                    0
                }
            return n + extra
        }
        return n
    }
}
