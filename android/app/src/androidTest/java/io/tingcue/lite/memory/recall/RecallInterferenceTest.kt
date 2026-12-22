// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Same APK, same fixed proposal for both arms. Labels never enter screening or retrieval. */
internal class RecallInterferenceTest : LiveSkillsFixture() {
    private fun ready(): RecallWindow {
        val scope = ProjectScope("demo", "示例", MemoryScene.DISCUSSION, MemoryLanguage.ZH,
            "owner", MemoryUse.LIVE)
        val text = "预算和上线日期由项目组确认。"
        val source = EvidenceRef("root", "doc", 1, 100, text = TextRange(1, 0, text.length))
        val item = MemoryExcerpt(MemoryVersion("fact", 1), source, text)
        val fact = FactRevision("fact", 1, "demo", FactKind.OWNER, "预算和上线日期", "确认方",
            "项目组", null, false, false, null, null, FactStatus.ACTIVE, listOf(source))
        // The owner sentence mentions budget but cannot establish an amount.
        val amount = "预算上限为十五万元。"
        val cap = MemoryExcerpt(MemoryVersion("cap", 1),
            EvidenceRef("other", "limit", 1, 100, text = TextRange(1, 0, amount.length)), amount)
        val limit = fact.copy(factId = cap.fact.id, kind = FactKind.AMOUNT, subject = "预算",
            predicate = "上限", value = "十五", unit = "万元", evidence = listOf(cap.source))
        val now = System.currentTimeMillis()
        val index = RecallIndex.prepare(scope, 1, now, now + 120000, listOf(fact, limit), listOf(item, cap),
            MemoryPolicy { _, _, _, _ -> MemoryDecision.Allow }) { ref ->
            when (ref) {
                source -> text
                cap.source -> amount
                else -> null
            }
        }
        assertEquals(listOf(cap), index.select(index.snapshot, "预算", 1, now))
        return RecallWindow().apply { check(publish(reset(scope, 1), index, now)) }
    }

    @Test fun paired() {
        val data = recallCases()
        val order = data.take(10) + (0 until 30).flatMap { listOf(data[10 + it], data[40 + it]) }
        val a = replay(order, "BASE", null)
        val b = replay(order, "LOOKUP", ready())
        assertTrue(b.any { it.getInt("hits") > 0 })
        assertEquals(a.map { it.getString("decision") }, b.map { it.getString("decision") })
        val deltas = a.zip(b).filter { it.first.getInt("starts") > 0 }.map { (left, right) ->
            right.getLong("lookupUs") - left.getLong("lookupUs")
        }.sorted()
        assertEquals(30, deltas.size)
        send("PAIRED_LOOKUP_US", "n=30 p50=${deltas[14]} p95=${deltas[28]}")
        assertTrue(deltas[28] <= 150000)
    }

    @Test fun correctionsAfterAnAside() {
        val data = recallCases()
        val rows = listOf(data[20],
            JSONArray(listOf("zh", "", "原定周五，改到周一。现在什么时候上线？", "REPLY")),
            data[29],
            JSONArray(listOf("en", "", "We moved to Monday. When do we ship?", "REPLY")))
        replay(rows, "EXTRA_BASE", null)
        val corrected = replay(rows, "EXTRA_LOOKUP", ready())
        assertTrue("changed schedule must not inherit prior evidence", corrected.all { it.getInt("hits") == 0 })
    }

    private fun replay(rows: List<JSONArray>, arm: String, window: RecallWindow?): List<JSONObject> {
        val results = mutableListOf<JSONObject>()
        val failures = mutableListOf<String>()
        withAnswerStream(emptyList()) { agent ->
            RecallRoom(agent).use { room ->
                val expectedRoom = mutableListOf<String>()
                fun saved(role: String) = room.db.rows(
                    "SELECT body FROM turns WHERE meeting=? AND role=? ORDER BY n", room.id, role,
                ) { it.getText(0) }
                for (row in rows) {
                    val before = saved("room").size
                    val beforeCoach = saved("coach").size
                    val report = room.play(row, window = window)
                    val added = saved("room").drop(before)
                    val coach = saved("coach").size - beforeCoach
                    val expected = row.getString(3)
                    val wantsReply = expected == "REPLY"
                    val keep = wantsReply || expected == "NOTE"
                    val target = if (keep) listOf(row.optString(6, row.getString(2))) else emptyList()
                    expectedRoom.addAll(target)
                    val reason = RecallTiming.firstProblem(report, wantsReply)
                    val action = report.getString("decision")
                    val ok = (if (keep) action == expected else action in listOf("BACKGROUND", "DROP")) &&
                        added == target && coach == (if (wantsReply) 1 else 0) && reason == "NONE" &&
                        (wantsReply || report.getInt("hits") == 0)
                    if (!ok) failures.add(row.getString(0))
                    report.put("room", added.size).put("coach", coach).put("expected", expected)
                        .put("firstProblem", reason).put("ok", ok)
                    results.add(report)
                    send("INTERFERENCE_$arm", report.toString())
                }
                room.pipe.close()
                val draft = room.db.pending().single()
                assertNotNull(room.db.saveArchive(draft, "offline", draft.text))
                val kept = expectedRoom.joinToString("\n")
                val document = room.db.rows("SELECT body FROM docs WHERE id=?", room.id) {
                    it.getText(0)
                }.single()
                assertEquals(kept, document)
                val chunks = room.db.rows("SELECT body FROM chunks WHERE doc=?", room.id) { it.getText(0) }
                assertTrue(chunks.isNotEmpty() && chunks.all { it in kept })
                send("ARCHIVE_$arm", "room=${expectedRoom.size} exact=true chunks=${chunks.size}")
            }
        }
        assertTrue(failures.toString(), failures.isEmpty())
        return results
    }
}
