package io.tingcue.lite

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Session-local ordering keeps concurrent ASR and relevance checks away from the live cue path. */
internal class CloudTranscript(
    private val store: Library,
    private val meeting: String,
    private val writes: Executor,
    private val network: Executor,
    private val main: Executor,
    private val transcribe: (ByteArray) -> String,
    private val archive: () -> Unit,
) {
    private class Slot(var commit: (() -> Unit)? = null)

    private val slots = ArrayDeque<Slot>()
    private var closed = false
    private var archived = false

    fun appendRoom(
        draft: String,
        pcm: ByteArray?,
        range: LongRange?,
        classify: (String) -> TurnAction,
        unavailable: (String?) -> Unit,
        resolved: (String, Boolean, TurnAction) -> Unit,
    ) {
        check(!closed)
        val slot = Slot()
        slots.addLast(slot)
        fun resolve(text: String, cloud: Boolean, action: TurnAction) {
            slot.commit = {
                if (action == TurnAction.REPLY || action == TurnAction.NOTE) {
                    writes.execute { store.line(meeting, "room", text, range) }
                }
                resolved(text, cloud, action)
            }
            drain()
        }
        try {
            network.execute {
                val corrected =
                    pcm?.let {
                        try {
                            transcribe(it).trim().takeIf(String::isNotEmpty)
                        } catch (_: Exception) {
                            if (draft.isBlank()) main.execute { unavailable("cloudAsrFailed") }
                            null
                        }
                    }
                val text = BudgetCheck.checked(draft, corrected)
                val action =
                    try {
                        if (isFiller(text)) TurnAction.DROP else classify(text)
                    } catch (e: Exception) {
                        val reason =
                            if (e is java.io.InterruptedIOException) "filterTimeout"
                            else e.message?.takeIf { it in setOf("keyDenied", "balance", "busy") }
                        main.execute { unavailable(reason) }
                        TurnAction.DROP
                    }
                main.execute { resolve(text, corrected != null, action) }
            }
        } catch (_: RejectedExecutionException) {
            unavailable(null)
            resolve(draft, false, TurnAction.DROP)
        }
    }

    fun coach(text: String) {
        writes.execute { store.line(meeting, "coach", text) }
    }

    fun close() {
        closed = true
        drain()
    }

    private fun drain() {
        while (slots.firstOrNull()?.commit != null) slots.removeFirst().commit!!.invoke()
        if (closed && slots.isEmpty() && !archived) {
            archived = true
            writes.execute {
                store.finish(meeting)
                archive()
            }
        }
    }
}

private val filler = Regex("""(?:嗯|呃|额|唔|啊|哦|唉|um|uh|erm|hmm|mhm)+""")

internal fun isFiller(text: String): Boolean {
    val words = text.filter { it.isLetterOrDigit() }.lowercase()
    return words.isEmpty() || filler.matches(words)
}

internal fun pcmWave(data: ByteArray): ByteArray =
    ByteBuffer.allocate(44 + data.size)
        .order(ByteOrder.LITTLE_ENDIAN)
        .apply {
            put("RIFF".toByteArray())
            putInt(data.size + 36)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(16000)
            putInt(32000)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(data.size)
            put(data)
        }
        .array()
