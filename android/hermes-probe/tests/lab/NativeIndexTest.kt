// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.File
import org.junit.Assert.*
import org.junit.Test

internal class NativeIndexTest : StudyFixture() {
    private val api = (app.applicationContext as HermesApplication).learningPort

    private fun index() = HermesIndex(db, api)

    private fun drain() {
        var steps = 0
        while (index().step { true }) check(++steps < 10)
        assertTrue(db.rows("SELECT * FROM hermes_sync") { true }.isEmpty())
    }

    private fun current(scope: String): File {
        val token =
            db.rows("SELECT DISTINCT locator FROM hermes_projection WHERE scope=?", scope) {
                    it.getText(0)
                }
                .single()
        return LearningFiles(app).locate(db.learningOptions().profile, scope, token)
    }

    @Test
    fun optInMemoryDoesNotFollowUnapprovedEdits() {
        options()
        val profile = db.learningOptions().profile
        fun confirm() {
            val arg =
                db.rows("SELECT uid,revision FROM pref_metadata") {
                        operation(it.getLong(1)).put("id", it.getText(0)).put("enabled", true)
                    }
                    .single()
            db.selectMemory(arg)
        }
        try {
            val original = "先谈成本再谈收益"
            db.editPreference("", original)
            assertFalse(index().step { true })
            confirm()
            drain()
            val file = File(current(preferenceRealm), "memories/USER.md")
            assertTrue(file.readText().contains(original))
            db.editPreference(original, "先看收益")
            drain()
            assertFalse(file.exists())
            confirm()
            drain()
            val latest = File(current(preferenceRealm), "memories/USER.md")
            assertTrue(latest.readText().contains("先看收益"))
            db.editPreference("先看收益", "")
            drain()
            assertFalse(latest.exists())
        } finally {
            LearningFiles(app).erase(profile, preferenceRealm)
        }
    }

    @Test
    fun neverFollowALinkInsideAnOtherwiseValidNativeScope() {
        options()
        val row = record()
        check(approve(row, false))
        val scope = scopes().single()
        val job = jobs().single()
        val profile = db.learningOptions().profile
        val outside = File.createTempFile("outside", ".db", app.cacheDir)
        try {
            drain()
            val valid = current(scope)
            val state = File(valid, "state.db")
            state.copyTo(outside, overwrite = true)
            val bytes = outside.readBytes()
            check(state.delete())
            java.nio.file.Files.createSymbolicLink(state.toPath(), outside.toPath())
            assertTrue(runCatching { index().search(job, "回滚") { true } }.isFailure)
            assertTrue(
                db.rows("SELECT 1 FROM hermes_projection WHERE scope=?", scope) { true }.isEmpty()
            )
            drain()
            assertFalse(valid.exists())
            assertArrayEquals(bytes, outside.readBytes())
            assertEquals(
                row.getLong("n"),
                index().search(job, "回滚") { true }.getJSONObject(0).getLong("n"),
            )
        } finally {
            outside.delete()
            LearningFiles(app).erase(profile, scope)
        }
    }

    @Test
    fun rejectReadableButSubstitutedSessionsAndRebuildOnlyTheirProject() {
        options()
        val left = record()
        val right = record(pin = makeAnchor())
        assertTrue(approve(left, false))
        val first = scopes().single()
        assertTrue(approve(right, false))
        val second = scopes().single { it != first }
        val (id, unrelated) = jobs()
        val profile = db.learningOptions().profile
        val files = LearningFiles(app)
        try {
            drain()
            val original = current(first)
            val independent = current(second)
            val token = java.util.UUID.randomUUID().toString()
            val substitute = obj("id" to id, "other" to "周五上线。", "self" to "谁负责回滚和监控？")
            api.execute(
                profile,
                first,
                "publish",
                obj("token" to token, "sessions" to jsonList(listOf(substitute))),
                { true },
            )
            // Simulate a readable, well-formed SQLite snapshot with the right id but stale text.
            val alternate = files.locate(profile, first, token)
            assertTrue(original.renameTo(File(original.parentFile, "replaced")))
            assertTrue(alternate.renameTo(original))
            assertEquals(
                "INDEX_UNAVAILABLE",
                runCatching { index().search(id, "监控") { true } }.exceptionOrNull()?.message,
            )
            assertEquals(1, db.rows("SELECT 1 FROM hermes_sync WHERE scope=?", first) { true }.size)
            assertEquals(independent, current(second))
            restart()
            drain()
            assertFalse(original.exists())
            assertFalse(File(original.parentFile, "replaced").exists())
            assertEquals(0, index().search(id, "监控") { true }.length())
            assertEquals(
                left.getString("meeting"),
                index().search(id, "回滚") { true }.getJSONObject(0).getString("doc"),
            )
            db.delete(left.getString("meeting"))
            restart()
            assertTrue(runCatching { index().search(id, "回滚") { true } }.isFailure)
            drain()
            assertEquals(independent, current(second))
            assertEquals(
                right.getString("meeting"),
                index().search(unrelated, "回滚") { true }.getJSONObject(0).getString("doc"),
            )
        } finally {
            files.erase(profile, first)
            files.erase(profile, second)
        }
    }

    @Test
    fun locatePairRejectDamagedIndexAndForget() {
        options()
        val row = record()
        assertTrue(approve(row, false))
        val scope = scopes().single()
        val profile = db.learningOptions().profile
        val job = jobs().single()
        try {
            drain()
            val old = current(scope)
            assertTrue(File(old, "state.db").delete())
            assertTrue(runCatching { index().search(job, "回滚") { true } }.isFailure)
            drain()
            assertFalse(old.exists())
            restart()
            val hits = index().search(job, "回滚") { true }
            assertEquals(row.getLong("n"), hits.getJSONObject(0).getLong("n"))
            val path = current(scope)
            correct(row.getString("meeting"), row.getLong("n"), "OTHER", 2)
            assertTrue(runCatching { index().search(job, "回滚") { true } }.isFailure)
            restart()
            drain()
            assertFalse(path.exists())
            assertTrue(jobs().isEmpty())
        } finally {
            LearningFiles(app).erase(profile, scope)
        }
    }
}
