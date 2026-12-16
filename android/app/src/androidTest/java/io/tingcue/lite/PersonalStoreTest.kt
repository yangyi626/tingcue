// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.graphics.Bitmap
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class PersonalStoreTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "profile-" + UUID.randomUUID() + ".db"
    private val dir = File(ctx.cacheDir, name)

    private fun arguments(rev: Int) =
        obj("expectedRevision" to rev, "opId" to UUID.randomUUID().toString())

    @Test
    fun countFramesEvenWithoutRecordingAndRecoverOnce() {
        var db = Library(ctx, name)
        try {
            val old = db.start("old", "zh")
            db.finish(old)
            val first = db.start("one", "zh")
            db.checkpoint(first, 80L * 16000)
            db.checkpoint(first, 40L * 16000)
            repeat(3) { db.tipVisible(first, 1) }
            assertEquals(0, db.usage().getInt("meetings"))
            db.finish(first)
            val next = db.start("two", "zh")
            db.checkpoint(next, 40L * 16000)
            db.tipVisible(next, 1)
            repeat(2) {
                db.close()
                db = Library(ctx, name)
                val usage = db.usage()
                assertEquals(2, usage.getInt("meetings"))
                assertEquals(2, usage.getInt("tips"))
                assertEquals(120000L, usage.getLong("ms"))
                assertEquals(1, usage.getInt("interrupted"))
            }
            db.delete(first)
            val usage = db.usage()
            assertEquals(1, usage.getInt("meetings"))
            assertEquals(1, usage.getInt("tips"))
            assertEquals(40000L, usage.getLong("ms"))
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun scopesAreExplicitAndStaleSavesCannotRestoreConsent() {
        val db = Library(ctx, name)
        try {
            db.editPreference("", "先给结论")
            val local = PersonalStore(ctx, db, dir)
            val update =
                arguments(0)
                    .put("fields", obj("nickname" to "个人测试", "role" to "交付负责", "duties" to "内部资料"))
                    .put("shared", JSONArray(listOf("role")))
            repeat(2) { assertEquals(1, local.save(update, false).getInt("revision")) }
            assertFalse(db.allowed("profile"))
            assertEquals(
                "STALE",
                runCatching { local.save(arguments(0), false) }.exceptionOrNull()?.message,
            )
            assertEquals(
                "LIMIT",
                runCatching {
                        local.save(
                            arguments(1).put("fields", obj("nickname" to "😀".repeat(25))),
                            false,
                        )
                    }
                    .exceptionOrNull()
                    ?.message,
            )
            assertEquals(1, local.get().getLong("revision").toInt())
            local.save(arguments(1).put("feature", "profile").put("enabled", true), true)
            assertTrue(db.allowed("profile"))
            local.save(arguments(0).put("feature", "profile").put("enabled", false), true)
            assertFalse(db.allowed("profile"))
            local.save(arguments(0).put("feature", "paused").put("enabled", true), true)
            assertTrue(db.preferencesFor("briefing", "zh").isEmpty())
            assertEquals("先给结论", db.preferences().single())
            assertEquals("个人测试", local.get().getJSONObject("fields").getString("nickname"))
            assertEquals("role", local.get().getJSONArray("shared").getString(0))
            assertTrue(local.storage().getLong("models") > 0)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun racingProfileEditsCommitOneRevisionAndReplayingTheWinnerIsIdempotent() {
        val db = Library(ctx, name)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val local = PersonalStore(ctx, db, dir)
            val start = CyclicBarrier(2)
            val requests =
                listOf("delivery", "design").map { role ->
                    arguments(0).put("fields", obj("role" to role))
                }
            val jobs =
                requests.map { request ->
                    pool.submit<String> {
                        start.await(5, TimeUnit.SECONDS)
                        try {
                            local.save(request, false)
                            "saved"
                        } catch (ex: IllegalStateException) {
                            if (ex.message != "STALE") throw ex
                            "stale"
                        }
                    }
                }
            val outcomes = jobs.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(listOf("saved", "stale"), outcomes.sorted())
            val winner = requests[outcomes.indexOf("saved")]
            val saved = local.save(winner, false)
            assertEquals(1L, saved.getLong("revision"))
            assertEquals(
                winner.getJSONObject("fields").getString("role"),
                saved.getJSONObject("fields").getString("role"),
            )
            assertEquals(0, saved.getJSONArray("shared").length())
            assertEquals(
                1L,
                db.readRows("SELECT count(*) FROM personal_operation") { it.getLong(0) }.single(),
            )
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun avatarIsReencodedAndCanBeRemoved() {
        val db = Library(ctx, name)
        try {
            val local = PersonalStore(ctx, db, dir)
            val out = ByteArrayOutputStream()
            Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.PNG, 90, out)
            out.write("private-marker".toByteArray())
            val data =
                "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            val photo = local.save(arguments(0).put("avatar", data), false).getString("avatar")
            assertNotEquals(data, photo)
            assertFalse(
                dir.listFiles()!!.single().readBytes().decodeToString().contains("private-marker")
            )
            assertEquals(photo, local.get().getString("avatar"))
            local.save(arguments(1).put("avatar", ""), false)
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
            dir.deleteRecursively()
        }
    }
}
