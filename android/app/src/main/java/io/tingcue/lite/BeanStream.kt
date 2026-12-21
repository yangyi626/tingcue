// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Paired board protocol v1. Radio frames are 20 ms, decoder blocks are 40 ms. */
internal class BeanStream(code: String, challenge: ByteArray, test: Boolean = false) {
    private val hello = challenge.copyOf()
    private val key: SecretKeySpec
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    var missing = 0L
        private set

    private var expected = 0L
    private var pending: ShortArray? = null
    private var lastAt = 0L

    init {
        check(code.matches(Regex("[0-9a-fA-F]{32}"))) { "beanPair" }
        check(hello.size == 14 && hello[0] >= 0 && hello[12].toInt() == 1) { "beanProtocol" }
        check(hello[13].toInt() in 0..1 && (test || hello[13].toInt() == 1)) { "beanMode" }
        if (test) hello[13] = 0
        key =
            SecretKeySpec(
                ByteArray(16) { code.substring(2 * it, 2 * it + 2).toInt(16).toByte() },
                "AES",
            )
    }

    fun start(): ByteArray {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        nonce[0] = (nonce[0].toInt() or 128).toByte()
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(hello)
        return nonce + cipher.doFinal() + hello[13]
    }

    fun accept(
        packet: ByteArray,
        at: Long,
        gap: () -> Unit,
        emit: (ShortArray, Long) -> Unit,
    ): Boolean {
        check(packet.size == 184) { "beanProtocol" }
        val nonce = hello.copyOf(12)
        var sequence = 0L
        for (i in 0..3) {
            nonce[8 + i] = (nonce[8 + i].toInt() xor packet[i].toInt()).toByte()
            sequence = sequence or ((packet[i].toLong() and 255) shl (8 * i))
        }
        val plain =
            try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
                cipher.updateAAD(hello)
                cipher.doFinal(packet, 4, 180)
            } catch (_: GeneralSecurityException) {
                error("beanPair")
            }
        if (sequence < expected) return false
        check(sequence - expected <= 50) { "beanLost" }
        missing = sequence - expected
        if (sequence != expected) {
            flush(emit)
            gap()
        }
        expected = sequence + 1
        val chunk = decode(plain)
        val first = pending
        pending = null
        if (first == null) pending = chunk else emit(first + chunk, at)
        lastAt = at
        return true
    }

    fun flush(emit: (ShortArray, Long) -> Unit) {
        val last = pending ?: return
        pending = null
        emit(last, lastAt)
    }

    internal companion object {
        fun decode(p: ByteArray): ShortArray {
            var sample = (p[1].toInt() shl 8) or (p[0].toInt() and 255)
            var index = p[2].toInt()
            check(p[3].toInt() == 1 && index in steps.indices) { "beanProtocol" }
            val raw = ShortArray(320)
            raw[0] = sample.toShort()
            for (i in 0 until 319) {
                val code = (p[4 + i / 2].toInt() shr (4 * (i % 2))) and 15
                val step = steps[index]
                var delta = step shr 3
                if (code and 4 != 0) delta += step
                if (code and 2 != 0) delta += step shr 1
                if (code and 1 != 0) delta += step shr 2
                sample = (sample + if (code and 8 == 0) delta else -delta).coerceIn(-32768, 32767)
                raw[i + 1] = sample.toShort()
                index = (index + changes[code and 7]).coerceIn(0, 88)
            }
            return raw
        }

        private val changes = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val steps =
            intArrayOf(
                7,
                8,
                9,
                10,
                11,
                12,
                13,
                14,
                16,
                17,
                19,
                21,
                23,
                25,
                28,
                31,
                34,
                37,
                41,
                45,
                50,
                55,
                60,
                66,
                73,
                80,
                88,
                97,
                107,
                118,
                130,
                143,
                157,
                173,
                190,
                209,
                230,
                253,
                279,
                307,
                337,
                371,
                408,
                449,
                494,
                544,
                598,
                658,
                724,
                796,
                876,
                963,
                1060,
                1166,
                1282,
                1411,
                1552,
                1707,
                1878,
                2066,
                2272,
                2499,
                2749,
                3024,
                3327,
                3660,
                4026,
                4428,
                4871,
                5358,
                5894,
                6484,
                7132,
                7845,
                8630,
                9493,
                10442,
                11487,
                12635,
                13899,
                15289,
                16818,
                18500,
                20350,
                22385,
                24623,
                27086,
                29794,
                32767,
            )
    }
}
