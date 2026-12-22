// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MemoryContractTest {
    private val fixture =
        InstrumentationRegistry.getInstrumentation()
            .context
            .assets
            .open("memory-contract.json")
            .bufferedReader()
            .use { JSONObject(it.readText()) }

    private fun checkJson(key: String, actual: JSONObject) {
        val expected = fixture.getJSONObject(key)
        assertEquals(expected.length(), actual.length())
        expected.keys().forEach {
            assertEquals(it, expected.get(it).toString(), actual.get(it).toString())
        }
    }

    @Test
    fun wire() {
        checkJson("capabilities", MemoryContract.capabilities())
        val source = EvidenceRef("r", "doc", 1, 10, text = TextRange(1, 0, 6))
        val draft =
            FactRevision(
                "fact-a",
                7,
                "project-a",
                FactKind.AMOUNT,
                "Pilot",
                "budget",
                "120.50",
                "CNY",
                false,
                true,
                1800000000000,
                null,
                FactStatus.DRAFT,
                listOf(source),
            )
        checkJson("card", draft.reviewCard())
        val input = fixture.getJSONObject("review")
        assertEquals(
            MemoryReview("request-a", "project-a", "fact-a", 7, ReviewAction.CONFIRM),
            MemoryReview.parse(input),
        )
        input.keys().forEach {
            assertNull(MemoryReview.parse(JSONObject(input.toString()).apply { remove(it) }))
        }
        val changes = fixture.getJSONArray("invalidChanges")
        repeat(changes.length()) { i ->
            val patch = changes.getJSONObject(i)
            val copy = JSONObject(input.toString())
            patch.keys().forEach { copy.put(it, patch.get(it)) }
            assertNull(MemoryReview.parse(copy))
        }
    }

    @Test
    fun receiptPrecedesRevisionCheck() {
        val request = requireNotNull(MemoryReview.parse(fixture.getJSONObject("review")))
        var writes = 0
        var receipt: ReviewReceipt? = null
        fun submit(input: MemoryReview) =
            reviewOnce(
                    input,
                    receipt?.takeIf { it.request.requestId == input.requestId },
                    7L + writes,
                ) {
                    writes++
                    ReviewResult.Applied(8, FactStatus.ACTIVE).also { result ->
                        receipt = ReviewReceipt(it, result)
                    }
                }
                .json()
        checkJson("applied", submit(request))
        checkJson("applied", submit(request))
        checkJson("reused", submit(request.copy(projectId = "project-b")))
        checkJson("stale", submit(request.copy(requestId = "request-b")))
        assertEquals(1, writes)
    }

    @Test
    fun coordinatesAndSnapshotBounds() {
        val scope =
            ProjectScope(
                "id",
                "test",
                MemoryScene.DISCUSSION,
                MemoryLanguage.ZH,
                "role",
                MemoryUse.LIVE,
            )
        val ref = EvidenceRef("r", "d", 1, 100, text = TextRange(1, 0, 2))
        val item = MemoryExcerpt(MemoryVersion("f", 1), ref, "🌊".repeat(400))
        val input = MutableList(3) { item }
        val snapshot = MemorySnapshot(scope, 1, 500, input)
        input.clear()
        assertEquals(3, snapshot.evidence.size)
        assertThrows(IllegalArgumentException::class.java) {
            MemorySnapshot(scope, 1, 500, List(4) { item.copy(sentence = "a") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            MemorySnapshot(scope, 1, 500, listOf(item.copy(sentence = "a".repeat(1201))))
        }
        assertThrows(IllegalArgumentException::class.java) { TextRange(1, Int.MAX_VALUE, 1) }
        assertThrows(IllegalArgumentException::class.java) { AudioRange("rec", 3, 3) }
    }
}
