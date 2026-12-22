// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MemoryMigrationTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun exercise(input: File? = null, block: (Library, Int) -> Unit) {
        val name = "migration-${UUID.randomUUID()}.db"
        val audio = File(ctx.filesDir, "recordings-$name")
        try {
            if (input != null) {
                val target = ctx.getDatabasePath(name)
                target.parentFile!!.mkdirs()
                File(input, "library.db").copyTo(target)
                File(input, "recordings").takeIf { it.exists() }?.copyRecursively(audio)
            }
            repeat(2) { n ->
                val db = Library(ctx, name)
                try {
                    block(db, n)
                } finally {
                    db.close()
                }
            }
        } finally {
            ctx.deleteDatabase(name)
            audio.deleteRecursively()
        }
    }

    private fun Library.count(sql: String) = rows(sql) { it.getLong(0) }.single()

    private fun Library.install() = transaction {
        if (count("PRAGMA user_version") == LEARNING_SCHEMA) installProjectSchema()
        else migrateMemoryData()
    }

    // Only the isolated test copy. Reproduce a pre-upgrade database, including its actual
    // disk footprint. A second installation on an already migrated DB cannot run out of space.
    private fun Library.legacy() {
        exec("PRAGMA foreign_keys=OFF")
        for (type in listOf("trigger", "view", "table")) {
            val names =
                rows("SELECT name FROM sqlite_master WHERE type=? AND name GLOB 'mc_*'", type) {
                    it.getText(0)
                }
            for (name in names) {
                require(name.matches(Regex("mc_[a-zA-Z0-9_]+")))
                exec("DROP $type $name")
            }
        }
        exec("PRAGMA user_version=$LEARNING_SCHEMA")
        exec("PRAGMA foreign_keys=ON")
        exec("VACUUM")
    }

    @Test
    fun freshAndRestart() = exercise { db, _ ->
        db.install()
        assertEquals(1L, db.count("SELECT count(*) FROM mc_project WHERE ungrouped=1"))
        assertEquals(0L, db.count("SELECT count(*) FROM mc_source"))
    }

    @Test
    fun rollbackThenRetry() = exercise { db, n ->
        if (n == 0) {
            db.addDocument("old", "old", "file", listOf("text"), "Shared")
            db.legacy()
            val error =
                runCatching {
                        db.transaction {
                            db.installProjectSchema()
                            error("interrupt")
                        }
                    }
                    .exceptionOrNull()
            assertEquals("interrupt", error?.message)
            Log.i("MemoryA", "rollback $error")
            assertEquals(LEARNING_SCHEMA, db.count("PRAGMA user_version"))
            assertEquals(0L, db.count("SELECT count(*) FROM sqlite_master WHERE name LIKE 'mc_%'"))
        }
        db.install()
        assertEquals(1L, db.count("SELECT count(*) FROM mc_source WHERE project IS NULL"))
    }

    @Test
    fun fullThenRetry() = exercise { db, n ->
        if (n == 0) {
            db.addDocument("old", "old", "file", listOf("text"))
            db.legacy()
            val pages = db.count("PRAGMA page_count")
            assertEquals(pages, db.count("PRAGMA max_page_count=$pages"))
            val error = runCatching { db.install() }.exceptionOrNull()
            Log.i("MemoryA", "capacity $pages $error")
            assertTrue(error.toString().contains("full", true))
            assertEquals(LEARNING_SCHEMA, db.count("PRAGMA user_version"))
            assertEquals(0L, db.count("SELECT count(*) FROM sqlite_master WHERE name LIKE 'mc_%'"))
            assertEquals("text", db.document("old")!!.getString("text"))
            db.exec("PRAGMA max_page_count=1000000")
        }
        db.install()
        assertEquals(1L, db.count("SELECT count(*) FROM mc_source"))
    }

    @Test
    fun copiedSyntheticDatabases() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("aFixtures") == "yes")
        val base = File(ctx.cacheDir, "a-input")
        val audit = JSONObject(File(base, "audit.json").readText())
        for (kind in listOf("v1", "empty", "normal", "interrupted")) {
            val expected = audit.getJSONObject((if (kind == "v1") "normal" else kind) + "-reopened")
            val rows = expected.getJSONObject("rows")
            var state: List<String>? = null
            exercise(File(base, kind)) { db, n ->
                fun verify() {
                    assertEquals(DATABASE_SCHEMA, db.count("PRAGMA user_version"))
                    for (table in rows.keys()) {
                        require(table.matches(Regex("[a-z_]+")))
                        assertEquals(
                            "$kind $table",
                            rows.getLong(table),
                            db.count("SELECT count(*) FROM $table"),
                        )
                    }
                    assertEquals("ok", db.rows("PRAGMA integrity_check") { it.getText(0) }.single())
                    assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
                    if (kind != "empty") {
                        assertEquals(
                            "Synthetic task 44.",
                            db.document("doc-44")!!.getString("text"),
                        )
                        val id =
                            db.rows("SELECT meeting FROM recordings") { it.getText(0) }.single()
                        val parts = db.parts(id)
                        val part = parts.single()
                        val digest =
                            MessageDigest.getInstance("SHA-256")
                                .digest(part.file.readBytes())
                                .joinToString("") { "%02x".format(it) }
                        assertEquals(
                            expected
                                .getJSONObject("sha256")
                                .getString("recordings/$id/${part.file.name}"),
                            digest,
                        )
                        assertNotNull(RecordingWaveform.load(parts, false))
                    }
                    assertEquals(
                        if (kind == "interrupted") 1L else 0L,
                        db.count("SELECT count(*) FROM recording_jobs WHERE phase='paused'"),
                    )
                }
                verify()
                db.install()
                verify()
                val current =
                    db.rows("SELECT doc,root FROM mc_source WHERE project IS NULL ORDER BY doc") {
                        it.getText(0) + ":" + it.getText(1)
                    }
                assertEquals(expected.getInt("docs"), current.size)
                if (n == 0) state = current else assertEquals(state, current)
                Log.i(
                    "MemoryA",
                    "$kind open=$n before/after tables=${rows.length()} diff=0 pending=$current",
                )
            }
        }
    }
}
