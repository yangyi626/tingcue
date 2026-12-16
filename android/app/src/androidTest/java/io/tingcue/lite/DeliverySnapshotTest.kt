// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

internal open class SnapshotFixture : LearningFixture() {
    val scope = DeliveryScope("QA", "discussion", "zh")

    fun permit() {
        db.exec("INSERT OR REPLACE INTO personal_consent VALUES('profile',1,7)")
    }

    fun snapshot(): DeliverySnapshot {
        permit()
        seed()
        db.reviewDelivery(edit("confirm"), 3)
        return db.prepareDelivery(scope, true) { true }!!
    }

    fun metric(value: String) =
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("stream", " $value ") })
}

internal class DeliverySnapshotTest : SnapshotFixture() {
    @Test
    fun invalidationAndTimeout() {
        seed()
        assertNull(db.prepareDelivery(scope, true) { true })
        permit()
        assertNull(db.prepareDelivery(scope, true) { true })
        db.reviewDelivery(edit("confirm"), 3)
        assertNull(db.prepareDelivery(scope) { true })
        var live = true
        val snap = db.prepareDelivery(scope, true) { live }!!
        val open = Applicability.OPEN
        val hit = snap.match(scope, "回退", open)!!
        assertEquals(7L, hit.profileEpoch)
        assertEquals(3L, hit.consent)
        for (other in
            listOf(
                scope.copy(project = "qa"),
                scope.copy(lang = "en"),
                scope.copy(scene = "briefing"),
            )) assertNull(snap.match(other, "回滚", open))
        for (state in Applicability.entries - open) assertNull(snap.match(scope, "回滚", state))
        for (text in
            listOf("已经确认回滚", "无需回滚", "取消备用方案", "回滚和外部依赖", "代办", "", "回退".repeat(130))) assertNull(
            snap.match(scope, text, open)
        )
        assertNull(snap.match(scope, "回滚", open, 0))
        var time = 0L
        val slow =
            DeliverySnapshot(
                scope,
                listOf(hit),
                db.experienceEpoch,
                db.experienceEpoch.get(),
                { true },
                {
                    time += 150_000_001
                    time
                },
            )
        assertNull(slow.match(scope, "回滚", open))
        live = false
        assertFalse(snap.current(hit))
        live = true
        db.reviewDelivery(edit("pause"), 3)
        assertFalse(snap.current(hit))
        db.reviewDelivery(edit("resume"), 3)
        assertFalse(snap.current(hit))
        val fresh = db.prepareDelivery(scope, true) { true }!!
        val next = fresh.match(scope, "回滚", open)!!
        correct(next.source.doc, next.source.turn, "OTHER", next.source.revision)
        assertFalse(fresh.current(next))
        restart()
        assertNull(db.prepareDelivery(scope, true) { true })
    }

    @Test
    fun thirtyPairedLocalInputsAndSourceLookups() {
        permit()
        val times = mutableListOf<Long>()
        val scenes = listOf("discussion", "briefing", "speech")
        val samples =
            listOf(
                Triple("外部依赖谁来跟进？", "哪些供应商需要支持？", "哪些外部资源还没到位？"),
                Triple("谁确认回退条件？", "谁来确认回滚？", "备用方案谁把关？"),
                Triple("还有哪些工作？", "剩余工作谁来确认？", "剩下的工作有哪些？"),
            )
        val expected = mutableMapOf<DeliveryScope, Pair<String, Long>>()
        repeat(30) { i ->
            val sc = DeliveryScope("QA-$i", scenes[i / 10], "zh")
            val (first, second, _) = samples[i % 3]
            val a = meeting(first, "本周上线。", sc.project, scene = sc.scene)
            val b = meeting(second, "下周交付。", sc.project, scene = sc.scene)
            learn(a, b)
            val method = "请先核实，$second"
            db.reviewDelivery(
                edit("confirm", current().single { it.scope == sc }).put("method", method),
                3,
            )
            expected[sc] = b
        }
        restart()
        assertEquals(30, active().size)
        expected.entries.forEachIndexed { i, (sc, b) ->
            val (_, second, question) = samples[i % 3]
            val method = "请先核实，$second"
            val snap = db.prepareDelivery(sc, true) { true }!!
            val baseline = db.personalContext(sc.scene, "zh", sc.project)
            assertTrue(baseline.fields.isEmpty())
            val start = System.nanoTime()
            val hit = snap.match(sc, question, Applicability.OPEN)!!
            times += (System.nanoTime() - start)
            assertEquals(method, hit.method)
            assertEquals(b.first, hit.source.doc)
            assertEquals(b.second, hit.source.turn)
            assertNull(snap.match(sc.copy(project = "other"), question, Applicability.OPEN))
            assertNull(snap.match(sc, samples[(i + 1) % 3].third, Applicability.OPEN))
        }
        expected.forEach { (sc, b) ->
            val snap = db.prepareDelivery(sc, true) { true }!!
            val hit =
                snap.match(
                    sc,
                    samples[sc.project.substringAfter("-").toInt() % 3].third,
                    Applicability.OPEN,
                )!!
            db.delete(b.first)
            assertFalse(snap.current(hit))
            assertNull(db.prepareDelivery(sc, true) { true })
        }
        metric("source=30/30 offline_input_pairs=30 local_ns=$times p95_ns=${times.sorted()[28]}")
        assertTrue(times.sorted()[28] <= 150_000_000)
    }

    @Test
    fun conflictAndProfileDeletionDropExistingSnapshots() {
        val snap = snapshot()
        val hit = snap.match(scope, "回退", Applicability.OPEN)!!
        learn(meeting("我们不用核对回滚。"))
        assertFalse(snap.current(hit))
        assertNull(db.prepareDelivery(scope, true) { true })
        db.eraseUserProfile()
        restart()
        assertTrue(state().isEmpty())
        assertTrue(current().isEmpty())
    }

    @Test
    fun englishExpiryAndSessionFence() {
        permit()
        learn(
            meeting("What work is left?", "We ship on Friday.", lang = "en"),
            meeting("Who owns the remaining work?", "Release on Friday.", lang = "en"),
        )
        val card = current().single()
        val expires = System.currentTimeMillis() + 60000
        db.reviewDelivery(edit("confirm").put("expires", expires), 3)
        val sc = scope.copy(lang = "en")
        val snap = db.prepareDelivery(sc, true) { true }!!
        val query = DeliveryCheck.REMAINING.question("en")
        val hit = snap.match(sc, query, Applicability.OPEN)!!
        val expired =
            DeliverySnapshot(
                sc,
                listOf(hit),
                db.experienceEpoch,
                db.experienceEpoch.get(),
                { true },
                wall = { expires },
            )
        assertFalse(expired.current(hit))
        val failed =
            DeliverySnapshot(
                sc,
                listOf(hit),
                db.experienceEpoch,
                db.experienceEpoch.get(),
                { error("offline") },
            )
        assertNull(failed.match(sc, query, Applicability.OPEN))
        assertNull(snap.match(sc, "Already settled the remaining work", Applicability.OPEN))
        db.clearCandidates(4)
        assertFalse(snap.current(hit))
        assertEquals(1, active().size)
        db.reviewDelivery(edit("forget").put("confirmed", true), 4)
        restart()
        assertNull(db.prepareDelivery(sc, true) { true })
    }
}
