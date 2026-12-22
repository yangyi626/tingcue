// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class MemoryEpochsTest {
    @Test
    fun readerNeverWaitsForWriterOrSeesUncommittedState() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "gate-${UUID.randomUUID()}.db"
        val db = Library(ctx, name)
        try {
            val p =
                db.transaction {
                    db.migrateMemoryData()
                    db.newMemoryProject("p")
                }
            var fail = false
            val sent = mutableListOf<Long>()
            lateinit var gate: MemoryEpochs
            gate =
                MemoryEpochs(db) { id, epoch ->
                    if (id == p) {
                        assertEquals(-1L, gate.currentEpoch(p))
                        assertEquals(
                            epoch,
                            db.readRows("SELECT epoch FROM mc_project WHERE id=?", p) {
                                    it.getLong(0)
                                }
                                .single(),
                        )
                        if (fail) error("cancel failed")
                        sent.add(epoch)
                    }
                }
            assertEquals(-1L, gate.currentEpoch(p))
            assertTrue(gate.refresh())
            val old = gate.currentEpoch(p)
            assertTrue(
                runCatching {
                        gate.write {
                            db.renameMemoryProject(p, "new")
                            val task = FutureTask { gate.currentEpoch(p) }
                            Thread(task).start()
                            assertEquals(-1L, task.get(1, TimeUnit.SECONDS))
                            error("rollback")
                        }
                    }
                    .isFailure
            )
            assertEquals(old, gate.currentEpoch(p))
            assertEquals(listOf(old), sent)
            fail = true
            gate.write { db.renameMemoryProject(p, "new") }
            assertEquals(-1L, gate.currentEpoch(p))
            fail = false
            assertTrue(gate.refresh())
            assertEquals(old + 1, gate.currentEpoch(p))
            assertEquals(listOf(old, old + 1), sent)
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }
}
