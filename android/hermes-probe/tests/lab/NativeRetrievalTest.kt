// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class NativeRetrievalTest {
    @Test
    fun thirtyFixedQuestionsAcrossFreshHermesProcesses() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as HermesApplication
        val port = app.learningPort
        val files = LearningFiles(app)
        val profile = UUID.randomUUID().toString()
        val scope = learningKey("retrieval")
        val other = learningKey("same-name")
        val pairs =
            JSONArray(
                ins.context.assets.open("sources.json").bufferedReader().use { it.readText() }
            )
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
            process(other, "publish", obj("token" to token))
            query.remove("expectedSessions")
            val none = process(other, "search", query).getJSONArray("hits")
            assertTrue(inputs.indices.all { none.getJSONArray(it).length() == 0 })
            files.erase(profile, scope)
            assertTrue(runCatching { process(scope, "search", query) }.isFailure)
            assertEquals(0, calls)
        } finally {
            files.erase(profile, scope)
            files.erase(profile, other)
        }
    }
}
