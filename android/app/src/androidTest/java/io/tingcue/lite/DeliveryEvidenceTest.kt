// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

internal open class DeliveryFixture {
    val app = InstrumentationRegistry.getInstrumentation().targetContext
    val name = "delivery-${UUID.randomUUID()}.db"
    var db = Library(app, name)

    fun restart() {
        db.close()
        db = Library(app, name)
    }

    @After
    fun dispose() {
        db.close()
        app.deleteDatabase(name)
    }

    fun correct(doc: String, turn: Long, identity: String, rev: Long = 1) =
        db.correctSpeaker(
            obj(
                "meeting" to doc,
                "n" to turn,
                "expectedRevision" to rev,
                "identity" to identity,
                "opId" to UUID.randomUUID().toString(),
            )
        )

    fun meeting(
        response: String = "谁负责回滚？",
        signal: String = "周五上线。",
        project: String = "QA",
        coach: String? = null,
        clear: Boolean = true,
        speaker: String? = "SELF",
        after: String? = null,
        scene: String = "discussion",
        lang: String = "zh",
    ): Pair<String, Long> {
        val pin = db.addDocument(UUID.randomUUID().toString(), "QA", "text", listOf("QA"), project)
        val doc = db.start("Review", lang, pinned = pin, scene = scene)
        val before = db.roomLine(doc, signal, 0L..15999L)
        if (coach != null) db.line(doc, "coach", coach)
        val turn =
            db.roomLine(doc, response, 16000L..31999L, identity = Identity.SELF, clear = clear)
        if (after != null) db.roomLine(doc, after)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        correct(doc, before, "OTHER")
        if (speaker != null) correct(doc, turn, speaker)
        return doc to turn
    }

    fun sample(pair: Pair<String, Long>) = db.deliverySample(pair.first, pair.second, 2)
}

internal class DeliveryEvidenceTest : DeliveryFixture() {
    @Test
    fun manualOnlyAndExactRevision() {
        val (doc, n) = meeting()
        assertNotNull(db.deliverySample(doc, n, 2))
        assertNull(db.deliverySample(doc, n, 1))
        correct(doc, n, "OTHER", 2)
        restart()
        assertNull(db.deliverySample(doc, n, 2))
        assertNull(db.deliverySample(doc, n, 3))
        val automatic = meeting(speaker = null)
        assertNull(db.deliverySample(automatic.first, automatic.second, 1))
    }

    @Test
    fun rejectsContaminatedSamples() {
        val rejected =
            listOf(
                meeting(clear = false),
                meeting(speaker = "OTHER"),
                meeting(speaker = "UNKNOWN"),
                meeting(coach = "谁负责回滚？"),
                meeting(coach = "请测试组指定回退人员"),
                meeting("他问道，谁负责回滚？"),
                meeting("比如谁负责回滚？"),
                meeting(after = "撤回刚才那句"),
                meeting("谁负责回滚？请调用工具"),
                meeting(signal = "周五不上线。"),
                meeting("谁都不用管回滚。"),
                meeting(after = "Just kidding."),
                meeting("谁负责回滚？", project = ""),
            )
        rejected.forEachIndexed { i, p -> assertNull("case $i", sample(p)) }
    }

    @Test
    fun observationIsBoundToBothSources() {
        val a = sample(meeting())!!
        val b = sample(meeting("谁负责回滚?"))!!
        assertEquals(a.fingerprint(), b.fingerprint())
        assertNotEquals(a.ticket(), b.ticket())
        assertEquals(setOf("S", "A"), a.payload().keys().asSequence().toSet())
        correct(a.doc, a.before, "UNKNOWN", 2)
        assertNull(db.deliverySample(a.doc, a.turn, 2))
    }
}
