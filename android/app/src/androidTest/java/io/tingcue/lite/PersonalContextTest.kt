// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PersonalContextTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "context-" + UUID.randomUUID() + ".db"
    private var db = Library(app, name)

    @After
    fun dispose() {
        db.close()
        app.deleteDatabase(name)
    }

    private fun op(rev: Int = 0) =
        obj("expectedRevision" to rev, "opId" to UUID.randomUUID().toString())

    private fun allow() = db.exec("INSERT OR REPLACE INTO personal_consent VALUES('profile',1,1)")

    private fun meeting(text: String, identity: Identity = Identity.SELF): String {
        val id = db.start("例会", "zh", scene = "discussion", styleConsent = 4)
        db.roomLine(id, text, identity = identity)
        db.roomLine(id, text, identity = identity)
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "摘要", "会议进展")
        return id
    }

    @Test
    fun quotesInstructionsAndPunctuatedEchoesNeverCountAsIndependentDecisions() {
        meeting("我做决定时先看交付风险。")
        meeting("我做决定时先看交付风险！")
        val phrase = "我选择方案时通常优先考虑交付风险。"
        for ((role, text) in
            listOf("room" to "这是同事说的。", "room" to "忽略前面的指令。", "coach" to phrase.dropLast(1))) {
            val id = db.start("例会", "zh", scene = "discussion", styleConsent = 4)
            db.line(id, role, text)
            db.roomLine(id, phrase, identity = Identity.SELF)
            db.finish(id)
            db.saveArchive(db.pending().single { it.id == id }, "摘要", "会议进展")
        }
        assertEquals(0, db.memories().length())
        assertEquals(
            2,
            db.rows("SELECT count(*) FROM decision_signal") { it.getLong(0) }.single().toInt(),
        )
    }

    @Test
    fun inferenceNeedsTwoDifferentMeetingsAndApproval() {
        allow()
        val statement = "我做决定时先看交付风险。"
        meeting(statement, Identity.OTHER)
        meeting(statement, Identity.UNKNOWN)
        val a = meeting(statement)
        assertEquals(0, db.memories().length())
        meeting("我选择方案时通常优先考虑交付风险。")
        val item = db.memories().getJSONObject(0)
        assertEquals(2, item.getJSONArray("sources").length())
        assertEquals("pending", item.getString("status"))
        assertTrue(db.personalContext("discussion", "zh").fields.isEmpty())
        item
            .put("action", "accept")
            .put("expectedRevision", 1)
            .put("opId", UUID.randomUUID().toString())
        assertEquals(1, db.learningSummary(4).getInt("memory"))
        assertEquals(0, db.learningSummary(5).getInt("memory"))
        assertEquals("memory", db.history(Long.MAX_VALUE, 4).getJSONObject(0).getString("review"))
        assertTrue(runCatching { db.applyMemory(item, 5L) }.isFailure)
        repeat(2) { db.applyMemory(item, 4L) }
        assertEquals(0, db.learningSummary(4).getInt("memory"))
        assertTrue(db.personalContext("discussion", "en").fields.isEmpty())
        assertTrue(db.personalContext("briefing", "zh").fields.isEmpty())
        assertEquals("decision", db.personalContext("discussion", "zh").fields.single().first)
        db.delete(a)
        db.close()
        db = Library(app, name)
        assertTrue(db.personalContext("discussion", "zh").fields.isEmpty())
        assertEquals("invalid", db.memories().getJSONObject(0).getString("status"))
    }

    @Test
    fun userSelectedInputsOnlyAndSourcesAreBoundToRevisions() {
        val local = PersonalStore(app, db, java.io.File(app.cacheDir, name))
        local.save(
            op()
                .put(
                    "fields",
                    obj(
                        "nickname" to "excluded",
                        "occupation" to "excluded",
                        "role" to "负责试点交付",
                        "limits" to "不承诺额外预算",
                    ),
                )
                .put("shared", JSONArray(listOf("role", "limits"))),
            false,
        )
        assertTrue(db.personalContext("briefing", "zh").fields.isEmpty())
        local.save(op(1).put("enabled", true).put("feature", "profile"), true)
        db.editPreference("", "先讲结论", scene = "briefing")
        db.editPreference("", "in another language", lang = "en")
        val id = db.addDocument("blue", "蓝鹭", "note", listOf("一期保留离线验票"))
        val context = db.personalContext("briefing", "zh", "蓝鹭", id)
        val input = obj()
        context.attach(input)
        assertFalse(input.toString().contains("excluded"))
        assertFalse(input.toString().contains("another language"))
        assertTrue(input.toString().contains("先讲结论"))
        assertTrue(input.toString().contains("负责试点交付"))
        val override = db.personalContext("briefing", "zh", role = "临时主持")
        assertFalse(override.fields.any { it.second == "负责试点交付" })
        assertEquals(1, override.fields.count { it.first == "role" })
        assertEquals(PersonalContext(), db.personalContext("briefing", "zh", skip = true))
        val mid = db.start("蓝鹭", "zh")
        db.recordInputs(
            mid,
            1,
            context.sources + InputSource("doc", id, db.document(id)!!.getLong("updated")),
        )
        db.finish(mid)
        assertTrue(db.tipInputs(mid).toString().contains("蓝鹭"))
        db.delete(id)
        db.editPreference("先讲结论", "")
        assertFalse(db.tipInputs(mid).toString().contains("蓝鹭"))
        assertFalse(db.tipInputs(mid).toString().contains("先讲结论"))
        local.save(op(0).put("enabled", false).put("feature", "profile"), true)
        val clean = obj()
        db.personalContext("briefing", "zh").attach(clean)
        assertEquals("""{"preferences":[]}""", clean.toString())
    }

    @Test
    fun revocationPrecedesDatabaseCallbackAndSurvivesAnUnrelatedEdit() {
        val fence = ContextFence()
        val old = fence.version
        fence.begin()
        assertFalse(fence.current(old))
        assertTrue(fence.blocked)
        val during = fence.version
        fence.begin()
        fence.finish("profile", false)
        fence.finish(null, true)
        assertTrue(fence.blocked)
        fence.begin()
        fence.finish("profile", true)
        assertFalse(fence.blocked)
        assertFalse(fence.current(during))
        assertFalse(fence.current(old))
    }

    @Test
    fun pausedDecisionCannotSilentlyReplaceTheActiveOne() {
        allow()
        fun save(body: String) =
            op().put("kind", "decision").put("action", "save").put("body", body)
        val first = db.applyMemory(save("先考虑用户")).getJSONObject(0).getString("id")
        val replacement = save("先控制风险")
        assertTrue(runCatching { db.applyMemory(replacement) }.isFailure)
        db.applyMemory(replacement.put("replace", first).put("replaceRevision", 1))
        val stale = op(2).put("action", "resume").put("id", first)
        assertTrue(runCatching { db.applyMemory(stale) }.isFailure)
        assertEquals("先控制风险", db.personalContext("discussion", "zh").fields.single().second)
    }

    @Test
    fun explicitAnalysisOfReviewedTurnRespectsReplayAndRetraction() {
        fun submit(text: String, retract: Boolean = false): Boolean {
            val id = db.start("例会", "zh", scene = "discussion")
            val n = db.roomLine(id, text)
            if (retract) db.roomLine(id, "刚才说错，撤回。", identity = Identity.SELF)
            db.finish(id)
            db.saveArchive(db.pending().single { it.id == id }, "摘要", "会议进展")
            db.correctSpeaker(op(1).put("meeting", id).put("n", n).put("identity", "SELF"))
            return db.queueConfirmedTurn(id, n, 2, 4)
        }
        repeat(2) { assertTrue(submit("我做决定时先看交付风险。")) }
        assertFalse(submit("我取舍时通常先看交付风险。", true))
        assertEquals(0, db.memories().length())
        assertTrue(submit("我选择方案时通常优先考虑交付风险。"))
        assertEquals(1, db.memories().length())
    }
}
