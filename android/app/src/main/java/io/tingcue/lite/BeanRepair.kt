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

/** A session lives only inside one explicitly authorized local recording. */
internal class BeanRepair(
    private val monitor: BeanMonitor,
    private val gap: () -> Unit,
    private val write: (ShortArray, Long) -> Unit,
) {
    val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val pending = TreeMap<Int, ShortArray>()
    private val replayIds = mutableSetOf<Int>()
    var cursor = 0
        private set

    var high = 0
        private set

    private var written = 0L
    private var lastAt = 0L
    private var cutoff: Int? = null
    private var finished = false
    var ended = false
        private set

    val started
        get() = high > 0

    // Once the user taps Stop, repair only holes below the last frame already observed.
    fun freeze() {
        cutoff = high
    }

    fun accept(
        id: Int,
        data: ShortArray,
        replay: Boolean,
        at: Long,
        rssi: Int?,
        signalAt: Long,
    ): Boolean {
        if (
            finished ||
                ended ||
                id < cursor ||
                id >= (cutoff ?: Int.MAX_VALUE) ||
                pending.containsKey(id)
        )
            return false
        check(id in 0..1440000 && id <= high + 1500 && data.size == 320) { "beanProtocol" }
        // A replay can arrive before the next live frame after reconnect.
        // Count that new position as initially missing, but never count it twice.
        val missing = (id - high + if (replay) 1 else 0).coerceAtLeast(0)
        high = maxOf(high, id + 1)
        lastAt = at
        monitor.repairFrame(missing, replay, rssi, signalAt, at)
        if (replay) replayIds.add(id)
        pending[id] = data
        drain(high - 200)
        return true
    }

    private fun drain(before: Int) {
        while (cursor < high) {
            val block = pending.remove(cursor)
            if (block == null) {
                if (cursor >= before) break
                val next = minOf(before, pending.firstEntry()?.key ?: high)
                monitor.unrecovered(written, next - cursor)
                gap()
                cursor = next
            } else {
                monitor.level(block)
                write(block, lastAt)
                if (replayIds.remove(cursor)) monitor.repaired(written, cursor)
                written += block.size
                cursor++
            }
        }
    }

    fun end(next: Int) {
        check(cutoff != null && next >= high && next <= 1440001) { "beanProtocol" }
        ended = true
    }

    fun finish() {
        if (finished) return
        finished = true
        try {
            drain(high)
            if (!ended && started) {
                monitor.unrecovered(written, null)
                gap()
            }
        } finally {
            token.fill(0)
            pending.clear()
            replayIds.clear()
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

    init {
        check(code.matches(Regex("[0-9a-fA-F]{32}"))) { "beanPair" }
        check(
            hello.size == 14 && hello[0] >= 0 && hello[12].toInt() == 2 && hello[13].toInt() == 1
        ) {
            "beanFirmware"
        }
        key =
            SecretKeySpec(
                ByteArray(16) { code.substring(2 * it, 2 * it + 2).toInt(16).toByte() },
                "AES",
            )
    }

    fun command(op: Int): ByteArray {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        nonce[0] = (nonce[0].toInt() or 128).toByte()
        val plain =
            ByteBuffer.allocate(25)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put(op.toByte())
                .put(session.token)
                .putInt(tx++)
                .putInt(session.cursor)
                .array()
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(hello)
        return nonce + cipher.doFinal(plain)
    }

    fun receive(packet: ByteArray, at: Long, rssi: Int?, signalAt: Long): Boolean {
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
        if (counter <= rx) return false
        rx = counter
        val id = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).getInt(1)
        return when (plain[0].toInt()) {
            1,
            2 ->
                session.accept(
                    id,
                    BeanStream.decode(plain.copyOfRange(5, 169)),
                    plain[0].toInt() == 2,
                    at,
                    rssi,
                    signalAt,
                )
            3 -> {
                session.end(id)
                true
            }
            else -> error("beanProtocol")
        }
    }
}
