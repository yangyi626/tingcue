// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.util.Log
import java.util.UUID
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

internal class StudyOriginsTest : StudyFixture() {
    private lateinit var project: String

    @Before
    fun setupOrigins() {
        options()
        val pin = anchor
        project =
            db.transaction {
                db.migrateMemoryData()
                val p = db.newMemoryProject("QA")
                db.bindMemorySource(pin, p, listOf("QA"))
                p
            }
    }

    private fun capture(
        parent: String? = null,
        offset: Long = 0,
        body: String = "谁负责回滚？",
        pin: String = anchor,
        grant: Boolean = true,
    ): DeliverySample {
        val doc = UUID.randomUUID().toString()
        db.startSession("Review", "zh", doc, pin, "discussion", null, "")
        db.transaction { db.beginStudyCapture(doc, pin, parent) }
        val first = db.roomLine(doc, "周五上线。", offset..offset + 15999)
        val last = db.roomLine(doc, body, offset + 16000..offset + 31999, Identity.SELF)
        db.checkpoint(doc, offset + 32000)
        db.finish(doc)
        db.saveArchive(db.pending().single { it.id == doc }, "QA", "QA")
        db.transaction { db.bindStudyArchive(doc, listOf("QA")) }
        correct(doc, first, "OTHER")
        correct(doc, last, "SELF")
        val sample = db.deliverySample(doc, last, 2)!!
        if (grant)
            db.transaction {
                db.grantStudyTurn(doc, first, 2, Identity.OTHER)
                db.grantStudyTurn(doc, last, 2, Identity.SELF)
            }
        return sample
    }

    private fun resolve(
        s: DeliverySample,
        pin: String = anchor,
        role: String = db.learningRole(""),
        epoch: Long = db.learningOptions().epoch,
    ) = db.resolveStudyOrigin(s, pin, role, epoch)

    @Test
    fun nativeArchiveReimportResegmentationAndRestart() {
        val first = capture()
        val duplicate = capture(first.doc)
        val split = capture(first.doc, 8000, "谁来确认回滚条件？")
        val independent = capture(body = "回滚方案要怎么做？")
        val samples = listOf(first, duplicate, split, independent)
        val original = samples.map { resolve(it)!! }
        for ((i, s) in samples.withIndex()) {
            val (other, self) = original[i]
            assertEquals(other.rootId, self.rootId)
            assertEquals(s.doc, self.docId)
            assertEquals(s.version, other.sourceVersion)
            assertEquals(MemoryVersion(s.before.toString(), s.beforeRevision), other.turn)
            assertEquals(MemoryVersion(s.turn.toString(), s.revision), self.turn)
            assertNull(other.audio)
            Log.i(
                "MemoryA",
                "origin $i root=${other.rootId} before=${other.turn} self=${self.turn} count=${original.take(i+1).distinctBy{it.first.rootId}.size}",
            )
        }
        assertEquals(1, original.take(3).distinctBy { it.first.rootId }.size)
        assertNotEquals(original.first().first.rootId, original.last().first.rootId)
        restart()
        db.transaction { db.migrateMemoryData() }
        assertEquals(original, samples.map { resolve(it) })
        db.transaction { db.blockMemorySource(project, first.doc, true) }
        samples.take(3).forEach { assertNull(resolve(it)) }
        assertEquals(original.last(), resolve(independent))
    }

    @Test
    fun exactTurnsAndRevocation() {
        val s = capture(grant = false)
        assertNull(resolve(s))
        db.transaction { db.grantStudyTurn(s.doc, s.before, 2, Identity.OTHER) }
        assertNull(resolve(s))
        db.transaction { db.grantStudyTurn(s.doc, s.turn, 2, Identity.SELF) }
        assertNotNull(resolve(s))
        for (fake in
            listOf(
                s.copy(version = s.version + 1),
                s.copy(beforeRevision = 1),
                s.copy(revision = 1),
                s.copy(signal = "伪造"),
                s.copy(response = "伪造"),
                s.copy(before = s.turn),
            )) assertNull(resolve(fake))
        assertNull(resolve(s, role = "different"))
        assertNull(resolve(s, epoch = 0))
        val old = db.memoryEpoch(project)
        db.transaction { db.revokeStudyTurn(s.doc, s.before) }
        assertTrue(db.memoryEpoch(project) > old)
        assertNull(resolve(s))
        restart()
        assertNull(resolve(s))
    }
}
