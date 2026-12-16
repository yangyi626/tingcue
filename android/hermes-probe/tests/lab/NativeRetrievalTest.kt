// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class NativeRetrievalTest {
    // Self-contained, synthetic regression cases. Sealed evaluation inputs stay on the test
    // machine. A requested evaluation must fail rather than silently switch to these examples.
    private fun sources(): JSONArray {
        val ins = InstrumentationRegistry.getInstrumentation()
        val checksum = InstrumentationRegistry.getArguments().getString("sourceHash")
        if (checksum != null) {
            check(android.os.Build.HARDWARE in listOf("goldfish", "ranchu"))
            val file = java.io.File(ins.targetContext.cacheDir, "qa-study-sources.json")
            check(checksum.matches(Regex("[a-f0-9]{64}")) && file.length() in 1..65536)
            val content = file.readText()
            check(skillHash(content) == checksum)
            return JSONArray(content)
        }
        val projects = listOf("海棠", "云杉", "竹影", "金桂", "石榴", "玉兰", "木棉", "白杨", "红枫", "梧桐")
        val features =
            listOf(
                "payments",
                "exports",
                "audit",
                "receipts",
                "invoices",
                "alerts",
                "login",
                "refunds",
                "orders",
                "recovery",
            )
        val data = JSONArray()
        for (i in 0 until 30) {
            val j = i % 10
            val query =
                when (i / 10) {
                    0 -> projects[j] + "验收"
                    1 -> features[j].uppercase() + " rollout"
                    else -> features[j] + "迁移"
                }
            val prompt =
                when (i / 10) {
                    0 -> "${query}有哪些外部依赖？"
                    1 -> "Who will confirm the rollback plan for the ${query.lowercase()}?"
                    else -> "${query}还有哪些剩余工作？"
                }
            data.put(
                obj(
                    "id" to UUID(0L, i + 1L).toString(),
                    "query" to query,
                    "other" to if (i in 10..19) "We ship this week." else "本周发布。",
                    "self" to prompt,
                )
            )
        }
        return data
    }

    @Test
    fun thirtyFixedQuestionsAcrossFreshHermesProcesses() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as HermesApplication
        val port = app.learningPort
        val files = LearningFiles(app)
        val profile = UUID.randomUUID().toString()
        val scope = learningKey("retrieval")
        val other = learningKey("same-name")
        val pairs = sources()
        assertEquals(30, pairs.length())
        val token = UUID.randomUUID().toString()
        val inputs = List(pairs.length()) { pairs.getJSONObject(it) }
        val query =
            obj("token" to token, "queries" to jsonList(inputs.map { it.getString("query") }))
        var calls = 0
        fun process(which: String, op: String, data: org.json.JSONObject) =
            port.execute(profile, which, op, data, { true }) {
                calls++
                error("unexpected request")
            }
        try {
            process(scope, "publish", obj("token" to token, "sessions" to pairs))
            val seals = org.json.JSONObject()
            for (input in inputs) seals.put(input.getString("id"), sessionDigest(input))
            val result = process(scope, "search", query.put("expectedSessions", seals))
            val hits = result.getJSONArray("hits")
            var score = 0
            assertEquals(30, hits.length())
            for ((i, row) in inputs.withIndex()) {
                val ids = hits.getJSONArray(i)
                assertTrue(ids.length() <= 3)
                val rank =
                    (0 until ids.length())
                        .find { ids.getString(it) == row.getString("id") }
                        ?.plus(1) ?: 0
                if (rank > 0) score++
                ins.sendStatus(2, Bundle().apply { putString("source_rank", "$i,$rank") })
            }
            assertTrue("native retrieval score $score", score >= 27)
            // The same words also exist under a separate project. Verify positive isolation
            // against another hit, so an unintentionally empty index cannot pass this check.
            val otherId = UUID.randomUUID().toString()
            val distractor = org.json.JSONObject(inputs.first().toString()).put("id", otherId)
            process(
                other,
                "publish",
                obj("token" to token, "sessions" to JSONArray().put(distractor)),
            )
            query.put("expectedSessions", obj(otherId to sessionDigest(distractor)))
            val separate = process(other, "search", query).getJSONArray("hits")
            assertEquals(otherId, separate.getJSONArray(0).getString(0))
            for (index in inputs.indices) {
                val ids = separate.getJSONArray(index)
                for (k in 0 until ids.length()) assertEquals(otherId, ids.getString(k))
            }
            query.put("expectedSessions", seals)
            files.erase(profile, scope)
            assertTrue(runCatching { process(scope, "search", query) }.isFailure)
            assertEquals(0, calls)
        } finally {
            files.erase(profile, scope)
            files.erase(profile, other)
        }
    }
}
