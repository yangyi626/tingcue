// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class TipCitationTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "citation-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)
    private val credentials = Credentials(ctx, name)
    private val question = "预算减半，先保什么？"
    private val answer = "先保离线验票。"
    private val refA = Source("a", "周会", "进度由各组同步。", 1, 0, "蓝鹭", 1)
    private val refB = Source("b", "周会", "试点定了。先保离线验票。", 2, 111, "蓝鹭", 2)
    private val inline = Executor { it.run() }

    private fun data(refs: List<Source>) =
        obj("question" to question, "references" to jsonList(refs.map { it.json() }))

    @After
    fun close() {
        credentials.erase()
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun streamingMetadataIsNotSpokenOrUsedForAnotherReply() {
        val input = data(listOf(refA, refB))
        val events =
            listOf(
                listOf("REPLY|", "[R", "2]", answer),
                listOf("[", "R", "2", "]", "先保", "离线验票。"),
                listOf("[R3]", answer),
                listOf(answer),
            )
        var count = 0
        credentials.save("offline-placeholder")
        val client =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val stream =
                        events[count++].joinToString("") {
                            "data: {\"choices\":[{\"delta\":{\"content\":\"$it\"},\"finish_reason\":\"stop\"}]}\n\n"
                        }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body((stream + "data: [DONE]\n\n").toResponseBody())
                        .build()
                }
                .build()
        val agent = Agent(credentials, client)
        val result = checkNotNull(agent.decide(input, "zh"))
        assertEquals(1, result.referenceIndex)
        assertEquals(answer, result.sentence)
        val spoken = mutableListOf<String>()
        var index: Int? = null
        fun cue() =
            agent.generate("cue", input, "zh", onReference = { index = it }) { spoken.add(it) }
        assertEquals(answer, cue())
        assertEquals(listOf("先保", answer), spoken)
        assertEquals(1, index)
        index = null
        spoken.clear()
        assertEquals("[WAIT]", cue())
        assertTrue(spoken.isEmpty())
        assertEquals(answer, cue())
        assertNull(index)
        assertEquals(4, count)
        assertTrue(agent.generationBody("live", input, "zh").toString().contains("[R2]"))
        assertFalse(
            agent.generationBody("live", data(emptyList()), "zh").toString().contains("[R1]")
        )
    }

    @Test
    fun onlyAnExplicitValidSelectionInTheFinalSourceSetCanBeCited() {
        val refs = listOf(refA, refB)
        val input = data(refs)
        for (raw in
            listOf(
                "[R]",
                "[R0]",
                "[R3]",
                "[R2][R1]",
                "[R1][P2]",
                "[R1]NOTE",
                "[R1]$answer|PASS",
                "[R1]",
                "[R2]$answer[R1]",
            )) {
            assertNull(raw, LiveDecision.parse("REPLY|$raw", question, referenceCount = 2))
        }
        assertNull(LiveDecision.parse("REPLY|[R1]$answer", question))
        assertNull(Citation.select(input, refs, answer, answer, "zh", null))
        assertNull(Citation.select(input, refs.reversed(), answer, answer, "zh", 1))
        assertNull(
            Citation.select(input, listOf(refA, refB.copy(updated = 3)), answer, answer, "zh", 1)
        )
        assertNull(Citation.select(input, refs, answer, "改到下周。", "zh", 1))
        val citation = checkNotNull(Citation.select(input, refs, answer, answer, "zh", 1))
        assertFalse(citation.marker(refA).has("citation"))
        assertEquals(
            refB.offset + refB.text.indexOf(answer),
            citation.marker(refB).getJSONObject("citation").getInt("offset"),
        )
        val prepared = PreparedVoice.Line(question, "保留离线验票。", "先保离线验票", refB)
        val choice = checkNotNull(LiveDecision.parse("REPLY|[P1]", question, listOf(prepared)))
        assertEquals(
            refB,
            Citation.select(
                    input,
                    refs,
                    choice.sentence,
                    choice.sentence,
                    "zh",
                    null,
                    choice.preparedLine,
                )
                ?.source,
        )
        assertNull(
            Citation.select(input.put("projectUncertain", true), refs, answer, answer, "zh", 1)
        )
    }

    @Test
    fun archivedQuoteUsesExactPageAndVoiceLineAndExpiresOnRevision() {
        val id = db.addDocument("one", "同名资料", "note", listOf("第一页📘", "依据。先保离线验票。"), "蓝鹭")
        val decoy = db.addDocument("two", "同名资料", "note", listOf("先保离线验票流程"), "蓝鹭")
        val refs = db.search("离线验票", "蓝鹭")
        val source = refs.single { it.id == id }
        assertEquals(2, source.page)
        val selected =
            checkNotNull(
                Citation.select(data(refs), refs, answer, answer, "zh", refs.indexOf(source))
            )
        val meeting = db.start("蓝鹭", "zh")
        val transcript =
            CloudTranscript(db, meeting, inline, inline, inline, { _, _ -> error("offline") }, {})
        val sources = refs.map { InputSource("doc", it.id, it.updated) }
        for (turn in 4..5) {
            transcript.appendRoom(
                question,
                null,
                null,
                { TurnAction.REPLY },
                { fail() },
                liveTurn = turn,
            ) { _, _, _ ->
            }
            transcript.coach(turn, answer, sources, selected.takeIf { turn == 4 })
        }
        transcript.close()
        db.saveArchive(db.pending().single(), "蓝鹭会议", "待复核。")
        db.close()
        db = Library(ctx, name)
        val entries = db.readMeeting(meeting)!!.getJSONArray("tipInputs")
        val cited =
            (0 until entries.length()).map(entries::getJSONObject).single { it.optBoolean("cited") }
        assertEquals(4, cited.getInt("turn"))
        assertEquals(id, cited.getString("id"))
        val citation = cited.getJSONObject("citation")
        assertEquals(answer, citation.getString("answer"))
        assertEquals("先保离线验票", citation.getString("passage"))
        assertEquals(db.document(id)!!.getString("text").indexOf(answer), citation.getInt("offset"))
        assertFalse(db.tipInputs(meeting).toString().contains("第一页"))
        db.revise(id, source.updated, "蓝鹭", true, "全新版本")
        val redacted = db.tipInputs(meeting).toString()
        assertFalse("离线验票" in redacted || "全新版本" in redacted || "citation" in redacted)
        assertTrue(decoy in redacted)
        db.delete(meeting)
        assertTrue(db.rows("SELECT 1 FROM tip_quote") { true }.isEmpty())
        assertTrue(db.rows("PRAGMA foreign_key_check") { true }.isEmpty())
    }

    @Test
    fun staleOrOutOfRangeWritesAndDeletedInputsCannotExposeAnExcerpt() {
        val id = db.addDocument("doc", "测试会", "note", listOf(answer), "蓝鹭")
        val source = db.search("离线验票", "蓝鹭").single()
        val inputs = listOf(InputSource("doc", id, source.updated))
        val mid = db.start("蓝鹭", "zh")
        val valid = Citation(source, 0, answer.length)
        db.recordInputs(mid, 1, inputs, answer, valid.copy(length = 9999))
        db.recordInputs(
            mid,
            2,
            inputs,
            answer,
            valid.copy(source = source.copy(text = "错误资料内容不可入库")),
        )
        assertFalse(db.tipInputs(mid).toString().contains("citation"))
        db.recordInputs(mid, 3, inputs, answer, valid)
        assertTrue(db.tipInputs(mid).toString().contains("citation"))
        db.delete(id)
        db.recordInputs(mid, 4, inputs, answer, valid)
        val expired = db.tipInputs(mid)
        assertEquals(4, expired.length())
        for (i in 0 until expired.length()) {
            val row = expired.getJSONObject(i)
            assertFalse(row.has("citation"))
            assertEquals("", row.getString("id"))
            assertEquals("", row.getString("label"))
        }
        assertFalse(expired.toString().contains(answer))
    }

    @Test
    fun aDifferentDocumentsAmountCannotBeAttributedAndLocalDateRepairUsesItsOwnSource() {
        val docs = listOf(refA.copy(text = "试点预算十万元。"), refB.copy(text = "试点预算七万元。"))
        val text = "预算七万元。"
        assertNull(Citation.select(data(docs), docs, text, text, "zh", 0))
        assertEquals("b", Citation.select(data(docs), docs, text, text, "zh", 1)?.source?.id)
        val dates = listOf(refA.copy(text = "合同复核定在3月1日。"), refB.copy(text = "合同复核已从3月1日改到4月1日。"))
        val input =
            data(dates).put("question", "合同复核现在定在哪天？").put("topic", "蓝鹭").put("previous", "")
        val refs = CalendarChange.sources(input, dates)
        val approved = checkNotNull(CueEvidence.review("3月1日。", input, "zh", null))
        assertEquals("最新日期是4月1日。", approved)
        assertEquals("b", Citation.select(input, refs, "3月1日。", approved, "zh", null)?.source?.id)
        assertNull(Citation.select(input, refs, "5月1日。", "5月1日。", "zh", 0))
    }
}
