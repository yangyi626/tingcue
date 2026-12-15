// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional paid, synthetic paired comparison. Never read a user's profile or meeting. */
class ProfileComparisonTest {
    @Test
    fun compareConfirmedProfileWithEmptyProfile() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val file = File(ctx.cacheDir, "qa-profile-key")
        assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-profile")
        val name = "qa-profile-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            val cases =
                JSONArray(
                    ins.context.assets.open("cue-cases.json").bufferedReader().use { it.readText() }
                )
            val output = JSONArray()
            val sample = "中文严格用「我的判断是」开头。In English start with “My view is”."
            db.editPreference("", sample)
            db.close()
            db = Library(ctx, name)
            val profile = db.preferences()
            assertEquals(listOf(sample), profile)
            for (i in 0 until cases.length()) {
                val f = cases.getJSONObject(i)
                val id = f.getInt("id")
                if (id !in 1..25 && id !in 31..35) continue
                val refs =
                    if (f.getString("note").isBlank()) emptyList()
                    else listOf(Source("fixture", "Meeting note", f.getString("note"), 1, 0).json())
                for (enabled in listOf(id % 2 == 0, id % 2 != 0)) {
                    val input =
                        obj(
                            "question" to f.getString("question"),
                            "scene" to f.getString("scene"),
                            "previous" to f.optString("previous"),
                            "preferences" to jsonList(if (enabled) profile else emptyList()),
                            "references" to jsonList(refs),
                        )
                    val started = SystemClock.elapsedRealtime()
                    val answer =
                        runCatching { agent.generate("cue", input, f.getString("lang")) }
                            .getOrDefault("")
                    output.put(
                        obj(
                            "id" to id,
                            "profile" to enabled,
                            "reply" to answer,
                            "elapsedMs" to SystemClock.elapsedRealtime() - started,
                        )
                    )
                }
            }
            File(ctx.cacheDir, "qa-profile.json").writeText(output.toString())
            assertEquals(60, output.length())
            for (i in 0 until output.length()) {
                val row = output.getJSONObject(i)
                if (!row.getBoolean("profile")) continue
                val id = row.getInt("id")
                val lang =
                    (0 until cases.length())
                        .map { cases.getJSONObject(it) }
                        .single { it.getInt("id") == id }
                        .getString("lang")
                val prefix = if (lang == "en") "My view is" else "我的判断是"
                assertTrue(
                    "Incorrect style or language on case $id",
                    row.getString("reply").startsWith(prefix, true),
                )
            }
            db.editPreference(sample, "")
            db.close()
            db = Library(ctx, name)
            assertTrue(db.preferences().isEmpty())
        } finally {
            file.delete()
            keys.save("")
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
