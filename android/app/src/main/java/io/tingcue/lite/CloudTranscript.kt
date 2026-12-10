package io.tingcue.lite

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * A single meeting. Append, close and correction callbacks run on the main thread. Database work
 * shares a serial executor so that a slow correction updates the original row before the archive
 * can read it, including after another meeting has started.
 */
internal class CloudTranscript(
    private val store: Library,
    private val meeting: String,
    private val writes: Executor,
    private val network: Executor,
    private val main: Executor,
    private val transcribe: (ByteArray) -> String,
    private val archive: () -> Unit,
) {
    private var pending = 0
    private var closed = false

    fun append(role: String, draft: String, pcm: ByteArray?, update: (String?) -> Unit) {
        check(!closed)
        var row = 0L // Read and written only on the serial database executor.
        writes.execute { row = store.line(meeting, role, draft) }
        if (pcm == null) return
        pending++
        try {
            network.execute {
                val text =
                    try {
                        transcribe(pcm).trim().takeIf { it.isNotEmpty() }
                    } catch (_: Exception) {
                        null
                    }
                main.execute {
                    if (text != null && text != draft)
                        writes.execute { store.correct(meeting, row, text) }
                    pending--
                    finishIfReady()
                    update(text)
                }
            }
        } catch (_: RejectedExecutionException) {
            pending--
            update(null)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        finishIfReady()
    }

    private fun finishIfReady() {
        if (closed && pending == 0)
            writes.execute {
                store.finish(meeting)
                archive()
            }
    }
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
