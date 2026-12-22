// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** One instance per Library. Writers serialize on Library, readers only load an immutable map. */
internal class MemoryEpochs(
    internal val db: Library,
    private val invalidate: (String, Long) -> Unit,
) {
    @Volatile private var published: Map<String, Long> = emptyMap()
    private var writing = false

    fun currentEpoch(projectId: String): Long = published[projectId] ?: -1L

    private fun load() =
        db.rows("SELECT id,epoch FROM mc_project") { it.getText(0) to it.getLong(1) }.toMap()

    // An exception after commit must not masquerade as a rolled back write. Leave the gate
    // closed and replay all invalidations on refresh (also required after process restart).
    private fun publish(previous: Map<String, Long>): Boolean =
        try {
            val next = load()
            for ((project, epoch) in next) if (previous[project] != epoch)
                invalidate(project, epoch)
            published = next
            true
        } catch (_: Exception) {
            false
        }

    fun refresh(): Boolean =
        synchronized(db) {
            check(!writing)
            if (db.epochs === this) db.live.pause()
            writing = true
            published = emptyMap()
            try {
                publish(emptyMap())
            } finally {
                writing = false
            }
        }

    /** Bracket a complete legacy operation which already owns its transaction. */
    fun <T> aroundCommit(operation: () -> T): T =
        synchronized(db) {
            check(!writing)
            if (db.epochs === this) db.live.pause()
            writing = true
            val previous = published
            published = emptyMap()
            try {
                operation().also { publish(previous) }
            } catch (e: Throwable) {
                // A legacy operation may already have committed before throwing.
                if (runCatching { load() == previous }.getOrDefault(false)) published = previous
                throw e
            } finally {
                writing = false
            }
        }

    fun <T> write(block: () -> T): T = aroundCommit { db.transaction(block) }
}
