// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONArray

/**
 * Sidecar for a trusted, user-approved offline migration. The enclosing restore must first restore
 * original docs, pages and revisions into a staging library. Never import this from an untrusted
 * document or use it to create, enable or reassign a source.
 */
internal object KnowledgeTransfer {
    data class Snapshot(val schema: Int, val sources: List<Source>)

    data class Source(
        val id: String,
        val revision: Long,
        val fingerprint: String,
        val items: List<Item>,
    )

    data class Item(
        val page: Int,
        val offset: Int,
        val length: Int,
        val quoteDigest: String,
        val statement: String,
        val concept: String,
        val basis: String,
        val scope: String,
        val method: String,
    )

    private val sensitive =
        Regex(
            """(?i)配对码|验证码|密码|密钥|pairing[ _-]?code|pass(word|code)|api[ _-]?key|access[ _-]?token|bearer\s+|sk-[a-z0-9_-]{12,}"""
        )

    private fun source(db: Library, id: String): Source {
        require(id.length in 1..180 && !sensitive.containsMatchIn(id))
        val (version, fingerprint) =
            db.rows(
                    "SELECT updated,kind,project,enabled,body FROM docs WHERE id=? AND kind IN ('file','markdown')",
                    id,
                ) {
                    val identity =
                        JSONArray()
                            .put(it.getText(1))
                            .put(it.getText(2))
                            .put(it.getLong(3))
                            .put(it.getText(4))
                    it.getLong(0) to Library.fileId(identity.toString().toByteArray())
                }
                .singleOrNull() ?: error("STALE")
        val items =
            db.rows(
                """SELECT c.page,i.start,i.quote,i.statement,i.concept,i.basis,i.scope,i.method,c.offset,c.body
            FROM file_insights i JOIN chunks c ON i.doc=c.doc AND i.chunk=c.n
            WHERE i.doc=? ORDER BY i.position""",
                id,
            ) {
                val quote = it.getText(2)
                val offset = it.getLong(1).toInt()
                check(
                    quote.isNotBlank() &&
                        it.getText(9).startsWith(quote, offset - it.getLong(8).toInt())
                ) {
                    "STALE"
                }
                Item(
                        it.getLong(0).toInt(),
                        offset,
                        quote.length,
                        Library.fileId(quote.toByteArray()),
                        it.getText(3),
                        it.getText(4),
                        it.getText(5),
                        it.getText(6),
                        it.getText(7),
                    )
                    .also(::validate)
            }
        return Source(id, version, fingerprint, items)
    }

    private fun validate(item: Item) {
        require(item.page > 0 && item.offset in 0..2_000_000 && item.length in 1..280)
        require(
            listOf(item.statement, item.concept, item.basis, item.scope, item.method)
                .none(sensitive::containsMatchIn)
        )
    }

    fun snapshot(db: Library, ids: List<String>): Snapshot =
        synchronized(db) {
            require(ids.distinct().size == ids.size)
            Snapshot(1, ids.map { source(db, it) })
        }

    // Caller discards the staging library on error. Count only newly attached insights.
    fun restore(db: Library, snapshot: Snapshot): Int =
        synchronized(db) {
            require(
                snapshot.schema == 1 &&
                    snapshot.sources.distinctBy { it.id }.size == snapshot.sources.size
            )
            db.sourceTransaction {
                var count = 0
                for (saved in snapshot.sources) {
                    val local = source(db, saved.id)
                    check(local.fingerprint == saved.fingerprint) { "STALE" }
                    if (local == saved) continue
                    check(local.items.isEmpty() && local.revision == saved.revision) { "STALE" }
                    val items = JSONArray()
                    for (item in saved.items) {
                        validate(item)
                        val row =
                            db.rows(
                                    """SELECT n,body,offset FROM chunks WHERE doc=? AND page=? AND offset<=?
                        ORDER BY offset DESC LIMIT 1""",
                                    saved.id,
                                    item.page.toString(),
                                    item.offset.toString(),
                                ) {
                                    val start = item.offset - it.getLong(2).toInt()
                                    val quote = it.getText(1).substring(start, start + item.length)
                                    check(Library.fileId(quote.toByteArray()) == item.quoteDigest) {
                                        "STALE"
                                    }
                                    obj(
                                        "chunk" to it.getLong(0),
                                        "quote" to quote,
                                        "offset" to item.offset,
                                        "statement" to item.statement,
                                        "concept" to item.concept,
                                        "basis" to item.basis,
                                        "scope" to item.scope,
                                        "method" to item.method,
                                    )
                                }
                                .singleOrNull() ?: error("STALE")
                        items.put(row)
                    }
                    FileInsights.saveReviewed(
                        db,
                        saved.id,
                        local.revision,
                        items,
                        recording = saved.id.startsWith("rec-"),
                        restoring = true,
                    )
                    check(source(db, saved.id).items == saved.items) { "STALE" }
                    count += items.length()
                }
                count
            }
        }
}
