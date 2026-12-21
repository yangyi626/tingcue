// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.*
import org.junit.Test

internal class NativeEvolutionTest : ReviewFixture() {
    @Test
    fun singleHanAndMixedKeywordsLocateOnlyTheApprovedPair() {
        val profile = options().profile
        val row = record("谁来确认云端回滚？", "Atlas 周五上线。")
        assertTrue(approve(row, false))
        assertTrue(approve(record("谁确认回滚方式？", "Atlas 周四上线。"), false))
        val scope = scopes().single()
        try {
            assertTrue(HermesIndex(db, api).step { true })
            restart()
            val index = HermesIndex(db, api)
            for (query in listOf("云", "aTLAs 云", "云端", "ＡＴＬＡＳ 云端")) {
                val hits = index.search(jobs().first(), query) { true }
                assertEquals(query, 1, hits.length())
                assertEquals(row.getString("meeting"), hits.getJSONObject(0).getString("doc"))
            }
            db.delete(row.getString("meeting"))
            assertTrue(index.step { true })
            assertEquals(0, index.search(jobs().single(), "云") { true }.length())
        } finally {
            LearningFiles(app).erase(profile, scope)
        }
    }

    @Test
    fun unapprovedFieldsAndMixedGoalsFailBeforeAnyModelCall() {
        val profile = options().profile
        val row = record()
        val pair = db.studyPair(row.getString("meeting"), row.getLong("n"), 2)!!
        val request = StudyPlan(pair).request()
        request.getJSONObject("sample").put("extra", "unselected")
        val mixed =
            StudyPlan(pair)
                .request()
                .put("peer", obj("S" to "周四上线。", "A" to "谁确认回滚？"))
                .put(
                    "choices",
                    jsonList(DeliveryCheck.entries.map { it.skillText("zh", it.question("zh")) }),
                )
        var sends = 0
        for (invalid in listOf(request, mixed)) {
            val attempt =
                api.execute(profile, pair.realm, "review", invalid, { true }) {
                    sends++
                    answer("NONE").toString()
                }
            assertEquals(0, sends)
            assertEquals("rejected", attempt.getString("stage"))
        }
    }

    @Test
    fun duplicateModelFieldsCannotBeAcceptedAsAnObservation() {
        options()
        val row = record()
        assertTrue(approve(row))
        val valid = answer(contract(row)).toString()
        val malformed = "{\"choices\":[]," + valid.drop(1)
        val pair = db.studyPair(row.getString("meeting"), row.getLong("n"), 2)!!
        var sends = 0
        val result =
            api.execute(
                db.learningOptions().profile,
                pair.realm,
                "review",
                StudyPlan(pair).request(),
                { true },
            ) {
                sends++
                malformed
            }
        assertEquals(1, sends)
        assertEquals("rejected", result.getString("stage"))
    }
}

internal class NativeProofTest : ApprovalFixture() {
    @Test
    fun changedOriginalBlocksLiveAndSearchEvenBeforeARebuild() {
        val profile = options(use = true).profile
        val d = proposal()
        val c = confirm(d)
        val port = (app.applicationContext as HermesApplication).learningPort
        fun match() =
            db.liveSkills(MeetingScope("QA", anchor, "QA"), "discussion", "zh", "") { true }
                ?.snapshot
                ?.match(c.scope, "这次能上线吗？", Applicability.OPEN, openDeliveryQuestion = true)
        try {
            assertTrue(HermesIndex(db, port).step { true })
            assertNotNull(match())
            val source = db.validProof(d.job, d.method.realm)!!
            db.exec(
                "UPDATE turns SET body='按助手的建议，谁负责回滚？' WHERE n=?",
                source.sample.turn.toString(),
            )
            restart()
            assertNull(match())
            assertFalse(db.skillReady(c))
            val failure = assertThrows(IllegalStateException::class.java) {
                HermesIndex(db, port).search(d.job, "回滚") { true }
            }
            assertTrue(failure.message in setOf("INDEX_UNAVAILABLE", "SOURCE_GONE"))
            assertFalse(db.projectedObjects(c.realm, db.learningOptions()).any { it.id == d.job })
        } finally {
            LearningFiles(app).erase(profile, c.realm)
        }
    }
}
