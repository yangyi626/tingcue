// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DecisionMemoryTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "decisions-${UUID.randomUUID()}.db"
    private var db = Library(app, name)
    private val samples =
        listOf("我做决定时先看交付风险。", "我选择方案时通常优先考虑交付风险。", "我取舍时先考虑交付的风险。", "我取舍时通常先看交付风险。")

    private fun restart() {
        db.close()
        db = Library(app, name)
    }

    @After
    fun dispose() {
        db.close()
        app.deleteDatabase(name)
    }

    private fun allow() = db.exec("INSERT OR REPLACE INTO personal_consent VALUES('profile',1,1)")

    private fun learn(
        index: Int,
        text: String = samples[index],
        scene: String = "discussion",
    ): String {
        val id = db.start("QA", "zh", scene = scene, styleConsent = 4)
        db.roomLine(id, text, identity = Identity.SELF)
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "例会$index", "合成资料")
        return id
    }

    private fun only(): JSONObject {
        val list = db.memories()
        assertEquals(1, list.length())
        return list.getJSONObject(0)
    }

    private fun action(verb: String, item: JSONObject = only()): JSONObject =
        JSONObject(item.toString())
            .put("opId", UUID.randomUUID().toString())
            .put("action", verb)
            .put("expectedRevision", item.getLong("revision"))

    private fun save(text: String) =
        obj(
            "opId" to UUID.randomUUID().toString(),
            "action" to "save",
            "kind" to "decision",
            "body" to text,
            "expectedRevision" to 0,
        )

    private fun prompt() = db.personalContext("discussion", "zh").fields

    private fun rejected(reason: String, op: JSONObject) {
        assertEquals(reason, runCatching { db.applyMemory(op, 4) }.exceptionOrNull()?.message)
    }

    @Test
    fun independentEvidenceMergesWithoutChangingUserEditsAndSurvivesOnlyWithQuorum() {
        allow()
        val a = learn(0)
        val b = learn(1)
        val approve = action("accept").put("body", "先比较方案的交付风险")
        db.applyMemory(approve, 4)
        val before = only()
        learn(0, "我做决定时先看交付风险！")
        learn(2, scene = "speech")
        assertEquals(2, only().getJSONArray("sources").length())
        assertEquals(before.toString(), only().toString())
        learn(2)
        restart()
        assertEquals(3, only().getJSONArray("sources").length())
        assertEquals(before.getString("body"), prompt().single().second)
        rejected("STALE", action("pause", before))
        val remove = SourceDeletion(db)
        val first = remove.preview(a, "")
        assertEquals(0, first.getInt("paused"))
        assertTrue(remove.remove(a, first.getString("token"), ""))
        restart()
        assertEquals(2, only().getJSONArray("sources").length())
        assertEquals(before.getString("body"), prompt().single().second)
        assertEquals(1, removeAfterRestart(b))
        assertEquals("invalid", only().getString("status"))
        assertTrue(prompt().isEmpty())
        learn(3)
        assertTrue(prompt().isEmpty())
    }

    private fun removeAfterRestart(id: String): Int {
        val remove = SourceDeletion(db)
        val preview = remove.preview(id, "")
        assertTrue(remove.remove(id, preview.getString("token"), ""))
        return preview.getInt("paused")
    }

    @Test
    fun dismissalConsumesTheEvidenceAndReplayCannotRecreateTheSuggestion() {
        learn(0)
        learn(0, "我做决定时先看交付风险！")
        learn(1)
        val stale = action("accept")
        learn(2)
        assertEquals(3, only().getJSONArray("sources").length())
        rejected("STALE", stale)
        rejected("STALE", action("delete"))
        val dismiss = action("dismiss")
        repeat(2) { db.applyMemory(dismiss, 4) }
        restart()
        assertEquals(0, db.memories().length())
        assertEquals(
            1,
            db.rows("SELECT id FROM learning_event WHERE action='ignored'") { true }.size,
        )
        assertTrue(db.rows("SELECT 1 FROM decision_signal") { true }.isEmpty())
        learn(3)
        assertEquals(0, db.memories().length())
        assertFalse(db.history(Long.MAX_VALUE, 4).toString().contains("取舍时先比较交付风险"))
    }

    @Test
    fun forgettingAndDetachingDoNotRecycleStatements() {
        allow()
        learn(0)
        learn(1)
        db.applyMemory(action("accept"), 4)
        rejected("STALE", action("dismiss"))
        db.applyMemory(action("delete"), 4)
        restart()
        learn(2)
        assertEquals(0, db.memories().length())
        val current = learn(3)
        db.applyMemory(action("accept"), 4)
        db.applyMemory(action("detach").put("confirmed", true))
        assertTrue(db.rows("SELECT 1 FROM decision_signal") { true }.isEmpty())
        db.delete(current)
        assertEquals("manual", only().getString("origin"))
        assertEquals(1, prompt().size)
    }

    @Test
    fun replacementBindsBothRevisionsAndRollsBackOnDuplicateOrExcessLength() {
        allow()
        db.applyMemory(save("先看交付风险"))
        val previous = only()
        val id = previous.getString("id")
        val next = save("先看用户影响").put("replace", id)
        rejected("STALE", next)
        db.applyMemory(action("save").put("body", "先看交付风险与应急方案"))
        next.put("replaceRevision", 1)
        rejected("STALE", next)
        rejected("LIMIT", save("超".repeat(181)).put("replace", id).put("replaceRevision", 2))
        rejected("DUPLICATE_MEMORY", save(" 先看交付风险与应急方案 "))
        assertEquals("先看交付风险与应急方案", prompt().single().second)
        next.put("replaceRevision", 2)
        repeat(2) { db.applyMemory(next) }
        assertEquals(2, db.memories().length())
        assertEquals(1, db.rows("SELECT 1 FROM learning_event WHERE action='paused'") { true }.size)
        assertEquals("先看用户影响", prompt().single().second)
        rejected("DUPLICATE_MEMORY", save("先看交付风险与应急方案"))
        db.applyMemory(save("先看交付风险与应急方案").put("scene", "speech"))
        assertEquals("先看交付风险与应急方案", db.personalContext("speech", "zh").fields.single().second)
    }
}
