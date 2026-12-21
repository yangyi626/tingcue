// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor

/**
 * One tentative ASR per utterance. Only the decoder owns the pending ticket. Network workers cannot
 * publish text, update the library or request a cue before finalization.
 */
internal class EarlyTranscript(
    private val network: Executor,
    private val transcribe: (ByteArray, Generation) -> String,
) {
    internal val load = TranscriptLoad.current(network)
    private var pending: Ticket? = null
    private var skipTurns = 0

    enum class Discard {
        SPEECH,
        SIGNAL_CHANGE,
        CUT,
    }

    class Ticket(
        private val network: Executor,
        val samples: Int,
        val accelerated: Boolean = false,
        val shortDigital: Boolean = false,
        val beforeVadRelease: Boolean = false,
    ) : Runnable {
        var sparseSamples = 0
            private set

        private var pulseFrames = 0
        private var lastWasPulse = false
        private var requireZero = false

        // An ordinary upload can be in flight when a converter emits one
        // burst split across two reads. Only extend the original 8-sample
        // allowance between verified blocks of digital silence.
        fun keepSparseTail(block: ShortArray, previousZeros: Int): Boolean {
            if (
                token.cancelled ||
                    shortDigital ||
                    accelerated ||
                    block.size != 640 ||
                    (previousZeros < 640 && !lastWasPulse)
            )
                return false
            var ticks = 0
            for (v in block) {
                if (v.toInt() == 0) continue
                ticks++
                if (v.toInt() !in -2..2 || ticks > 16) return false
            }
            if (ticks == 0) return false
            val extended = requireZero || lastWasPulse || sparseSamples + ticks > 8
            if (extended && pulseFrames >= 2) return false
            pulseFrames++
            sparseSamples += ticks
            lastWasPulse = true
            requireZero = extended
            return true
        }

        fun confirmTail(zeroTail: Int) {
            lastWasPulse = false
            if (requireZero && zeroTail < 640) discard(Discard.SIGNAL_CHANGE)
            requireZero = false
        }

        var reason: Discard? = null
            private set

        fun discard(cause: Discard) {
            if (reason != null) return
            reason = cause
            cancel()
        }

        val token = Generation()
        val queued = SystemClock.elapsedRealtime()
        @Volatile var started: Long? = null
        @Volatile var completed: Long? = null
        lateinit var job: FutureTask<String>
        private var waveform: ByteArray? = null
        private var claimed = false
        private var waiting: TranscriptWork? = null

        // One decoder ticket can authorize at most one final turn. Do not deduplicate by
        // wording or live turn number: a stop snapshot may contain several real segments.
        @Synchronized
        fun claim(): Boolean {
            if (claimed) return false
            claimed = true
            return true
        }

        // asrInput normalizes leading silence. The final stop may also have zero
        // trailing padding, so compare up to and including the last nonzero sample.
        private fun fingerprint(audio: ByteArray): ByteArray {
            var end = audio.size
            while (end >= 2 && audio[end - 1] == 0.toByte() && audio[end - 2] == 0.toByte()) end -=
                2
            return MessageDigest.getInstance("SHA-256").apply { update(audio, 0, end) }.digest()
        }

        fun start(audio: ByteArray): Boolean {
            // Network thread only. Never keep a second PCM buffer or persist a fingerprint.
            val digest = fingerprint(audio)
            synchronized(this) {
                val attached = waiting
                waiting = null
                if (token.cancelled || attached?.watch(TurnStage.ASR, token) == false) return false
                waveform = digest
                started = SystemClock.elapsedRealtime()
                return true
            }
        }

        // A cancellation can race the receipt. Missing transport evidence does not prove
        // the upload was unsent. A new waveform, even one quiet sample, is a new revision.
        fun ambiguousReplay(audio: ByteArray): Boolean =
            token.cancelled &&
                started != null &&
                completed == null &&
                MessageDigest.isEqual(waveform, fingerprint(audio))

        // The final segment can arrive while this upload is still queued or running.
        // Let the worker finish that turn instead of blocking a second ASR worker on get().
        private var continuation: Runnable? = null

        enum class Dispatch {
            ATTACHED,
            SCREEN,
            UPLOAD,
        }

        private var finished: Dispatch? = null

        @Synchronized
        fun dispatch(
            next: Runnable,
            work: TranscriptWork? = null,
            uploads: TranscriptQueue? = null,
        ): Dispatch {
            finished?.let {
                return it
            }
            check(continuation == null)
            if (work != null) {
                // Hold the same lock as start(): queued time must never use up the
                // upload budget, even when the decoder confirms before admission.
                val pool = if (started == null) network as? ThreadPoolExecutor else null
                if (pool != null && uploads != null) {
                    waiting = work
                    uploads.watchQueue(pool, work, this)
                } else work.watch(TurnStage.ASR, token)
            }
            continuation = next
            return Dispatch.ATTACHED
        }

        override fun run() {
            job.run()
            // Decide off the UI thread. Failed uploads may need a retry, and disputed
            // amounts must still use the original PCM on the ASR pool.
            val ready =
                try {
                    // An ambiguous bare amount is redacted locally. Only a real
                    // verification request needs another upload worker.
                    !BudgetCheck.requiresSecondPass(result().trim())
                } catch (_: Exception) {
                    false
                }
            val next =
                synchronized(this) {
                    finished = if (ready) Dispatch.SCREEN else Dispatch.UPLOAD
                    continuation.also { continuation = null }
                }
            next?.run()
        }

        fun cancel() {
            synchronized(this) { token.cancel() }
            if (job.cancel(true)) (network as? ThreadPoolExecutor)?.remove(this)
        }

        fun expire() {
            synchronized(this) {
                waiting = null
                continuation = null
            }
            token.cancel()
            if (job.cancel(true)) (network as? ThreadPoolExecutor)?.remove(this)
        }

        fun canRetry(error: Exception, now: Long = SystemClock.elapsedRealtime()): Boolean =
            !token.cancelled &&
                now - queued in 0L..1200L &&
                (error is AsrDurationMismatch || token.timing.disconnectedBeforeUpload(error))

        fun result(): String =
            try {
                job.get()
            } catch (e: ExecutionException) {
                throw (e.cause as? Exception ?: e)
            }
    }

    fun frame(
        silence: Int,
        age: Int,
        quiet: Boolean,
        settled: Boolean = false,
        zeroTail: Int = 0,
        previousZeros: Int = 0,
        raw: ShortArray? = null,
        snapshot: () -> ByteArray,
    ) {
        if (skipTurns > 0) return
        // The VAD can remain latched after the raw stream goes completely
        // silent. Only overlap the upload, never change the endpoint. Require
        // three consecutive exact-zero frames after at least two seconds.
        val held =
            pending == null &&
                silence == 0 &&
                quiet &&
                settled &&
                zeroTail == 1920 &&
                raw?.size == 640 &&
                raw.all { it.toInt() == 0 } &&
                previousZeros == 1280 &&
                age - zeroTail >= 2 * recordingRate &&
                age < 320000
        pending
            ?.takeIf { it.beforeVadRelease }
            ?.let { ticket ->
                // Even a single quiet sample, including a low-level converter
                // pulse, requires the ordinary full-utterance path.
                if (!quiet || previousZeros < 1920 || zeroTail <= previousZeros)
                    ticket.discard(if (silence == 0) Discard.SPEECH else Discard.SIGNAL_CHANGE)
                return
            }
        if (
            silence > 0 &&
                !quiet &&
                raw != null &&
                pending?.keepSparseTail(raw, previousZeros) == true
        )
            return
        if (silence > 0) pending?.confirmTail(zeroTail)
        // A faster request must retain the stricter signal check to the very
        // end. Never downgrade to the ordinary hum tolerance halfway through.
        if (
            !quiet ||
                (silence == 0 && !held) ||
                (pending?.accelerated == true && !settled) ||
                (pending?.shortDigital == true && zeroTail < 120 * 16)
        ) {
            pending?.discard(if (silence == 0) Discard.SPEECH else Discard.SIGNAL_CHANGE)
            return
        }
        // For a brief question, only speculate after a long enough voiced
        // span and a truly digital tail. Never launch a late, low-benefit
        // request or rely on steady hum for these short turns.
        val span = age - silence
        val brief = span < 2 * recordingRate
        // Require 280 ms of continuous digital silence (including VAD hangover)
        // before letting a short turn overlap another 40–80 ms
        // of the 400 ms endpoint. Keep the usual window for less certain tails.
        val digitalPause =
            brief &&
                settled &&
                silence in 1920..2560 &&
                previousZeros >= 240 * 16 &&
                zeroTail == previousZeros + 640 &&
                raw?.size == 640 &&
                raw.all { it.toInt() == 0 }
        if (
            pending != null ||
                (brief &&
                    (span < 960 * 16 ||
                        (!digitalPause && silence !in 200 * 16..240 * 16) ||
                        zeroTail < 120 * 16)) ||
                (!settled && silence < 1920) ||
                silence >= 6400
        )
            return
        // Leave queue slots for finalized speech during sustained congestion.
        if (load?.route?.holding() == true || load?.behind(SystemClock.elapsedRealtime()) == true)
            return
        if (
            network is ThreadPoolExecutor &&
                network.queue.remainingCapacity() <= 1 &&
                network.activeCount >= network.maximumPoolSize
        )
            return
        val pcm = asrInput(snapshot())
        val ticket =
            Ticket(
                network,
                pcm.size / 2,
                accelerated = settled && silence < 2560,
                shortDigital = brief,
                beforeVadRelease = held,
            )
        ticket.job = FutureTask {
            if (!ticket.start(pcm)) return@FutureTask ""
            transcribe(pcm, ticket.token).also { ticket.completed = SystemClock.elapsedRealtime() }
        }
        try {
            network.execute(ticket)
            pending = ticket
        } catch (_: RejectedExecutionException) {
            // No speculative capacity. The final utterance still uses the normal ASR path.
        }
    }

    fun take(continued: Boolean): Ticket? {
        val ticket = pending
        pending = null
        if (continued) ticket?.discard(Discard.CUT)
        else ticket?.confirmTail(0) // Stop without a trailing full zero block.
        // A noise gate that briefly emits digital zero can trigger two paid
        // requests per turn. Back off for three full turns, then probe again.
        if (ticket?.token?.cancelled == true && ticket.started != null) skipTurns = 3
        else if (skipTurns > 0) skipTurns--
        return ticket
    }
}
