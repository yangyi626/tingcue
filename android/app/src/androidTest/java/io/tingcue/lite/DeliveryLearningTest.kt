// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal open class LearningFixture : DeliveryFixture() {
    fun args(s: DeliverySample) =
        obj(
            "meeting" to s.doc,
            "n" to s.turn,
            "revision" to s.revision,
            "confirmed" to true,
            "ticket" to s.ticket(),
            "consent" to 3,
        )

    fun send(s: DeliverySample) {
        assertTrue(db.queueDelivery(args(s), 3))
        assertTrue(
            db.processDelivery(3, { true }, { true }) { data, authorize ->
                assertEquals(s.payload().toString(), data)
                check(authorize())
                check(!authorize())
                JSONObject(s.contract()).toString()
            }
        )
    }

    fun learn(vararg pairs: Pair<String, Long>) = pairs.forEach { send(sample(it)!!) }

    fun seed(project: String = "QA", scene: String = "discussion") =
        learn(
            meeting(project = project, scene = scene),
            meeting("回滚条件由谁确认？", "下周交付。", project, scene = scene),
        )

    fun current() = db.cards("current=1")

    fun active() = db.cards("current=1 AND status='active'")

    fun edit(action: String, c: MethodCard = current().single()) =
        obj(
            "opId" to UUID.randomUUID().toString(),
            "action" to action,
            "expectedRevision" to c.revision,
            "id" to c.id,
        )

    fun state() = db.rows("SELECT stage FROM learning_job ORDER BY rowid") { it.getText(0) }
}

internal class DeliveryLearningTest : LearningFixture() {
    @Test
    fun duplicateImportIsolationAndApproval() {
        val s = sample(meeting())!!
        send(s)
        assertFalse(db.queueDelivery(args(s), 3))
        assertFalse(db.queueDelivery(args(sample(meeting("谁负责回滚?"))!!), 3))
        learn(meeting("回滚谁来跟？", project = "Other"), meeting("谁来负责回滚？", scene = "speech"))
        assertTrue(current().isEmpty())
        learn(meeting("谁来负责回滚？", "月底上线。"))
        val card = current().single()
        assertEquals("pending", card.status)
        assertEquals(2, db.cardJobs(card).size)
        assertTrue(db.personalContext("discussion", "zh", "QA").fields.isEmpty())
        val accept = edit("confirm").put("method", "谁来验证回滚方案？")
        assertTrue(runCatching { db.reviewDelivery(accept, 4) }.isFailure)
        repeat(2) { db.reviewDelivery(accept, 3) }
        restart()
        assertEquals("谁来验证回滚方案？", active().single().action)
        assertTrue(runCatching { db.reviewDelivery(edit("confirm", card), 3) }.isFailure)
        db.reviewDelivery(edit("pause"), 3)
        assertTrue(active().isEmpty())
        db.reviewDelivery(edit("resume"), 3)
        assertEquals(4L, active().single().revision)
        val remove = SourceDeletion(db)
        val preview = remove.preview(s.doc, "")
        assertEquals(1, preview.getInt("experiences"))
        remove.remove(s.doc, preview.getString("token"), "")
        restart()
        assertTrue(current().isEmpty())
        assertTrue(db.rows("SELECT * FROM experience_evidence") { true }.isEmpty())
    }

    @Test
    fun noFabricatedFieldsOrForeignEvidence() {
        val s = sample(meeting())!!
        val model = JSONObject(s.contract())
        for (key in s.contract().keys) {
            assertFalse(s.validResult(JSONObject(s.contract()).apply { remove(key) }.toString()))
            assertFalse(s.validResult(JSONObject(s.contract()).put(key, "invented").toString()))
        }
        assertFalse(s.validResult(model.toString() + " {}"))
        assertFalse(s.validResult(model.toString().replaceFirst("{", "{\"signal\":\"S\",")))
        assertFalse(s.validResult(model.put("tool", "read").toString()))
        val preview = db.deliveryPreview(args(s), 3)
        assertEquals(s.ticket(), preview.getString("ticket"))
        for (bad in
            listOf(
                args(s).put("ticket", "other"),
                args(s).put("confirmed", false),
                args(s).put("consent", 2),
            )) {
            assertTrue(runCatching { db.queueDelivery(bad, 3) }.isFailure)
        }
        assertTrue(db.queueDelivery(args(s), 3))
        db.processDelivery(3, { true }, { true }) { _, auth ->
            check(auth())
            model.toString()
        }
        assertEquals(listOf("rejected"), state())
    }

    @Test
    fun withdrawalAndInterruptionNeverCommitLateResults() {
        for (mode in listOf("before", "during", "revoke", "correction", "timeout", "network")) {
            var idle = true
            val s = sample(meeting("谁负责回滚 ${mode.hashCode()}？"))!!
            assertTrue(db.queueDelivery(args(s), 3))
            assertFalse(db.processDelivery(3, { false }, { true }) { _, _ -> error("busy") })
            db.processDelivery(3, { idle }, { true }) { _, auth ->
                if (mode == "before") idle = false
                assertEquals(mode != "before", auth())
                when (mode) {
                    "during" -> idle = false
                    "revoke" -> db.clearCandidates(4)
                    "correction" -> correct(s.doc, s.turn, "OTHER", 2)
                    "timeout" -> error("timeout")
                    "network" -> return@processDelivery "NONE"
                }
                JSONObject(s.contract()).toString()
            }
            restart()
            assertFalse("observed" in state())
            if (mode == "before") db.clearCandidates(4)
            assertFalse(db.processDelivery(3, { true }, { true }) { _, _ -> error("resend") })
        }
    }

    @Test
    fun onlyKnownOfflineRetriesAndSendingCheckpointSurvivesDeath() {
        val s = sample(meeting())!!
        db.queueDelivery(args(s), 3)
        repeat(3) { i ->
            assertTrue(
                db.processDelivery(3, { true }, { false }, i * 60000L) { _, _ -> error("offline") }
            )
            restart()
        }
        assertEquals(listOf("offline"), state())
        db.exec("UPDATE learning_job SET stage='sending'")
        restart()
        assertEquals(listOf("unknown"), state())
        assertNull(db.nextDeliveryRetry(3))
    }

    @Test
    fun conflictIgnoreForgetAndErasure() {
        seed()
        db.reviewDelivery(edit("ignore"), 3)
        restart()
        assertTrue(current().isEmpty())
        assertFalse(db.queueDelivery(args(sample(meeting())!!), 3))
        seed("B")
        db.reviewDelivery(edit("confirm"), 3)
        learn(meeting("我不用确认回滚条件。", project = "B"))
        assertEquals("conflict", current().single().status)
        assertTrue(runCatching { db.reviewDelivery(edit("confirm"), 3) }.isFailure)
        db.reviewDelivery(edit("forget").put("confirmed", true), 3)
        restart()
        assertTrue(current().isEmpty())
        seed("C")
        db.clearCandidates(4)
        assertTrue(current().isEmpty())
        seed("D")
        db.eraseSpeakerHistory()
        assertTrue(state().isEmpty())
    }

    @Test
    fun sourceChangeSuspendsEditsAndEventualDeletionErasesEveryRevision() {
        seed()
        db.reviewDelivery(edit("confirm").put("method", "核对回退由谁负责？"), 3)
        val doc =
            db.rows("SELECT doc,version FROM learning_job ORDER BY n LIMIT 1") {
                    it.getText(0) to it.getLong(1)
                }
                .single()
        db.revise(doc.first, doc.second, "Other", true, null)
        restart()
        val invalid = current().single()
        assertEquals("invalid", invalid.status)
        assertEquals("核对回退由谁负责？", invalid.action)
        assertTrue(db.cardJobs(invalid).isEmpty())
        assertTrue(runCatching { db.reviewDelivery(edit("resume"), 3) }.isFailure)
        db.delete(doc.first)
        restart()
        assertTrue(db.cards("1").isEmpty())
        assertTrue(state().isEmpty())
    }

    @Test
    fun earlierPromptBlocksRephrasedStyleAndDecisionAsWell() {
        val id = db.start("QA", "zh", scene = "discussion", styleConsent = 3)
        db.line(id, "coach", "不妨把重点提前，并考虑交付风险。")
        db.roomLine(id, "我习惯先说结论。", identity = Identity.SELF)
        db.roomLine(id, "我做决定时先看交付风险。", identity = Identity.SELF)
        db.finish(id)
        db.saveArchive(db.pending().single(), "QA", "QA")
        assertNull(db.nextStyle(3))
        assertTrue(db.rows("SELECT * FROM decision_signal") { true }.isEmpty())
    }
}
