// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Even a clean opted-in pair is ineligible without the native provenance and turn grants. */
internal class HermesOriginGateTest : DeliveryFixture() {
    @Test
    fun noImplicitRoot() {
        val binding = InstrumentationRegistry.getArguments().getString("originBinding")
        if (binding != null) assertEquals("joint", binding)
        assertEquals(HermesOriginBinding::class.java, HermesOrigins.authority.javaClass)
        db.setLearningOptions(
            obj(
                "confirmed" to true,
                "opId" to UUID.randomUUID().toString(),
                "expectedRevision" to db.learningOptions().revision,
                "keep" to true,
                "reflect" to true,
                "use" to true,
            )
        )
        val doc = UUID.randomUUID().toString()
        val pin = db.addDocument(UUID.randomUUID().toString(), "Anchor", "text", listOf("QA"), "QA")
        db.startSession("Review", "zh", doc, pin, "discussion", null, "")
        val other = db.roomLine(doc, "周五上线。", 0L..15999L)
        val own = db.roomLine(doc, "谁负责回滚？", 16000L..31999L, identity = Identity.SELF)
        db.checkpoint(doc, 32000L)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        correct(doc, other, "OTHER")
        correct(doc, own, "SELF")
        restart()
        assertNotNull(db.deliverySample(doc, own, 2))
        assertNull(db.studyPair(doc, own, 2))
        assertTrue(
            runCatching { db.studyPreview(obj("meeting" to doc, "n" to own, "revision" to 2)) }
                .isFailure
        )
        assertTrue(db.rows("SELECT 1 FROM review_run") { true }.isEmpty())
    }
}
