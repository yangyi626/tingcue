// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

internal class NativeMethodLookupTest : ApprovalFixture() {
    @Test
    fun onlyDistinctAuthorizedRootsAtTheBoundVersionSurvive() {
        val profile = options(use = true).profile
        val card = confirm(proposal())
        val api = (app.applicationContext as HermesApplication).learningPort
        try {
            assertTrue(HermesIndex(db, api).step { true })
            val scope =
                ProjectScope(
                    "opaque_a",
                    "QA",
                    MemoryScene.DISCUSSION,
                    MemoryLanguage.ZH,
                    "Chair",
                    MemoryUse.LIVE,
                    anchor,
                )
            val now = System.currentTimeMillis()
            val refs =
                db.cardJobs(card).flatMap { job ->
                    val pair = checkNotNull(db.validProof(job, card.realm))
                    checkNotNull(
                            checkNotNull(HermesOrigins.authority)
                                .resolve(
                                    db,
                                    pair.sample,
                                    anchor,
                                    db.learningRole(""),
                                    pair.epoch,
                                    MemoryVersion(card.id, card.revision),
                                )
                        )
                        .toList()
                }
            assertEquals(4, refs.size)
            assertEquals(2, refs.map { it.rootId }.distinct().size)
            var generation = 7L
            var allowed = true
            var checked = 0
            fun lookup(
                bound: ProjectScope = scope,
                shared: Boolean = false,
                stale: Boolean = false,
                deny: Boolean = false,
            ) =
                db.methodLookup(
                    bound,
                    7,
                    now,
                    now + 10000,
                    MemoryPolicy { requested, _, _, _ ->
                        checked++
                        if (deny || requested.projectId != scope.projectId)
                            MemoryDecision.Deny(MemoryError.DENIED)
                        else MemoryDecision.Allow
                    },
                    { generation },
                    { source ->
                        val ref =
                            refs.single {
                                it.docId == source.doc && it.turn?.id == source.turn.toString()
                            }
                        ref.copy(
                            rootId = if (shared) "same" else ref.rootId,
                            turn =
                                MemoryVersion(
                                    source.turn.toString(),
                                    source.revision + if (stale) 1 else 0,
                                ),
                        )
                    },
                ) {
                    allowed
                }
            // Default profile and a temporary role must never share a realm.
            assertNull(lookup().confirmed(scope, 7, now))
            val active = scope.copy(role = "")
            val good = lookup(active)
            assertEquals(MemoryVersion(card.id, card.revision), good.confirmed(active, 7, now))
            assertEquals(4, checked)
            assertNull(good.confirmed(active.copy(projectId = "opaque_b"), 7, now))
            assertNull(good.confirmed(active.copy(use = MemoryUse.HISTORY), 7, now))
            assertNull(good.confirmed(active.copy(role = "Chair"), 7, now))
            assertNull(good.confirmed(active, 8, now))
            assertNull(good.confirmed(active, 7, now + 10000))
            assertNull(lookup(active, shared = true).confirmed(active, 7, now))
            assertNull(lookup(active, stale = true).confirmed(active, 7, now))
            assertNull(lookup(active, deny = true).confirmed(active, 7, now))
            generation++
            assertNull(good.confirmed(active, 7, now))
            generation--
            allowed = false
            assertNull(good.confirmed(active, 7, now))
            allowed = true
            options(use = false)
            assertNull(good.confirmed(active, 7, now))
            assertNull(lookup(active).confirmed(active, 7, now))
        } finally {
            LearningFiles(app).erase(profile, card.realm)
        }
    }
}
