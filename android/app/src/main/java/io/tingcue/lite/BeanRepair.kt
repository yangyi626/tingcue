// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.TreeMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Only the newest original notification can advance the decoder clock. */
internal class BeanLive(
    private val cut: () -> Unit,
    private val stopped: () -> Boolean = { false },
    private val emit: (ShortArray, Long) -> Unit,
) {
    private var next = 0
    private var samples = 0

    fun push(id: Int, pcm: ShortArray, at: Long): Int? {
        if (stopped()) return null
        check(id >= next)
        if (id != next) cut()
        next = id + 1
        val start = samples
        samples += pcm.size
        emit(pcm, at)
        return start
    }
}

/** One token per explicitly retained recording. Only the receiver thread mutates the window. */
internal class BeanRepair(
    private val monitor: BeanMonitor,
    private val gap: () -> Unit,
    private val index: BeanIndex? = null,
    private val live: BeanLive? = null,
    private val write: (ShortArray, Long) -> Unit,
) {
    private data class Block(val pcm: ShortArray, val restored: Boolean, val transcript: Int?)

    init {
        index?.bind()
    }

    val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val pending = TreeMap<Int, Block>()
    var cursor = 0
        private set

    var high = 0
        private set

    private var written = 0
    private var lastAt = 0L
    private var cutoff: Int? = null
    private var finished = false
    private var lastValid = 0
    private var confirmedEnd = false
    private var prefix: ShortArray? = null
    private var prefixId = -1
    private var prefixAt = 0L
    var ended = false
        private set

    val started
        get() = high > 0 || prefix != null

    val revoked
        get() = index?.revoked == true

    // Lower 21 bits request a range. Lack of durable progress never implies permission
    // to discard data. Omit the optional ACK when the distance cannot be represented.
    fun progress(extended: Boolean): Int {
        if (!extended || index == null) return cursor
        val ack = index.durable
        val lag = cursor - ack + 1
        return if (ack > 0 && lag in 1..2047) cursor or (lag shl 21) else cursor
    }

    // Speculative prefixes are replaced by full frames during capture. Only one
    // prefix observed before local stop may survive, exclusively in the archive.
    fun prefix(id: Int, pcm: ShortArray, at: Long): Boolean {
        if (finished || revoked || cutoff != null || id < high || id <= prefixId) return false
        check(id in 0 until 1440000 && id <= high + 1500 && pcm.size in 1..319) { "beanProtocol" }
        prefix = pcm
        prefixAt = at
        prefixId = id
        return true
    }

    fun freeze() {
        if (cutoff != null) return
        if (prefix != null) {
            monitor.repairFrame(prefixId - high, false, null, 0, prefixAt)
            high = prefixId
        }
        cutoff = high
    }

    fun accept(
        id: Int,
        data: ShortArray,
        replay: Boolean,
        at: Long,
        rssi: Int?,
        signalAt: Long,
        stale: Boolean = false,
    ): Boolean {
        if (finished || revoked || ended || id < cursor || id >= (cutoff ?: Int.MAX_VALUE))
            return false
        pending[id]?.let {
            check(it.pcm.contentEquals(data)) { "beanProtocol" }
            return false
        }
        check(id in 0 until 1440000 && id <= high + 1500 && data.size in 1..320) { "beanProtocol" }
        val advances = id >= high
        check(if (advances) high == 0 || lastValid == 320 else data.size == 320) { "beanProtocol" }
        val restored = replay || !advances || stale || cutoff != null || id < prefixId
        if (id >= prefixId) prefix = null
        val missing = if (advances) id - high + (if (restored) 1 else 0) else 0
        if (advances) {
            high = id + 1
            lastValid = data.size
        }
        lastAt = at
        monitor.repairFrame(missing, restored, rssi, signalAt, at)
        val transcript = if (!restored) live?.push(id, data, at) else null
        pending[id] = Block(data, restored, transcript)
        drain(high - 200)
        return true
    }

    private fun drain(before: Int) {
        while (cursor < high && !revoked) {
            val block = pending.remove(cursor)
            if (block == null) {
                if (cursor >= before) break
                val next = minOf(before, pending.firstEntry()?.key ?: high)
                monitor.unrecovered(written.toLong(), next - cursor)
                gap()
                cursor = next
            } else {
                val pcm = block.pcm
                index?.offer(
                    BeanSpan(cursor * 320, written, block.transcript, pcm.size, block.restored)
                )
                monitor.level(pcm)
                write(pcm, lastAt)
                if (block.restored) monitor.repaired(written.toLong(), cursor, pcm.size)
                written += pcm.size
                cursor++
            }
        }
    }

    fun end(next: Int, valid: Int = if (next == 0) 0 else 320) {
        check(
            cutoff != null &&
                next in high..1440000 &&
                (if (next == 0) valid == 0 else valid in 1..320)
        ) {
            "beanProtocol"
        }
        val tail = prefix
        if (tail == null) {
            check(next != high || lastValid == valid) { "beanProtocol" }
            confirmedEnd = next == high
        } else {
            check(next > high && (next != high + 1 || valid >= tail.size)) { "beanProtocol" }
            confirmedEnd = next == high + 1 && valid == tail.size
        }
        ended = true
    }

    fun finish() {
        if (finished) return
        finished = true
        try {
            if (!revoked) freeze()
            drain(high)
            if (!revoked)
                prefix?.let {
                    index?.offer(BeanSpan(prefixId * 320, written, null, it.size, false))
                    monitor.level(it)
                    write(it, prefixAt)
                    written += it.size
                }
            if (!revoked && !confirmedEnd && started) {
                monitor.unrecovered(written.toLong(), null)
                gap()
            }
        } finally {
            token.fill(0)
            pending.clear()
            prefix = null
        }
    }
}

/** New challenge and transport counters on each connection; never replay old commands. */
internal class BeanRepairChannel(
    code: String,
    private val hello: ByteArray,
    private val session: BeanRepair,
) {
    private val key: SecretKeySpec
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val random = SecureRandom()
    private var tx = 0
    private var rx = -1
    // Two notifications per frame plus slack. An authenticated, unseen older
    // counter may fill an existing hole once, never advance either clock.
    private val seen = IntArray(512) { -1 }

    init {
        check(code.matches(Regex("[0-9a-fA-F]{32}"))) { "beanPair" }
        check(
            hello.size == 14 &&
                hello[0] >= 0 &&
                hello[12].toInt() == 2 &&
                hello[13].toInt() in setOf(1, 3)
        ) {
            "beanFirmware"
        }
        key =
            SecretKeySpec(
                ByteArray(16) { code.substring(2 * it, 2 * it + 2).toInt(16).toByte() },
                "AES",
            )
    }

    val retryStop
        get() = hello[13].toInt() == 3

    fun command(op: Int): ByteArray {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        nonce[0] = (nonce[0].toInt() or 128).toByte()
        val plain =
            ByteBuffer.allocate(25)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put(op.toByte())
                .put(session.token)
                .putInt(tx++)
                .putInt(session.progress(hello[13].toInt() == 3))
                .array()
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(hello)
        return nonce + cipher.doFinal(plain)
    }

    fun receive(
        packet: ByteArray,
        at: Long,
        rssi: Int?,
        signalAt: Long,
        stale: Boolean = false,
    ): Boolean {
        check(packet.size == 189) { "beanProtocol" }
        val nonce = hello.copyOf(12)
        for (i in 0..3) nonce[i + 8] = (nonce[i + 8].toInt() xor packet[i].toInt()).toByte()
        val plain =
            try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
                cipher.updateAAD(hello)
                cipher.updateAAD(session.token)
                cipher.doFinal(packet, 4, 185)
            } catch (_: GeneralSecurityException) {
                error("beanPair")
            }
        val counter = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).int
        if (counter < 0 || counter <= rx - seen.size) return false
        val slot = counter % seen.size
        if (seen[slot] == counter) return false
        seen[slot] = counter
        val reordered = counter < rx
        rx = maxOf(rx, counter)
        val payload = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        val id = payload.getInt(1)
        val extended = hello[13].toInt() == 3
        val kind = plain[0].toInt()
        if (reordered && (kind !in 1..2 || id !in session.cursor until session.high)) return false
        return when (kind) {
            1,
            2 -> {
                val short = id ushr 21
                check(short == 0 || (extended && kind == 2 && short in 1..319)) { "beanProtocol" }
                val pcm = BeanStream.decode(plain.copyOfRange(5, 169))
                session.accept(
                    id and 0x1fffff,
                    if (short == 0) pcm else pcm.copyOf(short),
                    kind == 2,
                    at,
                    rssi,
                    signalAt,
                    stale,
                )
            }
            4 -> {
                val valid = id ushr 21
                check(extended && valid in 1..319) { "beanProtocol" }
                val pcm = BeanStream.decode(plain.copyOfRange(5, 169))
                session.prefix(id and 0x1fffff, pcm.copyOf(valid), at)
            }
            3 -> {
                if (extended) session.end(id, payload.getInt(5)) else session.end(id)
                true
            }
            else -> error("beanProtocol")
        }
    }
}
