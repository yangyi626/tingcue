// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One window per meeting. A serialized writer calls pause BEFORE a transaction, then
 * resume with its committed epoch (original epoch on confirmed rollback). Publication uses identity,
 * so even a delayed worker with a matching epoch cannot republish after an ABA switch.
 */
internal class RecallWindow(private val onInvalidate: () -> Unit = {}) {
    internal class Ticket(val scope: ProjectScope, val epoch: Long)

    internal class Pause internal constructor(internal val previous: Ticket)

    private class State(
        val ticket: Ticket,
        val index: RecallIndex? = null,
        val pause: Pause? = null,
    )

    private val state = AtomicReference<State?>()

    fun stop() {
        val old = state.getAndSet(null) ?: return
        old.index?.revoke()
        onInvalidate()
    }

    fun reset(scope: ProjectScope, epoch: Long): Ticket {
        val ticket = Ticket(scope, epoch)
        val old = state.getAndSet(State(ticket))
        old?.index?.revoke()
        if (old != null) onInvalidate()
        return ticket
    }

    /** Control/writer thread only. Notification is for active cancellation and cache eviction. */
    fun pause(): Pause? {
        while (true) {
            val old = state.get() ?: return null
            if (old.pause != null) return null
            val paused = Pause(old.ticket)
            if (state.compareAndSet(old, State(old.ticket, pause = paused))) {
                old.index?.revoke()
                onInvalidate()
                return paused
            }
        }
    }

    /** Null/uncertain storage outcomes stay paused. Even rollback needs a fresh snapshot. */
    fun resume(paused: Pause, committedEpoch: Long?): Ticket? {
        val old = state.get() ?: return null
        if (old.pause !== paused || committedEpoch == null ||
            committedEpoch < paused.previous.epoch) return null
        val fresh = Ticket(paused.previous.scope, committedEpoch)
        return fresh.takeIf { state.compareAndSet(old, State(fresh)) }
    }

    fun publish(ticket: Ticket, index: RecallIndex, nowMs: Long): Boolean {
        val old = state.get() ?: return false
        if (old.pause != null || old.ticket !== ticket || old.index != null || !index.valid(nowMs) ||
            index.snapshot.scope != ticket.scope || index.snapshot.epoch != ticket.epoch) return false
        return state.compareAndSet(old, State(ticket, index))
    }

    /** Control thread, once per new turn. Retries and warm clips retain their original turn. */
    fun begin(endedAt: Long, nowMs: Long): RecallTurn? {
        val old = state.get() ?: return null
        val index = old.index ?: return null
        val next = State(old.ticket, index)
        if (!state.compareAndSet(old, next) || !index.valid(nowMs) || endedAt < 0 ||
            index.snapshot.evidence.isEmpty()) return null
        return RecallTurn(index, endedAt) { state.get() === next }
    }
}

/** Capture at request creation, never reacquire inside a callback. Does not grant floor approval. */
internal class RecallTurn(
    val index: RecallIndex,
    private val endedAt: Long, // elapsedRealtime, not epoch time
    private val ownsTurn: () -> Boolean,
) {
    private val started = AtomicBoolean()

    // Read-only audio poll. An on-time start may finish after 2s, subject to revocation.
    fun current(nowMs: Long) = index.valid(nowMs) && ownsTurn()

    fun canSubmit(nowMs: Long, elapsedMs: Long) =
        elapsedMs >= endedAt && elapsedMs - endedAt <= 2000L && current(nowMs)

    // Only at the final output boundary, shared by prepared, pending and freshly rendered audio.
    fun claimPlayback(nowMs: Long, elapsedMs: Long) =
        canSubmit(nowMs, elapsedMs) && started.compareAndSet(false, true) && current(nowMs)
}
