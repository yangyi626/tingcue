// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class HermesStyleTest {
    @Test
    fun realHermesProposesWithoutCommitting() {
        val app =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TingCue
        val file = File(app.cacheDir, "qa-style-key")
        assumeTrue(file.isFile && app.hasHermes && !app.keys.configured())
        val before = app.library.preferences()
        val optIn = app.styleOptIn
        val id =
            app.library.start(
                "Synthetic QA",
                "zh",
                scene = "briefing",
                styleConsent = app.styleConsent,
            )
        try {
            app.keys.save(file.readText().trim())
            file.delete()
            val proposed =
                try {
                    app.suggestStyle("我习惯先说结论，再用简短的一句话解释原因。", "zh")
                } catch (e: Exception) {
                    fail("Hermes unavailable: " + e.javaClass.simpleName)
                    return
                }
            assertTrue(proposed.contains("结论"))
            assertEquals(before, app.library.preferences())
            app.library.roomLine(id, "我习惯先说结论，再用简短的一句话解释原因。", identity = Identity.SELF)
            app.library.finish(id)
            val p = app.library.pending().single { it.id == id }
            requireNotNull(app.library.saveArchive(p, "Synthetic QA", "Synthetic note"))
            app.settings.edit().putBoolean("styleOptIn", true).commit()
            assertTrue(app.proposeStyle(id))
            assertEquals(
                id,
                app.library.candidates(app.styleConsent).getJSONObject(0).getString("id"),
            )
            assertEquals(before, app.library.preferences())
        } finally {
            app.settings.edit().putBoolean("styleOptIn", optIn).commit()
            app.library.delete(id)
            app.keys.save("")
            file.delete()
        }
    }
}
