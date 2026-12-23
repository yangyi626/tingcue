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

    // Compare the original columns, including NULLs, embedded NULs, BLOBs and duplicate rows.
    // A row count alone would miss a destructive UPDATE or a swapped recording association.
    private fun verifyLegacyValues(db: Library, input: File, kind: String) {
        val copy = File.createTempFile("legacy-", ".db", ctx.cacheDir)
        try {
            input.copyTo(copy, overwrite = true)
            db.exec("ATTACH DATABASE ? AS legacy", copy.path)
            try {
                val tables = db.rows("SELECT name FROM legacy.sqlite_master WHERE type='table'") {
                    it.getText(0)
                }
                assertTrue(tables.containsAll(listOf("docs", "chunks", "meetings", "recordings")))
                for (table in tables) {
                    require(table.matches(Regex("[a-z_]+")))
                    val columns = db.rows("PRAGMA legacy.table_info($table)") { it.getText(1) }
                    require(columns.isNotEmpty())
                    fun values(schema: String): List<String> {
                        val fields = columns.joinToString(" || '|' || ") { column ->
                            require(column.matches(Regex("[a-zA-Z_][a-zA-Z_0-9]*")))
                            // Recovery deliberately pauses a pending transcript on the first open.
                            val value = if (schema == "legacy" && kind == "interrupted" &&
                                table == "recording_jobs" && column == "phase")
                                "CASE WHEN phase='speech' THEN 'paused' ELSE phase END"
                            else "[$column]"
                            "typeof($value) || ':' || CASE WHEN typeof($value)='real' " +
                                "THEN printf('%!.26g',$value) ELSE hex($value) END"
                        }
                        return db.rows("SELECT $fields FROM $schema.$table ORDER BY 1") {
                            it.getText(0)
                        }
                    }
                    assertTrue("$kind changed legacy data in $table", values("legacy") == values("main"))
                }
            } finally {
                db.exec("DETACH DATABASE legacy")
            }
        } finally {
            copy.delete()
        }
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
                    verifyLegacyValues(db, File(base, "$kind/library.db"), kind)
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
