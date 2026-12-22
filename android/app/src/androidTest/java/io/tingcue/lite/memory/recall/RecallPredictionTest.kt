// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** Pass only the gzipped, base64-encoded synthetic question array. Score outside the app. */
internal class RecallPredictionTest : LiveSkillsFixture() {
    @Test fun predict() {
        val payload = InstrumentationRegistry.getArguments().getString("recallQuestions")
        assumeNotNull(payload)
        val bytes = Base64.decode(checkNotNull(payload), Base64.DEFAULT)
        val rows = JSONArray(GZIPInputStream(bytes.inputStream()).bufferedReader().use { it.readText() })
        repeat(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            val result = predict(row.getString("projectId"), row.getString("question"),
                row.getJSONArray("sources"))
            send("PREDICT", result.put("id", row.getString("id")).toString())
        }
    }

    private fun predict(project: String, question: String, sources: JSONArray): JSONObject {
        val scope = ProjectScope(project, "demo", MemoryScene.DISCUSSION, MemoryLanguage.ZH,
            "owner", MemoryUse.LIVE)
        val passages = mutableListOf<MemoryExcerpt>()
        val facts = List(sources.length()) { i ->
            val s = sources.getJSONObject(i)
            val text = s.getString("text")
            val time = if (s.isNull("eventTimeMs")) null else s.getLong("eventTimeMs")
            val ref = EvidenceRef(s.getString("rootId"), s.getString("docId"),
                s.getLong("sourceVersion"), s.getLong("importedAtMs"),
                text = TextRange(1, 0, text.length), eventTimeMs = time,
                precision = if (time == null) TimePrecision.UNKNOWN else TimePrecision.MILLISECOND)
            val version = MemoryVersion("entry$i", s.getLong("revision"))
            passages.add(MemoryExcerpt(version, ref, text))
            val kind = FactKind.valueOf(s.getString("kind").uppercase())
            FactRevision(version.id, version.revision, s.getString("projectId"), kind, "demo",
                kind.name, text, null, false, false, null, null,
                FactStatus.valueOf(s.getString("status").uppercase()), listOf(ref))
        }
        val sentences = passages.associate { it.source to it.sentence }
        val policy = MemoryPolicy { bound, ref, _, _ ->
            if (facts.any { it.projectId == bound.projectId && ref in it.evidence }) MemoryDecision.Allow
            else MemoryDecision.Deny(MemoryError.WRONG_SCOPE)
        }
        val now = System.currentTimeMillis()
        val index = RecallIndex.prepare(scope, 1, now, now + 60000, facts, passages, policy, sentences::get)
        val start = System.nanoTime()
        val hits = index.select(index.snapshot, question, 1, System.currentTimeMillis())
        val elapsed = (System.nanoTime() - start) / 1e6
        val refs = hits.map { hit ->
            val fact = facts.single { it.factId == hit.fact.id }
            obj("docId" to hit.source.docId, "rootId" to hit.source.rootId,
                "projectId" to fact.projectId, "revision" to hit.fact.revision,
                "sourceVersion" to hit.source.sourceVersion)
        }
        return obj("elapsedMs" to elapsed, "hits" to jsonList(refs), "citation" to refs.firstOrNull(),
            "strategy" to if (hits.isEmpty()) "abstain" else "cite")
    }
}
