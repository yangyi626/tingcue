// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class OwnerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun firstTurnAndRevocationDoNotNeedAnyMeetingVoice() {
        val matcher = OwnerMatcher()
        val vector = floatArrayOf(1f, 0f)
        assertFalse(VoiceContext().hasReference())
        assertEquals(Identity.UNKNOWN, matcher.identify(null, vector, true))
        matcher.install(matcher.clear(), vector)
        val ticket = matcher.ticket()!!
        assertEquals(Identity.SELF, matcher.identify(ticket, vector, true))
        assertEquals(Identity.OTHER, matcher.identify(ticket, floatArrayOf(0f, 1f), true))
        assertEquals(Identity.UNKNOWN, matcher.identify(ticket, floatArrayOf(0.5f, 0.866f), true))
        assertEquals(Identity.UNKNOWN, matcher.identify(ticket, null, true))
        assertEquals(Identity.UNKNOWN, matcher.identify(ticket, vector, false))
        assertEquals(Identity.UNKNOWN, matcher.identify(ticket, floatArrayOf(1f), true))
        matcher.clear()
        matcher.install(ticket, vector)
        assertEquals(Identity.UNKNOWN, matcher.identify(ticket, vector, true))
        assertFalse(OwnerPolicy.live)
    }

    @Test
    fun encryptedTemplateSurvivesRestartButNotDeletion() {
        val id = UUID.randomUUID().toString()
        var db = Library(context, id)
        var vault = OwnerVault(db, "test.owner.$id.")
        try {
            val original = floatArrayOf(0.6f, 0.8f)
            vault.write("A", original)
            assertTrue(runCatching { vault.write("A", floatArrayOf(1f, 0f)) { false } }.isFailure)
            db.close()
            db = Library(context, id)
            vault = OwnerVault(db, "test.owner.$id.")
            assertArrayEquals(original, vault.read("A"), 0f)
            assertTrue(runCatching { vault.read("B") }.isFailure)
            vault.enable(false)
            assertNull(vault.read("A"))
            vault.enable(true)
            db.exec("UPDATE owner_template SET ciphertext='AAAA'")
            assertTrue(runCatching { vault.read("A") }.isFailure)
            vault.delete()
            assertNull(vault.read("A"))
            assertFalse(vault.status().getBoolean("enabled"))
            assertEquals(0L, db.usage().getLong("meetings"))
        } finally {
            vault.delete()
            db.close()
            context.deleteDatabase(id)
        }
    }

    @Test
    fun rejectUnusableAudioAndExerciseRealOfflineEncoder() {
        val registration = EnrollmentAudio(context.assets)
        assertEquals(
            "NO_SIGNAL",
            runCatching { registration.extract(ShortArray(112000)) }.exceptionOrNull()?.message,
        )
        assertEquals(
            "CLIPPED",
            runCatching { registration.extract(ShortArray(112000) { 32767 }) }
                .exceptionOrNull()
                ?.message,
        )
        val bytes =
            instrumentation.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val samples = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        val voice = registration.extract(ShortArray(112000) { samples[it % samples.size] })
        assertTrue(voice.size > 32)
        assertEquals(1.0, cosine(voice, voice), 0.001)
        val encoded = VoiceEncoder(context.assets).encode(bytes)
        assertEquals(voice.size, encoded!!.size)
        assertTrue(cosine(voice, encoded) > 0.45)
    }
}
