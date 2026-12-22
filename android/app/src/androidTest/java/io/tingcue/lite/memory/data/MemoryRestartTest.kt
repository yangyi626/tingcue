// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** An external harness can stop only the disposable QA process while its cleanup is uncommitted. */
class MemoryRestartTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun resumeCleanup() {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("memoryCrashStage")
        val token =
            args.getString("memoryCrashToken")?.let { UUID.fromString(it) } ?: UUID.randomUUID()
        val name = "cleanup-$token.db"
        val marker = File(ctx.cacheDir, "cleanup-$token.ready")
        if (stage != "resume") {
            val db = Library(ctx, name)
            try {
                db.transaction { db.migrateMemoryData() }
                val gate = MemoryEpochs(db) { _, _ -> }
                val project = gate.write { db.newMemoryProject("Synthetic") }
                val ref =
                    gate.write {
                        db.insertDocument("source", "title", "note", listOf("owner Lee"))
                        db.bindMemorySource("source", project, listOf("owner Lee"), "verified")
                        db.memoryEvidence(project, "source", TextRange(1, 0, 9))!!
                    }
                val scope =
                    ProjectScope(
                        project,
                        "Synthetic",
                        MemoryScene.DISCUSSION,
                        MemoryLanguage.EN,
                        "owner",
                        MemoryUse.EXTRACT,
                    )
                val store =
                    SqlMemoryStore(
                        gate,
                        MemoryAuthority(
                            "test",
                            { _, _, _ -> true },
                            { scope.copy(use = MemoryUse.HISTORY) },
                            { f, q -> q.single().contains(f.value) },
                            { _, _ -> false },
                        ),
                    )
                val f =
                    FactRevision(
                        "fact",
                        1,
                        project,
                        FactKind.OWNER,
                        "task",
                        "owner",
                        "Lee",
                        null,
                        false,
                        false,
                        null,
                        null,
                        FactStatus.DRAFT,
                        listOf(ref),
                    )
                assertTrue(
                    store.propose(scope, f, "add", gate.currentEpoch(project)) is DraftResult.Stored
                )
                val command = MemoryReview("review", project, "fact", 1, ReviewAction.CONFIRM)
                assertTrue(store.apply(command) is ReviewResult.Applied)
                gate.write { db.blockMemorySource(project, "source", true) }
                assertEquals(ReviewResult.Failed(MemoryError.DENIED), store.apply(command))
                val epoch = gate.currentEpoch(project)
                val failure =
                    runCatching {
                            gate.write {
                                assertEquals(1, db.purgeMemoryBatch())
                                assertTrue(db.rows("SELECT 1 FROM mc_proof") { true }.isEmpty())
                                Log.i("MemoryA", "purged before commit token=$token epoch=$epoch")
                                marker.writeText(epoch.toString())
                                if (stage == "pause") {
                                    CountDownLatch(1).await(60, TimeUnit.SECONDS)
                                    error("process was not stopped")
                                }
                                error("rollback")
                            }
                        }
                        .exceptionOrNull()
                assertEquals("rollback", failure?.message)
            } finally {
                db.close()
            }
        }
        val reopened = Library(ctx, name)
        try {
            reopened.transaction { reopened.migrateMemoryData() }
            val gate = MemoryEpochs(reopened) { _, _ -> }
            val p = reopened.rows("SELECT project FROM mc_dirty") { it.getText(0) }.single()
            assertEquals(-1L, gate.currentEpoch(p))
            assertTrue(gate.refresh())
            assertEquals(marker.readText().toLong(), gate.currentEpoch(p))
            fun count(table: String) =
                reopened.rows("SELECT count(*) FROM $table") { it.getLong(0) }.single()
            assertEquals(1L, count("mc_cleanup"))
            assertEquals(2L, count("mc_proof"))
            assertNull(reopened.memoryEvidence(p, "source", TextRange(1, 0, 9)))
            var rebuilt = 0
            repeat(2) {
                assertTrue(
                    gate.cleanMemory { project, epoch ->
                        assertEquals(p, project)
                        assertEquals(gate.currentEpoch(p), epoch)
                        rebuilt++
                        true
                    }
                )
            }
            assertEquals(1, rebuilt)
            for (table in listOf("mc_fact", "mc_proof", "mc_dirty", "mc_cleanup")) assertEquals(
                0L,
                count(table),
            )
            assertEquals(1L, count("mc_forgotten"))
            assertTrue(reopened.rows("PRAGMA foreign_key_check") { true }.isEmpty())
            Log.i(
                "MemoryA",
                "resume token=$token epoch=${gate.currentEpoch(p)} queue=1->0 proofs=2->0 rebuilt=$rebuilt",
            )
        } finally {
            reopened.close()
            ctx.deleteDatabase(name)
            marker.delete()
        }
    }
}
